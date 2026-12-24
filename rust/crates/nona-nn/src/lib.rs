//! Pure-Rust zero-copy `mmap` quantized Neural Language Model rescorer (`base.nnlm`).
//!
//! Executes prefix-tree-batched Qwen3/Llama causal LM inference (Q4_0 transformer weights,
//! Q8_0 tied embeddings/lm_head, RMSNorm, QK-Norm, RoPE, GQA, SwiGLU) directly from read-only
//! mmap APK pages with zero external ML runtime dependencies.

pub mod kernels;
pub mod pool;
pub mod tokenizer;

use std::fs::File;
use std::path::Path;
use memmap2::{Mmap, MmapOptions};
use rustc_hash::FxHashMap;
use thiserror::Error;

use crate::kernels::{
    dequantize_q8_row, gemm_q4_q8, gemm_q8_q8, quantize_activations_q8, ActQ8Block, GROUP_SIZE,
    Q4_0_BLOCK_BYTES, Q8_0_BLOCK_BYTES,
};
use crate::tokenizer::BpeTokenizer;

pub const NNLM_MAGIC: &[u8; 4] = b"NNLM";
pub const NNLM_VERSION: u32 = 1;
const HEADER_SIZE: usize = 128;
const FLAG_HAS_QK_NORM: u32 = 1 << 0;

#[derive(Debug, Error)]
pub enum NnError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid .nnlm header or magic")]
    InvalidHeader,
    #[error("corrupted .nnlm file: {0}")]
    Corrupted(&'static str),
}

#[derive(Clone, Copy, Debug)]
pub struct NnlmHeader {
    pub version: u32,
    pub vocab_size: usize,
    pub hidden_size: usize,
    pub intermediate_size: usize,
    pub num_layers: usize,
    pub num_heads: usize,
    pub num_kv_heads: usize,
    pub head_dim: usize,
    pub bos_token_id: u16,
    pub flags: u32,
    pub rms_norm_eps: f32,
    pub rope_theta: f32,
    pub tok_off: usize,
    pub tok_len: usize,
    pub embed_off: usize,
    pub layers_off: usize,
    pub layer_stride: usize,
    pub final_norm_off: usize,
}

impl NnlmHeader {
    #[inline]
    pub fn has_qk_norm(&self) -> bool {
        (self.flags & FLAG_HAS_QK_NORM) != 0
    }

    fn parse(bytes: &[u8]) -> Result<Self, NnError> {
        if bytes.len() < HEADER_SIZE || &bytes[0..4] != NNLM_MAGIC {
            return Err(NnError::InvalidHeader);
        }
        let u32_at = |o: usize| u32::from_le_bytes(bytes[o..o + 4].try_into().unwrap());
        let f32_at = |o: usize| f32::from_le_bytes(bytes[o..o + 4].try_into().unwrap());
        let u64_at = |o: usize| u64::from_le_bytes(bytes[o..o + 8].try_into().unwrap()) as usize;

        let version = u32_at(4);
        if version != NNLM_VERSION {
            return Err(NnError::InvalidHeader);
        }
        let vocab_size = u32_at(8) as usize;
        let hidden_size = u32_at(12) as usize;
        let intermediate_size = u32_at(16) as usize;
        let num_layers = u32_at(20) as usize;
        let num_heads = u32_at(24) as usize;
        let num_kv_heads = u32_at(28) as usize;
        let head_dim = u32_at(32) as usize;
        let bos_token_id = u32_at(36) as u16;
        let flags = u32_at(40);
        let rms_norm_eps = f32_at(44);
        let rope_theta = f32_at(48);
        let tok_off = u64_at(52);
        let tok_len = u64_at(60);
        let embed_off = u64_at(68);
        let layers_off = u64_at(76);
        let layer_stride = u64_at(84);
        let final_norm_off = u64_at(92);

        if vocab_size == 0
            || hidden_size == 0
            || hidden_size % GROUP_SIZE != 0
            || intermediate_size == 0
            || intermediate_size % GROUP_SIZE != 0
            || num_layers == 0
            || num_heads == 0
            || num_kv_heads == 0
            || num_heads % num_kv_heads != 0
            || head_dim == 0
            || head_dim % 2 != 0
            || (num_heads * head_dim) % GROUP_SIZE != 0
            || (num_kv_heads * head_dim) % GROUP_SIZE != 0
        {
            return Err(NnError::Corrupted("invalid dimensions"));
        }

        Ok(Self {
            version,
            vocab_size,
            hidden_size,
            intermediate_size,
            num_layers,
            num_heads,
            num_kv_heads,
            head_dim,
            bos_token_id,
            flags,
            rms_norm_eps,
            rope_theta,
            tok_off,
            tok_len,
            embed_off,
            layers_off,
            layer_stride,
            final_norm_off,
        })
    }
}

#[derive(Clone, Copy)]
struct LayerLayout {
    in_norm_off: usize,
    post_norm_off: usize,
    q_norm_off: usize,
    k_norm_off: usize,
    q_off: usize,
    q_len: usize,
    k_off: usize,
    k_len: usize,
    v_off: usize,
    v_len: usize,
    o_off: usize,
    o_len: usize,
    gate_off: usize,
    gate_len: usize,
    up_off: usize,
    up_len: usize,
    down_off: usize,
    down_len: usize,
}

#[inline]
fn align64(v: usize) -> usize {
    (v + 63) & !63
}

impl LayerLayout {
    fn for_header(h: &NnlmHeader) -> Self {
        let mut off = 0usize;
        let in_norm_off = off;
        off += h.hidden_size * 4;
        let post_norm_off = off;
        off += h.hidden_size * 4;
        let q_norm_off = off;
        let k_norm_off = if h.has_qk_norm() {
            off += h.head_dim * 4;
            let k_o = off;
            off += h.head_dim * 4;
            k_o
        } else {
            0
        };
        off = align64(off);

        let q_dim = h.num_heads * h.head_dim;
        let kv_dim = h.num_kv_heads * h.head_dim;
        let q4_sz = |rows: usize, cols: usize| rows * (cols / GROUP_SIZE) * Q4_0_BLOCK_BYTES;

        let q_off = off;
        let q_len = q4_sz(q_dim, h.hidden_size);
        off = align64(off + q_len);

        let k_off = off;
        let k_len = q4_sz(kv_dim, h.hidden_size);
        off = align64(off + k_len);

        let v_off = off;
        let v_len = q4_sz(kv_dim, h.hidden_size);
        off = align64(off + v_len);

        let o_off = off;
        let o_len = q4_sz(h.hidden_size, q_dim);
        off = align64(off + o_len);

        let gate_off = off;
        let gate_len = q4_sz(h.intermediate_size, h.hidden_size);
        off = align64(off + gate_len);

        let up_off = off;
        let up_len = q4_sz(h.intermediate_size, h.hidden_size);
        off = align64(off + up_len);

        let down_off = off;
        let down_len = q4_sz(h.hidden_size, h.intermediate_size);

        Self {
            in_norm_off,
            post_norm_off,
            q_norm_off,
            k_norm_off,
            q_off,
            q_len,
            k_off,
            k_len,
            v_off,
            v_len,
            o_off,
            o_len,
            gate_off,
            gate_len,
            up_off,
            up_len,
            down_off,
            down_len,
        }
    }
}

enum Backing {
    Mmap(Mmap),
    Owned(Vec<u8>),
}

impl Backing {
    #[inline]
    fn as_bytes(&self) -> &[u8] {
        match self {
            Backing::Mmap(m) => m,
            Backing::Owned(v) => v,
        }
    }
}

/// Zero-copy read-only mmap view of `base.nnlm`. Thread-safe (`Sync + Send`), zero mutable state.
pub struct NnlmView {
    backing: Backing,
    header: NnlmHeader,
    layer_layout: LayerLayout,
    tokenizer: BpeTokenizer,
    /// Precomputed RoPE `cos` / `sin` tables for positions `0..MAX_ROPE_POS`.
    rope_cos: Vec<f32>,
    rope_sin: Vec<f32>,
    /// Cached `f32` copies of the tiny RMSNorm vectors (~58 KB total) for fast aligned access.
    in_norms: Vec<Vec<f32>>,
    post_norms: Vec<Vec<f32>>,
    q_norms: Vec<Vec<f32>>,
    k_norms: Vec<Vec<f32>>,
    final_norm: Vec<f32>,
}

const MAX_ROPE_POS: usize = 256;

impl NnlmView {
    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, NnError> {
        let file = File::open(path)?;
        // SAFETY: `.nnlm` files are immutable read-only compiled neural models.
        let mmap = unsafe { Mmap::map(&file)? };
        Self::from_backing(Backing::Mmap(mmap))
    }

    /// Map directly from an uncompressed APK asset FD slice.
    ///
    /// # Safety
    /// Underlying file region must remain immutable.
    pub unsafe fn from_file_slice(file: &File, offset: u64, len: usize) -> Result<Self, NnError> {
        let mmap = MmapOptions::new().offset(offset).len(len).map(file)?;
        Self::from_backing(Backing::Mmap(mmap))
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, NnError> {
        Self::from_backing(Backing::Owned(bytes))
    }

    fn from_backing(backing: Backing) -> Result<Self, NnError> {
        let b = backing.as_bytes();
        let header = NnlmHeader::parse(b)?;
        let layer_layout = LayerLayout::for_header(&header);

        let tok_end = header.tok_off.checked_add(header.tok_len).ok_or(NnError::Corrupted("tok"))?;
        if tok_end > b.len() {
            return Err(NnError::Corrupted("tok bounds"));
        }
        let tokenizer = BpeTokenizer::from_bytes(&b[header.tok_off..tok_end])
            .ok_or(NnError::Corrupted("tokenizer table"))?;

        let emb_bytes = header.vocab_size * (header.hidden_size / GROUP_SIZE) * Q8_0_BLOCK_BYTES;
        if header.embed_off.checked_add(emb_bytes).map_or(true, |e| e > b.len()) {
            return Err(NnError::Corrupted("embed bounds"));
        }
        let layers_end = header
            .layers_off
            .checked_add(header.num_layers * header.layer_stride)
            .ok_or(NnError::Corrupted("layers"))?;
        if layers_end > b.len() {
            return Err(NnError::Corrupted("layers bounds"));
        }
        let fn_end = header
            .final_norm_off
            .checked_add(header.hidden_size * 4)
            .ok_or(NnError::Corrupted("final_norm"))?;
        if fn_end > b.len() {
            return Err(NnError::Corrupted("final_norm bounds"));
        }
        let expected_layer_min = layer_layout.down_off + layer_layout.down_len;
        if header.layer_stride < expected_layer_min {
            return Err(NnError::Corrupted("layer_stride too small"));
        }

        let read_f32s = |off: usize, count: usize| -> Vec<f32> {
            let mut v = Vec::with_capacity(count);
            for i in 0..count {
                let p = off + i * 4;
                v.push(f32::from_le_bytes([b[p], b[p + 1], b[p + 2], b[p + 3]]));
            }
            v
        };

        let mut in_norms = Vec::with_capacity(header.num_layers);
        let mut post_norms = Vec::with_capacity(header.num_layers);
        let mut q_norms = Vec::with_capacity(header.num_layers);
        let mut k_norms = Vec::with_capacity(header.num_layers);
        for l in 0..header.num_layers {
            let base = header.layers_off + l * header.layer_stride;
            in_norms.push(read_f32s(base + layer_layout.in_norm_off, header.hidden_size));
            post_norms.push(read_f32s(base + layer_layout.post_norm_off, header.hidden_size));
            if header.has_qk_norm() {
                q_norms.push(read_f32s(base + layer_layout.q_norm_off, header.head_dim));
                k_norms.push(read_f32s(base + layer_layout.k_norm_off, header.head_dim));
            }
        }
        let final_norm = read_f32s(header.final_norm_off, header.hidden_size);

        // Precompute half-split NeoX RoPE cos/sin for positions 0..MAX_ROPE_POS
        let half = header.head_dim / 2;
        let mut rope_cos = vec![0.0f32; MAX_ROPE_POS * half];
        let mut rope_sin = vec![0.0f32; MAX_ROPE_POS * half];
        let inv_freqs: Vec<f64> = (0..half)
            .map(|j| 1.0 / (header.rope_theta as f64).powf((2 * j) as f64 / header.head_dim as f64))
            .collect();
        for pos in 0..MAX_ROPE_POS {
            for j in 0..half {
                let ang = (pos as f64) * inv_freqs[j];
                rope_cos[pos * half + j] = ang.cos() as f32;
                rope_sin[pos * half + j] = ang.sin() as f32;
            }
        }

        Ok(Self {
            backing,
            header,
            layer_layout,
            tokenizer,
            rope_cos,
            rope_sin,
            in_norms,
            post_norms,
            q_norms,
            k_norms,
            final_norm,
        })
    }

    pub fn header(&self) -> &NnlmHeader {
        &self.header
    }

    pub fn encode_text(&self, text: &str) -> Vec<u16> {
        let mut out = Vec::with_capacity(text.len());
        self.tokenizer.encode(text, &mut out);
        out
    }

    /// Score a batch of N-best candidate strings given optional preceding `context_prefix`,
    /// returning each candidate's total `log10 P(candidate | BOS, context_prefix)`.
    ///
    /// Uses prefix-tree deduplication so shared prefixes across `BOS + context` and all candidates
    /// are evaluated exactly once in a single batched forward pass.
    pub fn score_candidates(&self, context_prefix: &str, candidates: &[&str]) -> Vec<f32> {
        if candidates.is_empty() {
            return Vec::new();
        }
        let h = &self.header;
        let hidden = h.hidden_size;
        let q_dim = h.num_heads * h.head_dim;
        let kv_dim = h.num_kv_heads * h.head_dim;
        let inter = h.intermediate_size;
        let head_dim = h.head_dim;
        let half_dim = head_dim / 2;
        let gqa_ratio = h.num_heads / h.num_kv_heads;
        let scale_attn = 1.0f32 / (head_dim as f32).sqrt();

        // 1. Build compact prefix tree: root = BOS, followed by up to last 12 context tokens, then candidate paths.
        #[derive(Clone, Copy)]
        struct TreeNode {
            token_id: u16,
            parent: i32,
            pos: u16,
        }

        let mut nodes: Vec<TreeNode> = Vec::with_capacity(64);
        let mut edge_map: FxHashMap<(usize, u16), usize> = FxHashMap::default();
        nodes.push(TreeNode {
            token_id: h.bos_token_id,
            parent: -1,
            pos: 0,
        });

        let mut ctx_root = 0usize;
        if !context_prefix.is_empty() {
            let mut ctx_toks = Vec::with_capacity(24);
            self.tokenizer.encode(context_prefix, &mut ctx_toks);
            let start = ctx_toks.len().saturating_sub(12);
            for &tid in &ctx_toks[start..] {
                let next_pos = (nodes[ctx_root].pos as usize + 1).min(MAX_ROPE_POS - 1) as u16;
                let idx = nodes.len();
                nodes.push(TreeNode {
                    token_id: tid,
                    parent: ctx_root as i32,
                    pos: next_pos,
                });
                edge_map.insert((ctx_root, tid), idx);
                ctx_root = idx;
            }
        }

        // For each candidate, store list of `(parent_node_idx, target_token_id)` prediction edges
        let mut cand_edges: Vec<Vec<(usize, u16)>> = Vec::with_capacity(candidates.len());
        let mut tok_buf: Vec<u16> = Vec::with_capacity(32);
        let mut pred_node_map: FxHashMap<usize, usize> = FxHashMap::default();
        let mut pred_nodes: Vec<usize> = Vec::with_capacity(48);

        for &cand in candidates {
            tok_buf.clear();
            self.tokenizer.encode(cand, &mut tok_buf);
            let mut cur = ctx_root;
            let mut edges = Vec::with_capacity(tok_buf.len());
            for (ti, &tid) in tok_buf.iter().enumerate() {
                if !pred_node_map.contains_key(&cur) {
                    let pi = pred_nodes.len();
                    pred_node_map.insert(cur, pi);
                    pred_nodes.push(cur);
                }
                edges.push((cur, tid));
                // Leaf token (last token of candidate) does not need to enter the transformer forward pass
                // unless another candidate extends beyond it — wait: inserting only non-leaf tokens saves
                // ~20-25% of total tree nodes! Wait: what if candidate B has candidate A as prefix?
                // Always insert if `ti + 1 < tok_buf.len()`!
                if ti + 1 < tok_buf.len() {
                    if let Some(&child) = edge_map.get(&(cur, tid)) {
                        cur = child;
                    } else {
                        let next_pos = (nodes[cur].pos as usize + 1).min(MAX_ROPE_POS - 1) as u16;
                        let idx = nodes.len();
                        nodes.push(TreeNode {
                            token_id: tid,
                            parent: cur as i32,
                            pos: next_pos,
                        });
                        edge_map.insert((cur, tid), idx);
                        cur = idx;
                    }
                }
            }
            cand_edges.push(edges);
        }

        let m = nodes.len();
        if m == 0 || pred_nodes.is_empty() {
            return vec![-20.0; candidates.len()];
        }

        // 2. Embedding lookup (dequantize Q8_0 rows for all M active tree nodes)
        let bytes = self.backing.as_bytes();
        let emb_row_bytes = (hidden / GROUP_SIZE) * Q8_0_BLOCK_BYTES;
        let emb_table = &bytes[h.embed_off..h.embed_off + h.vocab_size * emb_row_bytes];

        let mut x = vec![0.0f32; m * hidden];
        for (i, node) in nodes.iter().enumerate() {
            let tid = (node.token_id as usize).min(h.vocab_size - 1);
            let row = &emb_table[tid * emb_row_bytes..(tid + 1) * emb_row_bytes];
            dequantize_q8_row(row, &mut x[i * hidden..(i + 1) * hidden]);
        }

        // Reusable scratch buffers across layers
        let mut x_norm = vec![0.0f32; m * hidden];
        let mut act_q8: Vec<ActQ8Block> = Vec::with_capacity(m * (inter / GROUP_SIZE));
        let mut q_buf = vec![0.0f32; m * q_dim];
        let mut k_buf = vec![0.0f32; m * kv_dim];
        let mut v_buf = vec![0.0f32; m * kv_dim];
        let mut attn_out = vec![0.0f32; m * q_dim];
        let mut proj_out = vec![0.0f32; m * hidden];
        let mut gate_buf = vec![0.0f32; m * inter];
        let mut up_buf = vec![0.0f32; m * inter];
        let mut anc_chain: Vec<usize> = Vec::with_capacity(32);
        let mut scores_scratch: Vec<f32> = Vec::with_capacity(32);

        // 3. Transformer layers 0..num_layers
        let ll = &self.layer_layout;
        let has_qk_norm = h.has_qk_norm();
        for l in 0..h.num_layers {
            let l_base = h.layers_off + l * h.layer_stride;
            let in_norm = &self.in_norms[l];

            // 3a. Input RMSNorm -> Q8_0 activation quantization
            rms_norm_batch(&x, in_norm, &mut x_norm, m, hidden, h.rms_norm_eps);
            quantize_activations_q8(&x_norm, m, hidden, &mut act_q8);

            // 3b. Q, K, V projections
            gemm_q4_q8(&bytes[l_base + ll.q_off..l_base + ll.q_off + ll.q_len], &act_q8, &mut q_buf, m, q_dim, hidden);
            gemm_q4_q8(&bytes[l_base + ll.k_off..l_base + ll.k_off + ll.k_len], &act_q8, &mut k_buf, m, kv_dim, hidden);
            gemm_q4_q8(&bytes[l_base + ll.v_off..l_base + ll.v_off + ll.v_len], &act_q8, &mut v_buf, m, kv_dim, hidden);

            // 3c. Optional QK-Norm (Qwen3 / MiniMind3) + NeoX half-split RoPE
            for i in 0..m {
                let pos = nodes[i].pos as usize;
                let cos = &self.rope_cos[pos * half_dim..(pos + 1) * half_dim];
                let sin = &self.rope_sin[pos * half_dim..(pos + 1) * half_dim];

                let q_row = &mut q_buf[i * q_dim..(i + 1) * q_dim];
                for head in 0..h.num_heads {
                    let hs = &mut q_row[head * head_dim..(head + 1) * head_dim];
                    if has_qk_norm {
                        rms_norm_inplace(hs, &self.q_norms[l], h.rms_norm_eps);
                    }
                    apply_rope_half_split(hs, cos, sin);
                }

                let k_row = &mut k_buf[i * kv_dim..(i + 1) * kv_dim];
                for kv_head in 0..h.num_kv_heads {
                    let hs = &mut k_row[kv_head * head_dim..(kv_head + 1) * head_dim];
                    if has_qk_norm {
                        rms_norm_inplace(hs, &self.k_norms[l], h.rms_norm_eps);
                    }
                    apply_rope_half_split(hs, cos, sin);
                }
            }

            // 3d. Tree-causal GQA Attention (walk exact ancestor path of each node — O(M * depth))
            attn_out.fill(0.0);
            for i in 0..m {
                anc_chain.clear();
                let mut cur = i as i32;
                while cur >= 0 {
                    anc_chain.push(cur as usize);
                    cur = nodes[cur as usize].parent;
                }
                let q_row = &q_buf[i * q_dim..(i + 1) * q_dim];
                let o_row = &mut attn_out[i * q_dim..(i + 1) * q_dim];

                for head in 0..h.num_heads {
                    let kv_head = head / gqa_ratio;
                    let qh = &q_row[head * head_dim..(head + 1) * head_dim];
                    let oh = &mut o_row[head * head_dim..(head + 1) * head_dim];

                    scores_scratch.clear();
                    let mut max_s = f32::NEG_INFINITY;
                    for &anc in &anc_chain {
                        let kh = &k_buf[anc * kv_dim + kv_head * head_dim..anc * kv_dim + (kv_head + 1) * head_dim];
                        let mut dot = 0.0f32;
                        for d in 0..head_dim {
                            dot += qh[d] * kh[d];
                        }
                        let s = dot * scale_attn;
                        if s > max_s {
                            max_s = s;
                        }
                        scores_scratch.push(s);
                    }
                    let mut sum_e = 0.0f32;
                    for s in scores_scratch.iter_mut() {
                        let e = (*s - max_s).exp();
                        *s = e;
                        sum_e += e;
                    }
                    let inv_sum = 1.0 / sum_e;
                    for (&anc, &w_e) in anc_chain.iter().zip(scores_scratch.iter()) {
                        let w = w_e * inv_sum;
                        let vh = &v_buf[anc * kv_dim + kv_head * head_dim..anc * kv_dim + (kv_head + 1) * head_dim];
                        for d in 0..head_dim {
                            oh[d] += w * vh[d];
                        }
                    }
                }
            }

            // 3e. Output projection + residual
            quantize_activations_q8(&attn_out, m, q_dim, &mut act_q8);
            gemm_q4_q8(&bytes[l_base + ll.o_off..l_base + ll.o_off + ll.o_len], &act_q8, &mut proj_out, m, hidden, q_dim);
            for idx in 0..(m * hidden) {
                x[idx] += proj_out[idx];
            }

            // 3f. Post-attention RMSNorm + SwiGLU MLP + residual
            rms_norm_batch(&x, &self.post_norms[l], &mut x_norm, m, hidden, h.rms_norm_eps);
            quantize_activations_q8(&x_norm, m, hidden, &mut act_q8);
            gemm_q4_q8(&bytes[l_base + ll.gate_off..l_base + ll.gate_off + ll.gate_len], &act_q8, &mut gate_buf, m, inter, hidden);
            gemm_q4_q8(&bytes[l_base + ll.up_off..l_base + ll.up_off + ll.up_len], &act_q8, &mut up_buf, m, inter, hidden);
            for idx in 0..(m * inter) {
                let g = gate_buf[idx];
                let silu = g / (1.0 + (-g).exp());
                gate_buf[idx] = silu * up_buf[idx];
            }
            quantize_activations_q8(&gate_buf, m, inter, &mut act_q8);
            gemm_q4_q8(&bytes[l_base + ll.down_off..l_base + ll.down_off + ll.down_len], &act_q8, &mut proj_out, m, hidden, inter);
            for idx in 0..(m * hidden) {
                x[idx] += proj_out[idx];
            }
        }

        // 4. Final RMSNorm & tied `lm_head` ONLY on unique predictor nodes (`pred_nodes`)
        let mp = pred_nodes.len();
        let mut pred_norm = vec![0.0f32; mp * hidden];
        for (pi, &node_idx) in pred_nodes.iter().enumerate() {
            let src = &x[node_idx * hidden..(node_idx + 1) * hidden];
            let dst = &mut pred_norm[pi * hidden..(pi + 1) * hidden];
            rms_norm_row(src, &self.final_norm, dst, h.rms_norm_eps);
        }
        quantize_activations_q8(&pred_norm, mp, hidden, &mut act_q8);
        let mut logits = vec![0.0f32; mp * h.vocab_size];
        gemm_q8_q8(emb_table, &act_q8, &mut logits, mp, h.vocab_size, hidden);

        // Compute log-sum-exp in parallel across predictor rows
        let mut row_lse = vec![0.0f32; mp];
        let lse_addr = row_lse.as_mut_ptr() as usize;
        let vocab_sz = h.vocab_size;
        crate::pool::global_pool().parallel_range(mp, |p_start, p_end| {
            let lse_ptr = lse_addr as *mut f32;
            for pi in p_start..p_end {
                let row = &logits[pi * vocab_sz..(pi + 1) * vocab_sz];
                let mut max_v = f32::NEG_INFINITY;
                for &v in row {
                    if v > max_v {
                        max_v = v;
                    }
                }
                let mut sum_e = 0.0f32;
                for &v in row {
                    sum_e += (v - max_v).exp();
                }
                unsafe {
                    *lse_ptr.add(pi) = max_v + sum_e.ln();
                }
            }
        });

        // 5. Sum log10 P(target | parent) for each candidate
        let inv_ln10 = 1.0f32 / std::f32::consts::LN_10;
        let mut results = Vec::with_capacity(candidates.len());
        for edges in &cand_edges {
            if edges.is_empty() {
                results.push(-20.0);
                continue;
            }
            let mut total_ln = 0.0f32;
            for &(parent_idx, target_tid) in edges {
                let pi = pred_node_map[&parent_idx];
                let tid = (target_tid as usize).min(h.vocab_size - 1);
                let z = logits[pi * h.vocab_size + tid];
                total_ln += z - row_lse[pi];
            }
            results.push(total_ln * inv_ln10);
        }
        results
    }
}

#[inline]
fn rms_norm_row(src: &[f32], weight: &[f32], dst: &mut [f32], eps: f32) {
    let mut ss = 0.0f32;
    for &v in src {
        ss += v * v;
    }
    let inv = 1.0 / ((ss / (src.len() as f32)) + eps).sqrt();
    for i in 0..src.len() {
        dst[i] = src[i] * inv * weight[i];
    }
}

#[inline]
fn rms_norm_batch(src: &[f32], weight: &[f32], dst: &mut [f32], m: usize, hidden: usize, eps: f32) {
    for r in 0..m {
        rms_norm_row(
            &src[r * hidden..(r + 1) * hidden],
            weight,
            &mut dst[r * hidden..(r + 1) * hidden],
            eps,
        );
    }
}

#[inline]
fn rms_norm_inplace(v: &mut [f32], weight: &[f32], eps: f32) {
    let mut ss = 0.0f32;
    for &x in v.iter() {
        ss += x * x;
    }
    let inv = 1.0 / ((ss / (v.len() as f32)) + eps).sqrt();
    for i in 0..v.len() {
        v[i] = v[i] * inv * weight[i];
    }
}

#[inline]
fn apply_rope_half_split(head: &mut [f32], cos: &[f32], sin: &[f32]) {
    let half = head.len() / 2;
    for j in 0..half {
        let x1 = head[j];
        let x2 = head[j + half];
        let c = cos[j];
        let s = sin[j];
        head[j] = x1 * c - x2 * s;
        head[j + half] = x2 * c + x1 * s;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::kernels::f16_to_f32;

    #[test]
    fn test_f16_to_f32_reference_values() {
        assert_eq!(f16_to_f32(0x0000), 0.0);
        assert_eq!(f16_to_f32(0x3C00), 1.0);
        assert_eq!(f16_to_f32(0xBC00), -1.0);
        assert_eq!(f16_to_f32(0x3800), 0.5);
        assert_eq!(f16_to_f32(0x4000), 2.0);
        assert!((f16_to_f32(0x0001) - 5.960_464_5e-8).abs() < 1e-12);
    }

    #[test]
    fn test_invalid_header_rejected() {
        assert!(NnlmView::from_bytes(vec![0u8; 64]).is_err());
        assert!(NnlmView::from_bytes(b"NOPE".to_vec()).is_err());
    }
}
