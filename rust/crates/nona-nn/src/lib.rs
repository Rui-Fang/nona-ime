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
use std::sync::{Mutex, TryLockError};
use memmap2::{Mmap, MmapOptions};
use rustc_hash::FxHashMap;
use thiserror::Error;

use crate::kernels::{
    dequantize_q8_row, gemm_q4_q8_qkv, gemm_q4_q8_swiglu, gemm_q4_q8_with_pack,
    gemm_q8_q8_lm_head_lse, quantize_row_q8, ActPackBuf, ActQ8Block, GROUP_SIZE,
    Q4_0_BLOCK_BYTES, Q8_0_BLOCK_BYTES,
};
use crate::pool::global_pool;
use crate::tokenizer::{BpeTokenizer, CharTokenizer, Tokenizer};

pub const NNLM_MAGIC: &[u8; 4] = b"NNLM";
pub const NNLM_VERSION: u32 = 1;
const HEADER_SIZE: usize = 128;
const FLAG_HAS_QK_NORM: u32 = 1 << 0;
pub const FLAG_TIED_EMBED: u32 = 1 << 1;
pub const FLAG_CHAR_TOKENIZER: u32 = 1 << 2;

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

    pub fn is_char_tokenizer(&self) -> bool {
        (self.flags & FLAG_CHAR_TOKENIZER) != 0
    }

    fn parse(bytes: &[u8]) -> Result<Self, NnError> {
        if bytes.len() < HEADER_SIZE || &bytes[0..4] != NNLM_MAGIC {
            return Err(NnError::InvalidHeader);
        }
        let u32_at = |o: usize| u32::from_le_bytes(bytes[o..o + 4].try_into().unwrap());
        let f32_at = |o: usize| f32::from_le_bytes(bytes[o..o + 4].try_into().unwrap());
        let u64_at = |o: usize| -> Result<usize, NnError> {
            let v = u64::from_le_bytes(bytes[o..o + 8].try_into().unwrap());
            usize::try_from(v).map_err(|_| NnError::Corrupted("offset exceeds address space"))
        };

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
        let bos_raw = u32_at(36) as usize;
        let flags = u32_at(40);
        let rms_norm_eps = f32_at(44);
        let rope_theta = f32_at(48);
        let tok_off = u64_at(52)?;
        let tok_len = u64_at(60)?;
        let embed_off = u64_at(68)?;
        let layers_off = u64_at(76)?;
        let layer_stride = u64_at(84)?;
        let final_norm_off = u64_at(92)?;

        let q_dim = num_heads.checked_mul(head_dim).ok_or(NnError::Corrupted("q_dim overflow"))?;
        let kv_dim = num_kv_heads.checked_mul(head_dim).ok_or(NnError::Corrupted("kv_dim overflow"))?;

        if vocab_size == 0
            || vocab_size > (u16::MAX as usize + 1)
            || bos_raw >= vocab_size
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
            || q_dim % GROUP_SIZE != 0
            || kv_dim % GROUP_SIZE != 0
            || !rms_norm_eps.is_finite()
            || rms_norm_eps <= 0.0
            || !rope_theta.is_finite()
            || rope_theta <= 0.0
        {
            return Err(NnError::Corrupted("invalid dimensions or hyperparams"));
        }
        let bos_token_id = bos_raw as u16;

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
fn align64_checked(v: usize) -> Option<usize> {
    v.checked_add(63).map(|x| x & !63)
}

impl LayerLayout {
    fn for_header(h: &NnlmHeader) -> Option<Self> {
        let mut off = 0usize;
        let in_norm_off = off;
        off = off.checked_add(h.hidden_size.checked_mul(4)?)?;
        let post_norm_off = off;
        off = off.checked_add(h.hidden_size.checked_mul(4)?)?;
        let q_norm_off = off;
        let k_norm_off = if h.has_qk_norm() {
            let hd_bytes = h.head_dim.checked_mul(4)?;
            off = off.checked_add(hd_bytes)?;
            let k_o = off;
            off = off.checked_add(hd_bytes)?;
            k_o
        } else {
            0
        };
        off = align64_checked(off)?;

        let q_dim = h.num_heads.checked_mul(h.head_dim)?;
        let kv_dim = h.num_kv_heads.checked_mul(h.head_dim)?;
        let q4_sz = |rows: usize, cols: usize| -> Option<usize> {
            rows.checked_mul(cols / GROUP_SIZE)?.checked_mul(Q4_0_BLOCK_BYTES)
        };

        let q_off = off;
        let q_len = q4_sz(q_dim, h.hidden_size)?;
        off = align64_checked(off.checked_add(q_len)?)?;

        let k_off = off;
        let k_len = q4_sz(kv_dim, h.hidden_size)?;
        off = align64_checked(off.checked_add(k_len)?)?;

        let v_off = off;
        let v_len = q4_sz(kv_dim, h.hidden_size)?;
        off = align64_checked(off.checked_add(v_len)?)?;

        let o_off = off;
        let o_len = q4_sz(h.hidden_size, q_dim)?;
        off = align64_checked(off.checked_add(o_len)?)?;

        let gate_off = off;
        let gate_len = q4_sz(h.intermediate_size, h.hidden_size)?;
        off = align64_checked(off.checked_add(gate_len)?)?;

        let up_off = off;
        let up_len = q4_sz(h.intermediate_size, h.hidden_size)?;
        off = align64_checked(off.checked_add(up_len)?)?;

        let down_off = off;
        let down_len = q4_sz(h.hidden_size, h.intermediate_size)?;
        let _ = down_off.checked_add(down_len)?;

        Some(Self {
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
        })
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

const MAX_KV_CACHE: usize = 96;

#[derive(Clone, Copy)]
struct TreeNode {
    token_id: u16,
    parent: i32,
    pos: u16,
}

/// Exact causal linear-prefix KV-cache (`BOS + context + shared candidate prefix`, up to 96 tokens).
struct PrefixKvCache {
    tokens: Vec<u16>,
    k_layers: Vec<Vec<f32>>,
    v_layers: Vec<Vec<f32>>,
    final_hidden: Vec<f32>,
}

impl PrefixKvCache {
    fn new(num_layers: usize) -> Self {
        Self {
            tokens: Vec::new(),
            k_layers: vec![Vec::new(); num_layers],
            v_layers: vec![Vec::new(); num_layers],
            final_hidden: Vec::new(),
        }
    }

    fn truncate(&mut self, len: usize, kv_dim: usize, hidden: usize) {
        self.tokens.truncate(len);
        let kv_elems = len * kv_dim;
        for k in &mut self.k_layers {
            k.truncate(kv_elems);
        }
        for v in &mut self.v_layers {
            v.truncate(kv_elems);
        }
        self.final_hidden.truncate(len * hidden);
    }
}

/// Reusable workspace owned by `NnlmView` (eliminates all per-call intermediate `Vec` allocations).
struct NnScratch {
    kv: PrefixKvCache,
    act_pack: ActPackBuf,
    nodes: Vec<TreeNode>,
    edge_map: FxHashMap<(usize, u16), usize>,
    cand_edges_flat: Vec<(usize, u16)>,
    cand_ranges: Vec<(usize, usize)>,
    tok_buf: Vec<u16>,
    pred_node_map: FxHashMap<usize, usize>,
    pred_nodes: Vec<usize>,
    x: Vec<f32>,
    act_q8: Vec<ActQ8Block>,
    q_buf: Vec<f32>,
    k_buf: Vec<f32>,
    v_buf: Vec<f32>,
    attn_out: Vec<f32>,
    proj_out: Vec<f32>,
    gate_buf: Vec<f32>,
    row_lse: Vec<f32>,
    target_queries: Vec<(usize, usize, usize)>,
    target_key_map: FxHashMap<(usize, usize), usize>,
    target_logits: Vec<f32>,
}

impl NnScratch {
    fn new(num_layers: usize) -> Self {
        Self {
            kv: PrefixKvCache::new(num_layers),
            act_pack: ActPackBuf::default(),
            nodes: Vec::with_capacity(64),
            edge_map: FxHashMap::default(),
            cand_edges_flat: Vec::with_capacity(64),
            cand_ranges: Vec::with_capacity(8),
            tok_buf: Vec::with_capacity(32),
            pred_node_map: FxHashMap::default(),
            pred_nodes: Vec::with_capacity(48),
            x: Vec::new(),
            act_q8: Vec::new(),
            q_buf: Vec::new(),
            k_buf: Vec::new(),
            v_buf: Vec::new(),
            attn_out: Vec::new(),
            proj_out: Vec::new(),
            gate_buf: Vec::new(),
            row_lse: Vec::new(),
            target_queries: Vec::with_capacity(48),
            target_key_map: FxHashMap::default(),
            target_logits: Vec::with_capacity(48),
        }
    }
}

/// Zero-copy read-only mmap view of `base.nnlm`. Thread-safe (`Sync + Send`), with reusable scratch & prefix KV-cache.
pub struct NnlmView {
    backing: Backing,
    header: NnlmHeader,
    layer_layout: LayerLayout,
    tokenizer: Tokenizer,
    /// Precomputed RoPE `cos` / `sin` tables for positions `0..MAX_ROPE_POS`.
    rope_cos: Vec<f32>,
    rope_sin: Vec<f32>,
    /// Cached `f32` copies of the tiny RMSNorm vectors (~58 KB total) for fast aligned access.
    in_norms: Vec<Vec<f32>>,
    post_norms: Vec<Vec<f32>>,
    q_norms: Vec<Vec<f32>>,
    k_norms: Vec<Vec<f32>>,
    final_norm: Vec<f32>,
    /// Reusable scratch & linear-prefix KV-cache (non-blocking fallback if concurrently contended).
    scratch: Mutex<NnScratch>,
}

const MAX_ROPE_POS: usize = 256;

impl NnlmView {
    pub fn warm_hot_pages(&self) -> usize {
        #[cfg(unix)]
        if let Backing::Mmap(mmap) = &self.backing {
            let len = mmap.len().min(16 * 1024 * 1024);
            if mmap.advise_range(memmap2::Advice::WillNeed, 0, len).is_ok() {
                return len;
            }
        }
        0
    }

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
        let file_len = file.metadata()?.len();
        let end = offset.checked_add(len as u64).ok_or(NnError::InvalidHeader)?;
        if len == 0 || end > file_len {
            return Err(NnError::Corrupted("file slice out of bounds"));
        }
        let mmap = MmapOptions::new().offset(offset).len(len).map(file)?;
        Self::from_backing(Backing::Mmap(mmap))
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, NnError> {
        Self::from_backing(Backing::Owned(bytes))
    }

    fn from_backing(backing: Backing) -> Result<Self, NnError> {
        let b = backing.as_bytes();
        let header = NnlmHeader::parse(b)?;
        let layer_layout = LayerLayout::for_header(&header).ok_or(NnError::Corrupted("layer layout overflow"))?;

        let tok_end = header.tok_off.checked_add(header.tok_len).ok_or(NnError::Corrupted("tok"))?;
        if tok_end > b.len() {
            return Err(NnError::Corrupted("tok bounds"));
        }
        let blob = &b[header.tok_off..tok_end];
        let tokenizer = if header.is_char_tokenizer() {
            CharTokenizer::from_bytes(blob, header.vocab_size).map(Tokenizer::Char)
        } else {
            BpeTokenizer::from_bytes(blob).map(Box::new).map(Tokenizer::Bpe)
        }
        .ok_or(NnError::Corrupted("tokenizer table"))?;

        let emb_bytes = header
            .vocab_size
            .checked_mul(header.hidden_size / GROUP_SIZE)
            .and_then(|v| v.checked_mul(Q8_0_BLOCK_BYTES))
            .ok_or(NnError::Corrupted("embed overflow"))?;
        if header.embed_off.checked_add(emb_bytes).map_or(true, |e| e > b.len()) {
            return Err(NnError::Corrupted("embed bounds"));
        }
        let total_layers_bytes = header
            .num_layers
            .checked_mul(header.layer_stride)
            .ok_or(NnError::Corrupted("layers overflow"))?;
        let layers_end = header
            .layers_off
            .checked_add(total_layers_bytes)
            .ok_or(NnError::Corrupted("layers"))?;
        if layers_end > b.len() {
            return Err(NnError::Corrupted("layers bounds"));
        }
        let fn_bytes = header.hidden_size.checked_mul(4).ok_or(NnError::Corrupted("final_norm overflow"))?;
        let fn_end = header
            .final_norm_off
            .checked_add(fn_bytes)
            .ok_or(NnError::Corrupted("final_norm"))?;
        if fn_end > b.len() {
            return Err(NnError::Corrupted("final_norm bounds"));
        }
        let expected_layer_min = layer_layout
            .down_off
            .checked_add(layer_layout.down_len)
            .ok_or(NnError::Corrupted("layer_stride overflow"))?;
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

        let num_layers = header.num_layers;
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
            scratch: Mutex::new(NnScratch::new(num_layers)),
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
    /// returning each candidate's exact total `log10 P(candidate | BOS, context_prefix)`.
    pub fn score_candidates(&self, context_prefix: &str, candidates: &[&str]) -> Vec<f32> {
        self.score_candidates_impl(context_prefix, candidates, false)
    }

    /// Ranking-equivalent variant of `score_candidates` that omits `lm_head` + `row_lse` on leading
    /// `(parent, target_token)` edges shared identically by all candidates (which add an identical
    /// constant log-probability shift to every candidate and cancel out in ranking).
    pub fn score_candidates_for_ranking(&self, context_prefix: &str, candidates: &[&str]) -> Vec<f32> {
        self.score_candidates_impl(context_prefix, candidates, true)
    }

    /// Clear cached linear-prefix KV states (used by tests to verify cached vs uncached parity).
    pub fn clear_kv_cache(&self) {
        let mut guard = self.scratch.lock().unwrap_or_else(|e| e.into_inner());
        guard.kv.truncate(0, self.header.num_kv_heads * self.header.head_dim, self.header.hidden_size);
    }

    fn score_candidates_impl(
        &self,
        context_prefix: &str,
        candidates: &[&str],
        skip_shared_prefix_lm_head: bool,
    ) -> Vec<f32> {
        if candidates.is_empty() {
            return Vec::new();
        }
        // Try reusable workspace without blocking concurrent callers; recover on poison; fall back if busy
        match self.scratch.try_lock() {
            Ok(mut guard) => self.score_with_scratch(&mut guard, context_prefix, candidates, skip_shared_prefix_lm_head),
            Err(TryLockError::Poisoned(e)) => {
                let mut guard = e.into_inner();
                guard.kv.truncate(0, self.header.num_kv_heads * self.header.head_dim, self.header.hidden_size);
                self.score_with_scratch(&mut guard, context_prefix, candidates, skip_shared_prefix_lm_head)
            }
            Err(TryLockError::WouldBlock) => {
                let mut local = NnScratch::new(self.header.num_layers);
                self.score_with_scratch(&mut local, context_prefix, candidates, skip_shared_prefix_lm_head)
            }
        }
    }

    // Nodes in this workspace are indexed by dense evaluation slot. Parents may
    // refer to a cached row or another row in this same layer's batch.
    fn forward_tree(&self, sc: &mut NnScratch, cached_len: usize, save_extra: usize, emb_table: &[u8]) {
        let h = &self.header;
        let hidden = h.hidden_size;
        let bytes = self.backing.as_bytes();
        let emb_row_bytes = (hidden / GROUP_SIZE) * Q8_0_BLOCK_BYTES;
        let m_new = sc.nodes.len() - cached_len;
        let q_dim = h.num_heads * h.head_dim;
        let kv_dim = h.num_kv_heads * h.head_dim;
        let inter = h.intermediate_size;
        let head_dim = h.head_dim;
        let half_dim = head_dim / 2;
        let gqa_ratio = h.num_heads / h.num_kv_heads;
        let scale_attn = 1.0f32 / (head_dim as f32).sqrt();

        // Embed ONLY uncached tree nodes `cached_len..m`
        sc.x.resize(m_new * hidden, 0.0);
        for i in 0..m_new {
            let tid = (sc.nodes[cached_len + i].token_id as usize).min(h.vocab_size - 1);
            let row = &emb_table[tid * emb_row_bytes..(tid + 1) * emb_row_bytes];
            dequantize_q8_row(row, &mut sc.x[i * hidden..(i + 1) * hidden]);
        }

        sc.q_buf.resize(m_new * q_dim, 0.0);
        sc.k_buf.resize(m_new * kv_dim, 0.0);
        sc.v_buf.resize(m_new * kv_dim, 0.0);
        sc.attn_out.resize(m_new * q_dim, 0.0);
        sc.proj_out.resize(m_new * hidden, 0.0);
        sc.gate_buf.resize(m_new * inter, 0.0);

        // 3. Transformer layers 0..num_layers over `m_new` uncached nodes
        let ll = &self.layer_layout;
        let has_qk_norm = h.has_qk_norm();
        let nodes_slice = &sc.nodes;

        for l in 0..h.num_layers {
            let l_base = h.layers_off + l * h.layer_stride;

            // 3a. Parallel fused RMSNorm + Q8_0 activation quantization (zero `x_norm` DRAM traffic)
            rms_norm_and_quantize_parallel(
                &sc.x[..m_new * hidden],
                &self.in_norms[l],
                &mut sc.act_q8,
                m_new,
                hidden,
                h.rms_norm_eps,
            );

            // 3b. Fused Q/K/V projections (1 activation pack + 1 thread barrier)
            gemm_q4_q8_qkv(
                &bytes[l_base + ll.q_off..l_base + ll.q_off + ll.q_len],
                &bytes[l_base + ll.k_off..l_base + ll.k_off + ll.k_len],
                &bytes[l_base + ll.v_off..l_base + ll.v_off + ll.v_len],
                &sc.act_q8,
                &mut sc.q_buf[..m_new * q_dim],
                &mut sc.k_buf[..m_new * kv_dim],
                &mut sc.v_buf[..m_new * kv_dim],
                m_new,
                q_dim,
                kv_dim,
                hidden,
                &mut sc.act_pack,
            );

            // 3c. Parallel QK-Norm + NeoX half-split RoPE across `m_new` nodes
            let q_addr = sc.q_buf.as_mut_ptr() as usize;
            let k_addr = sc.k_buf.as_mut_ptr() as usize;
            let rope_cos = &self.rope_cos;
            let rope_sin = &self.rope_sin;
            let q_norm_l = if has_qk_norm { self.q_norms[l].as_slice() } else { &[] };
            let k_norm_l = if has_qk_norm { self.k_norms[l].as_slice() } else { &[] };
            let num_heads = h.num_heads;
            let num_kv_heads = h.num_kv_heads;
            let eps = h.rms_norm_eps;

            for_token_rows(m_new, |i_start, i_end| {
                let qp = q_addr as *mut f32;
                let kp = k_addr as *mut f32;
                for i in i_start..i_end {
                    let pos = nodes_slice[cached_len + i].pos as usize;
                    let cos = &rope_cos[pos * half_dim..(pos + 1) * half_dim];
                    let sin = &rope_sin[pos * half_dim..(pos + 1) * half_dim];

                    let q_row = unsafe { std::slice::from_raw_parts_mut(qp.add(i * q_dim), q_dim) };
                    for head in 0..num_heads {
                        let hs = &mut q_row[head * head_dim..(head + 1) * head_dim];
                        if has_qk_norm {
                            rms_norm_inplace(hs, q_norm_l, eps);
                        }
                        apply_rope_half_split(hs, cos, sin);
                    }

                    let k_row = unsafe { std::slice::from_raw_parts_mut(kp.add(i * kv_dim), kv_dim) };
                    for kv_head in 0..num_kv_heads {
                        let hs = &mut k_row[kv_head * head_dim..(kv_head + 1) * head_dim];
                        if has_qk_norm {
                            rms_norm_inplace(hs, k_norm_l, eps);
                        }
                        apply_rope_half_split(hs, cos, sin);
                    }
                }
            });

            // 3d. Parallel Tree-causal GQA Attention reading cached prefix K/V + new K/V
            let attn_addr = sc.attn_out.as_mut_ptr() as usize;
            let q_ro = &sc.q_buf[..m_new * q_dim];
            let k_ro = &sc.k_buf[..m_new * kv_dim];
            let v_ro = &sc.v_buf[..m_new * kv_dim];
            let k_cache_l = &sc.kv.k_layers[l];
            let v_cache_l = &sc.kv.v_layers[l];

            for_token_rows(m_new, |i_start, i_end| {
                let op = attn_addr as *mut f32;
                let mut anc_stack = [0usize; 64];
                let mut scores_stack = [0.0f32; 64];
                let mut anc_heap: Vec<usize> = Vec::new();
                let mut scores_heap: Vec<f32> = Vec::new();

                for i in i_start..i_end {
                    let node_i = cached_len + i;
                    let mut depth = 0usize;
                    let mut cur = node_i as i32;
                    anc_heap.clear();
                    while cur >= 0 {
                        let u = cur as usize;
                        if depth < 64 {
                            anc_stack[depth] = u;
                        } else {
                            if depth == 64 {
                                anc_heap.extend_from_slice(&anc_stack);
                            }
                            anc_heap.push(u);
                        }
                        depth += 1;
                        cur = nodes_slice[u].parent;
                    }
                    let anc_chain: &[usize] = if depth <= 64 {
                        &anc_stack[..depth]
                    } else {
                        &anc_heap
                    };
                    let scores: &mut [f32] = if depth <= 64 {
                        &mut scores_stack[..depth]
                    } else {
                        scores_heap.resize(depth, 0.0);
                        &mut scores_heap
                    };

                    let q_row = &q_ro[i * q_dim..(i + 1) * q_dim];
                    let o_row = unsafe { std::slice::from_raw_parts_mut(op.add(i * q_dim), q_dim) };
                    o_row.fill(0.0);

                    for head in 0..num_heads {
                        let kv_head = head / gqa_ratio;
                        let kv_off = kv_head * head_dim;
                        let qh = &q_row[head * head_dim..(head + 1) * head_dim];
                        let oh = &mut o_row[head * head_dim..(head + 1) * head_dim];

                        let mut max_s = f32::NEG_INFINITY;
                        for (ai, &anc) in anc_chain.iter().enumerate() {
                            let kh = if anc < cached_len {
                                let b = anc * kv_dim + kv_off;
                                &k_cache_l[b..b + head_dim]
                            } else {
                                let b = (anc - cached_len) * kv_dim + kv_off;
                                &k_ro[b..b + head_dim]
                            };
                            let mut d0 = 0.0f32;
                            let mut d1 = 0.0f32;
                            let mut d2 = 0.0f32;
                            let mut d3 = 0.0f32;
                            let mut d = 0usize;
                            while d + 4 <= head_dim {
                                d0 += qh[d] * kh[d];
                                d1 += qh[d + 1] * kh[d + 1];
                                d2 += qh[d + 2] * kh[d + 2];
                                d3 += qh[d + 3] * kh[d + 3];
                                d += 4;
                            }
                            let mut dot = (d0 + d1) + (d2 + d3);
                            while d < head_dim {
                                dot += qh[d] * kh[d];
                                d += 1;
                            }
                            let s = dot * scale_attn;
                            if s > max_s {
                                max_s = s;
                            }
                            scores[ai] = s;
                        }
                        let mut sum_e = 0.0f32;
                        for s in scores.iter_mut() {
                            let e = (*s - max_s).exp();
                            *s = e;
                            sum_e += e;
                        }
                        let inv_sum = 1.0 / sum_e;
                        for (&anc, &w_e) in anc_chain.iter().zip(scores.iter()) {
                            let w = w_e * inv_sum;
                            let vh = if anc < cached_len {
                                let b = anc * kv_dim + kv_off;
                                &v_cache_l[b..b + head_dim]
                            } else {
                                let b = (anc - cached_len) * kv_dim + kv_off;
                                &v_ro[b..b + head_dim]
                            };
                            let mut d = 0usize;
                            while d + 4 <= head_dim {
                                oh[d] += w * vh[d];
                                oh[d + 1] += w * vh[d + 1];
                                oh[d + 2] += w * vh[d + 2];
                                oh[d + 3] += w * vh[d + 3];
                                d += 4;
                            }
                            while d < head_dim {
                                oh[d] += w * vh[d];
                                d += 1;
                            }
                        }
                    }
                }
            });

            // Extend linear-prefix KV-cache for layer `l`
            if save_extra > 0 {
                sc.kv.k_layers[l].extend_from_slice(&sc.k_buf[..save_extra * kv_dim]);
                sc.kv.v_layers[l].extend_from_slice(&sc.v_buf[..save_extra * kv_dim]);
            }

            // 3e. Output projection + residual
            quantize_activations_parallel(&sc.attn_out[..m_new * q_dim], m_new, q_dim, &mut sc.act_q8);
            gemm_q4_q8_with_pack(
                &bytes[l_base + ll.o_off..l_base + ll.o_off + ll.o_len],
                &sc.act_q8,
                &mut sc.proj_out[..m_new * hidden],
                m_new,
                hidden,
                q_dim,
                &mut sc.act_pack,
            );
            for idx in 0..(m_new * hidden) {
                sc.x[idx] += sc.proj_out[idx];
            }

            // 3f. Post-attention fused RMSNorm+Quantize + fused SwiGLU (gate+up+SiLU) + down + residual
            rms_norm_and_quantize_parallel(
                &sc.x[..m_new * hidden],
                &self.post_norms[l],
                &mut sc.act_q8,
                m_new,
                hidden,
                h.rms_norm_eps,
            );
            gemm_q4_q8_swiglu(
                &bytes[l_base + ll.gate_off..l_base + ll.gate_off + ll.gate_len],
                &bytes[l_base + ll.up_off..l_base + ll.up_off + ll.up_len],
                &sc.act_q8,
                &mut sc.gate_buf[..m_new * inter],
                m_new,
                inter,
                hidden,
                &mut sc.act_pack,
            );
            quantize_activations_parallel(&sc.gate_buf[..m_new * inter], m_new, inter, &mut sc.act_q8);
            gemm_q4_q8_with_pack(
                &bytes[l_base + ll.down_off..l_base + ll.down_off + ll.down_len],
                &sc.act_q8,
                &mut sc.proj_out[..m_new * hidden],
                m_new,
                hidden,
                inter,
                &mut sc.act_pack,
            );
            for idx in 0..(m_new * hidden) {
                sc.x[idx] += sc.proj_out[idx];
            }
        }

    }

    fn score_with_scratch(
        &self,
        sc: &mut NnScratch,
        context_prefix: &str,
        candidates: &[&str],
        skip_shared_prefix_lm_head: bool,
    ) -> Vec<f32> {
        let h = &self.header;
        let hidden = h.hidden_size;
        let kv_dim = h.num_kv_heads * h.head_dim;

        // 1. Build compact prefix tree in reusable scratch (zero per-call inner Vec allocations).
        sc.nodes.clear();
        sc.edge_map.clear();
        sc.cand_edges_flat.clear();
        sc.cand_ranges.clear();
        sc.pred_node_map.clear();
        sc.pred_nodes.clear();

        sc.nodes.push(TreeNode {
            token_id: h.bos_token_id,
            parent: -1,
            pos: 0,
        });

        let mut ctx_root = 0usize;
        if !context_prefix.is_empty() {
            sc.tok_buf.clear();
            self.tokenizer.encode(context_prefix, &mut sc.tok_buf);
            let window = if self.header.is_char_tokenizer() { 32 } else { 12 };
            let start = sc.tok_buf.len().saturating_sub(window);
            for i in start..sc.tok_buf.len() {
                let tid = sc.tok_buf[i];
                let next_pos = (sc.nodes[ctx_root].pos as usize + 1).min(MAX_ROPE_POS - 1) as u16;
                let idx = sc.nodes.len();
                sc.nodes.push(TreeNode {
                    token_id: tid,
                    parent: ctx_root as i32,
                    pos: next_pos,
                });
                sc.edge_map.insert((ctx_root, tid), idx);
                ctx_root = idx;
            }
        }

        for &cand in candidates {
            sc.tok_buf.clear();
            self.tokenizer.encode(cand, &mut sc.tok_buf);
            let mut cur = ctx_root;
            let r_start = sc.cand_edges_flat.len();
            for ti in 0..sc.tok_buf.len() {
                let tid = sc.tok_buf[ti];
                sc.cand_edges_flat.push((cur, tid));
                if ti + 1 < sc.tok_buf.len() {
                    if let Some(&child) = sc.edge_map.get(&(cur, tid)) {
                        cur = child;
                    } else {
                        let next_pos = (sc.nodes[cur].pos as usize + 1).min(MAX_ROPE_POS - 1) as u16;
                        let idx = sc.nodes.len();
                        sc.nodes.push(TreeNode {
                            token_id: tid,
                            parent: cur as i32,
                            pos: next_pos,
                        });
                        sc.edge_map.insert((cur, tid), idx);
                        cur = idx;
                    }
                }
            }
            let r_end = sc.cand_edges_flat.len();
            sc.cand_ranges.push((r_start, r_end));
        }

        // Lossless shared-prefix `lm_head` skip: any leading `(parent, target_tid)` edges identical across
        // ALL candidates contribute the exact same constant shift to every candidate's log-probability.
        let mut shared_prefix_edges = 0usize;
        if skip_shared_prefix_lm_head && sc.cand_ranges.len() >= 2 {
            let min_len = sc.cand_ranges.iter().map(|&(s, e)| e - s).min().unwrap_or(0);
            let r0 = sc.cand_ranges[0].0;
            while shared_prefix_edges < min_len {
                let first_e = sc.cand_edges_flat[r0 + shared_prefix_edges];
                if sc.cand_ranges[1..]
                    .iter()
                    .all(|&(s, _)| sc.cand_edges_flat[s + shared_prefix_edges] == first_e)
                {
                    shared_prefix_edges += 1;
                } else {
                    break;
                }
            }
        }

        for &(s, e) in &sc.cand_ranges {
            let skip = shared_prefix_edges.min(e - s);
            for &(parent_idx, _) in &sc.cand_edges_flat[s + skip..e] {
                if !sc.pred_node_map.contains_key(&parent_idx) {
                    let pi = sc.pred_nodes.len();
                    sc.pred_node_map.insert(parent_idx, pi);
                    sc.pred_nodes.push(parent_idx);
                }
            }
        }

        let m = sc.nodes.len();
        if m == 0 {
            return vec![-20.0; candidates.len()];
        }
        if sc.pred_nodes.is_empty() {
            // Every candidate has identical edges (or empty)
            return sc
                .cand_ranges
                .iter()
                .map(|&(s, e)| if s == e { -20.0 } else { 0.0 })
                .collect();
        }

        // 2. Match exact causal linear prefix against `sc.kv` (`BOS + context + leading candidate chain`).
        let mut max_linear = 1usize; // node 0 is always BOS (parent=-1, pos=0)
        let lin_cap = m.min(MAX_KV_CACHE);
        while max_linear < lin_cap
            && sc.nodes[max_linear].parent == (max_linear as i32 - 1)
            && sc.nodes[max_linear].pos as usize == max_linear
        {
            max_linear += 1;
        }
        let mut cached_len = 0usize;
        let cmp_lim = max_linear.min(sc.kv.tokens.len());
        while cached_len < cmp_lim && sc.nodes[cached_len].token_id == sc.kv.tokens[cached_len] {
            cached_len += 1;
        }
        sc.kv.truncate(cached_len, kv_dim, hidden);

        let m_new = m - cached_len;
        let bytes = self.backing.as_bytes();
        let emb_row_bytes = (hidden / GROUP_SIZE) * Q8_0_BLOCK_BYTES;
        let emb_table = &bytes[h.embed_off..h.embed_off + h.vocab_size * emb_row_bytes];

        if m_new > 0 {
            let save_extra = max_linear.saturating_sub(cached_len);
            self.forward_tree(sc, cached_len, save_extra, emb_table);
            if save_extra > 0 {
                sc.kv.final_hidden.extend_from_slice(&sc.x[..save_extra * hidden]);
                for node in &sc.nodes[cached_len..max_linear] {
                    sc.kv.tokens.push(node.token_id);
                }
            }
        }

        // 4. Final fused RMSNorm+Quantize & tied `lm_head` ONLY on unique active predictor nodes
        let mp = sc.pred_nodes.len();
        let nb = hidden / GROUP_SIZE;
        sc.act_q8.resize(mp * nb, ActQ8Block::default());
        let act_addr = sc.act_q8.as_mut_ptr() as usize;
        let pred_nodes_ro = &sc.pred_nodes;
        let kv_final_ro = &sc.kv.final_hidden;
        let x_ro = &sc.x;
        let final_norm_ro = &self.final_norm;
        let eps = h.rms_norm_eps;
        for_token_rows(mp, |p_start, p_end| {
            let dst_ptr = act_addr as *mut ActQ8Block;
            let mut stack_buf = [0.0f32; 1024];
            let mut heap_buf: Vec<f32> = Vec::new();
            let normed: &mut [f32] = if hidden <= 1024 {
                &mut stack_buf[..hidden]
            } else {
                heap_buf.resize(hidden, 0.0);
                &mut heap_buf
            };
            for pi in p_start..p_end {
                let node_idx = pred_nodes_ro[pi];
                let src = if node_idx < cached_len {
                    &kv_final_ro[node_idx * hidden..(node_idx + 1) * hidden]
                } else {
                    let li = node_idx - cached_len;
                    &x_ro[li * hidden..(li + 1) * hidden]
                };
                rms_norm_row(src, final_norm_ro, normed, eps);
                let out_row = unsafe { std::slice::from_raw_parts_mut(dst_ptr.add(pi * nb), nb) };
                quantize_row_q8(normed, out_row);
            }
        });
        // Collect unique `(pred_idx, target_tid)` sparse logit queries so `lm_head` never materializes
        // the dense `[mp, vocab_size]` logits buffer or performs a second DRAM pass for `row_lse`.
        sc.target_queries.clear();
        sc.target_key_map.clear();
        for &(s, e) in &sc.cand_ranges {
            let skip = shared_prefix_edges.min(e - s);
            for &(parent_idx, target_tid) in &sc.cand_edges_flat[s + skip..e] {
                let pi = sc.pred_node_map[&parent_idx];
                let tid = (target_tid as usize).min(h.vocab_size - 1);
                sc.target_key_map.entry((pi, tid)).or_insert_with(|| {
                    let slot = sc.target_queries.len();
                    sc.target_queries.push((tid, pi, slot));
                    slot
                });
            }
        }
        sc.target_queries.sort_unstable_by_key(|&(tid, _, _)| tid);
        sc.row_lse.resize(mp, 0.0);
        sc.target_logits.resize(sc.target_queries.len(), 0.0);
        gemm_q8_q8_lm_head_lse(
            emb_table,
            &sc.act_q8,
            mp,
            h.vocab_size,
            hidden,
            &mut sc.act_pack,
            &sc.target_queries,
            &mut sc.row_lse[..mp],
            &mut sc.target_logits[..sc.target_queries.len()],
        );

        // 5. Sum log10 P(target | parent) for each candidate over unshared edges
        let inv_ln10 = 1.0f32 / std::f32::consts::LN_10;
        let mut results = Vec::with_capacity(candidates.len());
        for &(s, e) in &sc.cand_ranges {
            if s == e {
                results.push(-20.0);
                continue;
            }
            let skip = shared_prefix_edges.min(e - s);
            let mut total_ln = 0.0f32;
            for &(parent_idx, target_tid) in &sc.cand_edges_flat[s + skip..e] {
                let pi = sc.pred_node_map[&parent_idx];
                let tid = (target_tid as usize).min(h.vocab_size - 1);
                let slot = sc.target_key_map[&(pi, tid)];
                let z = sc.target_logits[slot];
                total_ln += z - sc.row_lse[pi];
            }
            results.push(total_ln * inv_ln10);
        }
        results
    }
}

const MAX_TREE_NODES: usize = 1024;
const UNEVALUATED: u32 = u32::MAX;

struct PrefixNode {
    token_id: u16,
    parent: i32,
    pos: u16,
    eval_slot: u32,
    // Multiple Unicode scalars can map to the same UNK token.
    scalar: Option<char>,
}

/// Persistent branching cache for one model. Node handles live until a context
/// change or a capacity reset. Never evict a live beam partway through a decode.
pub struct KvTreeSession {
    nodes: Vec<PrefixNode>,
    edge_map: FxHashMap<(u32, u16), u32>,
    aliases: FxHashMap<(u32, char), u32>,
    ctx_root: u32,
    sc: NnScratch,
    pending: Vec<usize>,
    normed_q8: Vec<ActQ8Block>,
    row_lse: Vec<f32>,
    calls: (usize, usize, usize, usize),
}

impl KvTreeSession {
    /// Use the same model for the lifetime of this cache.
    pub fn new(nnlm: &NnlmView) -> Self {
        Self {
            nodes: Vec::new(),
            edge_map: FxHashMap::default(),
            aliases: FxHashMap::default(),
            ctx_root: 0,
            sc: NnScratch::new(nnlm.header.num_layers),
            pending: Vec::new(),
            normed_q8: Vec::new(),
            row_lse: Vec::new(),
            calls: Default::default(),
        }
    }

    /// Transformer calls/rows and vocabulary projection calls/rows since reset.
    pub fn batch_counts(&self) -> (usize, usize, usize, usize) {
        self.calls
    }

    pub fn reset_for_context(&mut self, nnlm: &NnlmView, context_prefix: &str) -> u32 {
        self.calls = Default::default();
        let h = &nnlm.header;
        let buf = &mut self.sc.tok_buf;
        buf.clear();
        nnlm.tokenizer.encode(context_prefix, buf);
        let start = buf.len().saturating_sub(if h.is_char_tokenizer() { 32 } else { 12 });
        let context = &buf[start..];
        if !self.nodes.is_empty()
            && self.nodes.len() < MAX_TREE_NODES
            && self.ctx_root as usize == context.len()
            && self.nodes[0].token_id == h.bos_token_id
            && self.nodes[1..=self.ctx_root as usize].iter().map(|n| n.token_id).eq(context.iter().copied())
        {
            return self.ctx_root;
        }
        self.nodes.clear();
        self.edge_map.clear();
        self.aliases.clear();
        self.sc.nodes.clear();
        self.sc.kv.truncate(0, 0, 0);
        self.normed_q8.clear();
        self.row_lse.clear();
        self.nodes.push(PrefixNode {
            token_id: h.bos_token_id,
            parent: -1,
            pos: 0,
            eval_slot: UNEVALUATED,
            scalar: None,
        });
        self.ctx_root = 0;
        for i in start..self.sc.tok_buf.len() {
            self.ctx_root = self.child(self.ctx_root, self.sc.tok_buf[i], None);
        }
        self.ctx_root
    }

    fn child(&mut self, parent: u32, tid: u16, scalar: Option<char>) -> u32 {
        let id = self.nodes.len() as u32;
        if let Some(&first) = self.edge_map.get(&(parent, tid)) {
            let Some(ch) = scalar else { return first };
            let stored = self.nodes[first as usize].scalar.get_or_insert(ch);
            if *stored == ch {
                return first;
            }
            if let Some(&other) = self.aliases.get(&(parent, ch)) {
                return other;
            }
            self.aliases.insert((parent, ch), id);
        } else {
            self.edge_map.insert((parent, tid), id);
        }
        let pos = (self.nodes[parent as usize].pos as usize + 1).min(MAX_ROPE_POS - 1);
        self.nodes.push(PrefixNode {
            token_id: tid,
            parent: parent as i32,
            pos: pos as u16,
            eval_slot: UNEVALUATED,
            scalar,
        });
        id
    }

    /// Return the terminal node and log10 probability relative to each parent.
    /// Parents must be handles from the current context. An empty step costs zero.
    pub fn score_extensions(&mut self, nnlm: &NnlmView, exts: &[(u32, &[u16])]) -> Vec<(u32, f32)> {
        self.score(nnlm, exts, |tokens, buf| {
            buf.extend_from_slice(tokens);
            None
        })
    }

    /// Tokenize each extension independently. Character mode preserves exact
    /// text identity even when distinct characters share one vocabulary ID.
    pub fn score_text_extensions(&mut self, nnlm: &NnlmView, exts: &[(u32, &str)]) -> Vec<(u32, f32)> {
        self.score(nnlm, exts, |text, buf| {
            nnlm.tokenizer.encode(text, buf);
            nnlm.header.is_char_tokenizer().then(|| text.chars())
        })
    }

    fn score<'a, T: Copy>(
        &mut self,
        nnlm: &NnlmView,
        exts: &[(u32, T)],
        encode: impl Fn(T, &mut Vec<u16>) -> Option<std::str::Chars<'a>>,
    ) -> Vec<(u32, f32)> {
        let mut result = Vec::with_capacity(exts.len());
        self.sc.cand_edges_flat.clear();
        self.sc.cand_ranges.clear();
        for &(mut cur, input) in exts {
            self.sc.tok_buf.clear();
            let mut chars = encode(input, &mut self.sc.tok_buf);
            let start = self.sc.cand_edges_flat.len();
            for i in 0..self.sc.tok_buf.len() {
                let tid = self.sc.tok_buf[i];
                self.sc.cand_edges_flat.push((cur as usize, tid));
                cur = self.child(cur, tid, chars.as_mut().and_then(Iterator::next));
            }
            self.sc.cand_ranges.push((start, self.sc.cand_edges_flat.len()));
            result.push((cur, 0.0));
        }

        let sc = &mut self.sc;
        let nodes = &mut self.nodes;
        // Mark on discovery so even a long shared chain is visited just once.
        self.pending.clear();
        for &(mut id, _) in &sc.cand_edges_flat {
            while nodes[id].eval_slot == UNEVALUATED {
                nodes[id].eval_slot = UNEVALUATED - 1;
                self.pending.push(id);
                let parent = nodes[id].parent;
                if parent < 0 {
                    break;
                }
                id = parent as usize;
            }
        }
        let h = &nnlm.header;
        let hidden = h.hidden_size;
        let nb = hidden / GROUP_SIZE;
        let stride = nb * Q8_0_BLOCK_BYTES;
        let emb = &nnlm.backing.as_bytes()[h.embed_off..h.embed_off + h.vocab_size * stride];
        let m = self.pending.len();
        if m > 0 {
            self.calls.0 += 1;
            self.calls.1 += m;
            let cached = sc.nodes.len();
            // ID breaks ties beyond the RoPE clamp. The dense workspace remaps
            // every ancestor link once, outside the layer and attention loops.
            self.pending.sort_unstable_by_key(|&i| (nodes[i].pos, i));
            for &id in &self.pending {
                nodes[id].eval_slot = sc.nodes.len() as u32;
                let n = &nodes[id];
                let parent = if n.parent < 0 { -1 } else { nodes[n.parent as usize].eval_slot as i32 };
                sc.nodes.push(TreeNode { token_id: n.token_id, parent, pos: n.pos });
            }
            nnlm.forward_tree(sc, cached, m, emb);
            rms_norm_and_quantize_parallel(
                &sc.x,
                &nnlm.final_norm,
                &mut sc.act_q8,
                m,
                hidden,
                h.rms_norm_eps,
            );
            self.normed_q8.extend_from_slice(&sc.act_q8[..m * nb]);
            self.row_lse.resize(cached + m, f32::NAN);
        }

        sc.pred_node_map.clear();
        sc.pred_nodes.clear();
        sc.act_q8.clear();
        sc.target_queries.clear();
        sc.target_logits.clear();
        sc.target_key_map.clear();
        for &(id, tid) in &sc.cand_edges_flat {
            let slot = nodes[id].eval_slot as usize;
            let tid = (tid as usize).min(h.vocab_size - 1);
            let key = (slot, tid);
            if sc.target_key_map.contains_key(&key) {
                continue;
            }
            let act = &self.normed_q8[slot * nb..(slot + 1) * nb];
            if self.row_lse[slot].is_finite() {
                // Cached logit values occupy a separate suffix of the output
                // workspace (the fused kernel requires exactly one slot per query).
                continue;
            }
            let pi = *sc.pred_node_map.entry(slot).or_insert_with(|| {
                sc.pred_nodes.push(slot);
                sc.act_q8.extend_from_slice(act);
                sc.pred_nodes.len() - 1
            });
            let idx = sc.target_queries.len();
            sc.target_key_map.insert(key, idx);
            sc.target_queries.push((tid, pi, idx));
        }
        let mp = sc.pred_nodes.len();
        if mp > 0 {
            self.calls.2 += 1;
            self.calls.3 += mp;
            sc.target_queries.sort_unstable_by_key(|q| q.0);
            sc.row_lse.resize(mp, 0.0);
            sc.target_logits.resize(sc.target_queries.len(), 0.0);
            gemm_q8_q8_lm_head_lse(
                emb,
                &sc.act_q8,
                mp,
                h.vocab_size,
                hidden,
                &mut sc.act_pack,
                &sc.target_queries,
                &mut sc.row_lse,
                &mut sc.target_logits,
            );
            for (i, &slot) in sc.pred_nodes.iter().enumerate() {
                self.row_lse[slot] = sc.row_lse[i];
            }
        }
        for (&(start, end), (_, delta)) in sc.cand_ranges.iter().zip(&mut result) {
            let mut ln = 0.0;
            for &(id, tid) in &sc.cand_edges_flat[start..end] {
                let slot = nodes[id].eval_slot as usize;
                let tid = (tid as usize).min(h.vocab_size - 1);
                let idx = *sc.target_key_map.entry((slot, tid)).or_insert_with(|| {
                    let row = &emb[tid * stride..(tid + 1) * stride];
                    let act = &self.normed_q8[slot * nb..(slot + 1) * nb];
                    sc.target_logits.push(kernels::dot_q8_q8(row, act));
                    sc.target_logits.len() - 1
                });
                ln += sc.target_logits[idx] - self.row_lse[slot];
            }
            *delta = ln * std::f32::consts::LOG10_E;
        }
        result
    }
}

// For short batches the pool barriers cost more than these per-token ops.
// GEMMs use their own parallel dispatch regardless of the token count.
#[inline]
fn for_token_rows(rows: usize, f: impl Fn(usize, usize) + Sync) {
    if rows < 16 {
        f(0, rows);
    } else {
        global_pool().parallel_range(rows, f);
    }
}

/// Fused parallel RMSNorm + Q8_0 quantization per row (keeps normed vector on stack/L1).
fn rms_norm_and_quantize_parallel(
    src: &[f32],
    weight: &[f32],
    dst: &mut Vec<ActQ8Block>,
    m: usize,
    hidden: usize,
    eps: f32,
) {
    let nb = hidden / GROUP_SIZE;
    dst.resize(m * nb, ActQ8Block::default());
    let dst_addr = dst.as_mut_ptr() as usize;
    for_token_rows(m, |r_start, r_end| {
        let dst_ptr = dst_addr as *mut ActQ8Block;
        let mut stack_buf = [0.0f32; 1024];
        let mut heap_buf: Vec<f32> = Vec::new();
        let normed: &mut [f32] = if hidden <= 1024 {
            &mut stack_buf[..hidden]
        } else {
            heap_buf.resize(hidden, 0.0);
            &mut heap_buf
        };
        for r in r_start..r_end {
            rms_norm_row(&src[r * hidden..(r + 1) * hidden], weight, normed, eps);
            let out_row = unsafe { std::slice::from_raw_parts_mut(dst_ptr.add(r * nb), nb) };
            quantize_row_q8(normed, out_row);
        }
    });
}

fn quantize_activations_parallel(src: &[f32], m: usize, k: usize, dst: &mut Vec<ActQ8Block>) {
    let nb = k / GROUP_SIZE;
    dst.resize(m * nb, ActQ8Block::default());
    let dst_addr = dst.as_mut_ptr() as usize;
    for_token_rows(m, |r_start, r_end| {
        let dst_ptr = dst_addr as *mut ActQ8Block;
        for r in r_start..r_end {
            let out_row = unsafe { std::slice::from_raw_parts_mut(dst_ptr.add(r * nb), nb) };
            quantize_row_q8(&src[r * k..(r + 1) * k], out_row);
        }
    });
}

#[inline]
fn rms_norm_row(src: &[f32], weight: &[f32], dst: &mut [f32], eps: f32) {
    let n = src.len();
    let mut s0 = 0.0f32;
    let mut s1 = 0.0f32;
    let mut s2 = 0.0f32;
    let mut s3 = 0.0f32;
    let mut i = 0usize;
    while i + 4 <= n {
        s0 += src[i] * src[i];
        s1 += src[i + 1] * src[i + 1];
        s2 += src[i + 2] * src[i + 2];
        s3 += src[i + 3] * src[i + 3];
        i += 4;
    }
    let mut ss = (s0 + s1) + (s2 + s3);
    while i < n {
        ss += src[i] * src[i];
        i += 1;
    }
    let inv = 1.0 / ((ss / (n as f32)) + eps).sqrt();
    for j in 0..n {
        dst[j] = src[j] * inv * weight[j];
    }
}

#[inline]
fn rms_norm_inplace(v: &mut [f32], weight: &[f32], eps: f32) {
    let n = v.len();
    let mut s0 = 0.0f32;
    let mut s1 = 0.0f32;
    let mut s2 = 0.0f32;
    let mut s3 = 0.0f32;
    let mut i = 0usize;
    while i + 4 <= n {
        s0 += v[i] * v[i];
        s1 += v[i + 1] * v[i + 1];
        s2 += v[i + 2] * v[i + 2];
        s3 += v[i + 3] * v[i + 3];
        i += 4;
    }
    let mut ss = (s0 + s1) + (s2 + s3);
    while i < n {
        ss += v[i] * v[i];
        i += 1;
    }
    let inv = 1.0 / ((ss / (n as f32)) + eps).sqrt();
    for j in 0..n {
        v[j] = v[j] * inv * weight[j];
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

    fn build_synthetic_nnlm(chars: bool) -> NnlmView {
        let vocab_size = 64usize;
        let hidden_size = 64usize;
        let intermediate_size = 128usize;
        let num_layers = 2usize;
        let num_heads = 2usize;
        let num_kv_heads = 1usize;
        let head_dim = 32usize;
        let bos_token_id = 0u32;
        let mut flags = FLAG_HAS_QK_NORM;
        let q_dim = num_heads * head_dim;
        let kv_dim = num_kv_heads * head_dim;

        // Tokenizer: map every byte `b` to token `1 + (b % 62)`, 0 merges
        let mut tok_blob = vec![0u8; 516];
        for b in 0..256usize {
            let tid = (1 + (b % 62)) as u16;
            tok_blob[b * 2..b * 2 + 2].copy_from_slice(&tid.to_le_bytes());
        }

        if chars {
            flags |= FLAG_CHAR_TOKENIZER | FLAG_TIED_EMBED;
            tok_blob = tokenizer::CTOK.to_vec();
        }

        let push_align64 = |v: &mut Vec<u8>| {
            while v.len() % 64 != 0 {
                v.push(0);
            }
        };
        let push_f32s = |v: &mut Vec<u8>, count: usize, base: f32| {
            for i in 0..count {
                let val = base + ((i % 7) as f32) * 0.05;
                v.extend_from_slice(&val.to_le_bytes());
            }
        };
        let push_q4 = |v: &mut Vec<u8>, rows: usize, cols: usize, seed: usize| {
            let nb = cols / GROUP_SIZE;
            for r in 0..rows {
                for b in 0..nb {
                    let sc: u16 = 0x2C00; // f16 0.0625
                    v.extend_from_slice(&sc.to_le_bytes());
                    for j in 0..16 {
                        let lo = ((r * 3 + b * 5 + j + seed) % 15) as u8;
                        let hi = ((r * 7 + b * 2 + j * 3 + seed) % 15) as u8;
                        v.push(lo | (hi << 4));
                    }
                }
            }
        };

        let mut buf = vec![0u8; HEADER_SIZE];
        let tok_off = buf.len();
        buf.extend_from_slice(&tok_blob);
        let tok_len = tok_blob.len();
        push_align64(&mut buf);

        let embed_off = buf.len();
        let emb_nb = hidden_size / GROUP_SIZE;
        for r in 0..vocab_size {
            for b in 0..emb_nb {
                let sc: u16 = 0x2E00;
                buf.extend_from_slice(&sc.to_le_bytes());
                for j in 0..32 {
                    let q = (((r * 17 + b * 11 + j * 5) % 120) as i32 - 60) as i8;
                    buf.push(q as u8);
                }
            }
        }
        push_align64(&mut buf);

        let layers_off = buf.len();
        let mut layer_stride = 0usize;
        for l in 0..num_layers {
            let start = buf.len();
            push_f32s(&mut buf, hidden_size, 1.0); // in_norm
            push_f32s(&mut buf, hidden_size, 1.0); // post_norm
            push_f32s(&mut buf, head_dim, 1.0); // q_norm
            push_f32s(&mut buf, head_dim, 1.0); // k_norm
            push_align64(&mut buf);
            push_q4(&mut buf, q_dim, hidden_size, l * 10 + 1);
            push_align64(&mut buf);
            push_q4(&mut buf, kv_dim, hidden_size, l * 10 + 2);
            push_align64(&mut buf);
            push_q4(&mut buf, kv_dim, hidden_size, l * 10 + 3);
            push_align64(&mut buf);
            push_q4(&mut buf, hidden_size, q_dim, l * 10 + 4);
            push_align64(&mut buf);
            push_q4(&mut buf, intermediate_size, hidden_size, l * 10 + 5);
            push_align64(&mut buf);
            push_q4(&mut buf, intermediate_size, hidden_size, l * 10 + 6);
            push_align64(&mut buf);
            push_q4(&mut buf, hidden_size, intermediate_size, l * 10 + 7);
            push_align64(&mut buf);
            layer_stride = buf.len() - start;
        }

        let final_norm_off = buf.len();
        push_f32s(&mut buf, hidden_size, 1.0);

        // Fill header
        buf[0..4].copy_from_slice(NNLM_MAGIC);
        buf[4..8].copy_from_slice(&NNLM_VERSION.to_le_bytes());
        buf[8..12].copy_from_slice(&(vocab_size as u32).to_le_bytes());
        buf[12..16].copy_from_slice(&(hidden_size as u32).to_le_bytes());
        buf[16..20].copy_from_slice(&(intermediate_size as u32).to_le_bytes());
        buf[20..24].copy_from_slice(&(num_layers as u32).to_le_bytes());
        buf[24..28].copy_from_slice(&(num_heads as u32).to_le_bytes());
        buf[28..32].copy_from_slice(&(num_kv_heads as u32).to_le_bytes());
        buf[32..36].copy_from_slice(&(head_dim as u32).to_le_bytes());
        buf[36..40].copy_from_slice(&bos_token_id.to_le_bytes());
        buf[40..44].copy_from_slice(&flags.to_le_bytes());
        buf[44..48].copy_from_slice(&1e-6f32.to_le_bytes());
        buf[48..52].copy_from_slice(&10000.0f32.to_le_bytes());
        buf[52..60].copy_from_slice(&(tok_off as u64).to_le_bytes());
        buf[60..68].copy_from_slice(&(tok_len as u64).to_le_bytes());
        buf[68..76].copy_from_slice(&(embed_off as u64).to_le_bytes());
        buf[76..84].copy_from_slice(&(layers_off as u64).to_le_bytes());
        buf[84..92].copy_from_slice(&(layer_stride as u64).to_le_bytes());
        buf[92..100].copy_from_slice(&(final_norm_off as u64).to_le_bytes());

        NnlmView::from_bytes(buf).expect("synthetic nnlm")
    }

    #[test]
    fn incremental_tree_exact_branching_and_lazy_leaves() {
        for chars in [true, false] {
            let model = build_synthetic_nnlm(chars);
            let mut tree = KvTreeSession::new(&model);
            let ctx = "A".repeat(40);
            let root = tree.reset_for_context(&model, &ctx);
            let first = tree.score_text_extensions(&model, &[(root, "A"), (root, "?")]);
            assert_eq!(tree.batch_counts(), (1, root as usize + 1, 1, 1));
            let batch = [(first[0].0, "AA"), (first[0].0, "A?"), (first[1].0, "A"), (root, "AAA")];
            let expected = model.score_candidates(&ctx, &["AAA", "AA?", "?A", "AAA"]);
            for round in 0..2 {
                assert_eq!(root, tree.reset_for_context(&model, &ctx));
                let got = tree.score_text_extensions(&model, &batch);
                assert_eq!(got[0].0, got[3].0);
                for i in 0..4 {
                    let base = if i == 3 { 0.0 } else { first[i / 2].1 };
                    assert!((got[i].1 + base - expected[i]).abs() <= 1e-4);
                }
                if round == 1 {
                    assert_eq!(tree.batch_counts(), (0, 0, 0, 0));
                }
            }
            let root = tree.reset_for_context(&model, "");
            assert_eq!(root, 0);
            let ids = model.encode_text("A");
            let got = tree.score_extensions(&model, &[(root, &ids)]);
            assert!((got[0].1 - model.score_candidates("", &["A"])[0]).abs() <= 1e-4);
        }
    }

    #[test]
    fn tree_soft_limit_keeps_live_handles_until_reset() {
        let model = build_synthetic_nnlm(true);
        let mut tree = KvTreeSession::new(&model);
        let root = tree.reset_for_context(&model, "");
        let words: Vec<_> =
            (0..MAX_TREE_NODES).map(|i| char::from_u32(0x5000 + i as u32).unwrap().to_string()).collect();
        let batch: Vec<_> = words.iter().map(|w| (root, w.as_str())).collect();
        let scores = tree.score_text_extensions(&model, &batch);
        assert_eq!(tree.nodes.len(), MAX_TREE_NODES + 1);
        assert_eq!(tree.row_lse.len(), 1);
        let leaf = scores.last().unwrap().0;
        let extended = tree.score_text_extensions(&model, &[(leaf, "A"), (leaf, "")]);
        assert!(extended[0].1.is_finite());
        assert_eq!(extended[1], (leaf, 0.0));
        tree.reset_for_context(&model, "");
        assert_eq!(tree.nodes.len(), 1);
        assert!(tree.row_lse.is_empty());
    }

    #[test]
    fn char_context_and_ranking() {
        let model = build_synthetic_nnlm(true);
        assert!(model.header.is_char_tokenizer());
        let ctx = "的".repeat(24);
        let candidates = ["的的", "的A", "的?"];
        let cold = model.score_candidates(&ctx, &candidates);
        assert_eq!(cold, model.score_candidates(&ctx, &candidates));
        let ranked = model.score_candidates_for_ranking(&ctx, &candidates);
        for i in 0..3 {
            for j in 0..i {
                assert_eq!(cold[i].total_cmp(&cold[j]), ranked[i].total_cmp(&ranked[j]));
            }
        }
        let changed = format!("{}{}", "A".repeat(12), "的".repeat(12));
        assert_ne!(cold, model.score_candidates(&changed, &candidates));
    }

    #[test]
    fn test_prefix_kv_cache_and_ranking_skip_exact_parity() {
        let model = build_synthetic_nnlm(false);

        // 1. Warm cache with context + prefix, then extend candidates sharing the prefix
        let cands_a = ["abcdef", "abcxyz", "abcmno"];
        let _ = model.score_candidates("ctx123", &cands_a);

        let cands_b = ["abcdef12", "abcdef34", "abcxyz99"];
        let cached_b = model.score_candidates("ctx123", &cands_b);
        model.clear_kv_cache();
        let cold_b = model.score_candidates("ctx123", &cands_b);
        for i in 0..cands_b.len() {
            let d = (cached_b[i] - cold_b[i]).abs();
            assert!(d < 1e-4, "KV cache parity mismatch at {i}: cached={} cold={} diff={d}", cached_b[i], cold_b[i]);
        }

        // 2. Context switch invalidates stale suffix and matches cold evaluation
        let cands_c = ["hello1", "hello2"];
        let cached_c = model.score_candidates("otherctx", &cands_c);
        model.clear_kv_cache();
        let cold_c = model.score_candidates("otherctx", &cands_c);
        for i in 0..cands_c.len() {
            let d = (cached_c[i] - cold_c[i]).abs();
            assert!(d < 1e-4, "KV switch parity mismatch at {i}: cached={} cold={} diff={d}", cached_c[i], cold_c[i]);
        }

        // 3. `score_candidates_for_ranking` skips shared prefix `lm_head` while preserving exact score diffs
        let cands_shared = ["prefix_alpha", "prefix_beta", "prefix_gamma"];
        let exact = model.score_candidates("ctx123", &cands_shared);
        let ranked = model.score_candidates_for_ranking("ctx123", &cands_shared);
        for i in 1..cands_shared.len() {
            let diff_exact = exact[i] - exact[0];
            let diff_rank = ranked[i] - ranked[0];
            assert!(
                (diff_exact - diff_rank).abs() < 1e-4,
                "ranking skip diff mismatch at {i}: exact_delta={diff_exact} rank_delta={diff_rank}"
            );
        }
    }

    #[test]
    fn test_nnlm_header_rejects_invalid_hyperparameters() {
        let model = build_synthetic_nnlm(false);
        let good = model.backing.as_bytes().to_vec();

        // rms_norm_eps <= 0
        let mut bad_eps = good.clone();
        bad_eps[44..48].copy_from_slice(&0.0f32.to_le_bytes());
        assert!(NnlmView::from_bytes(bad_eps).is_err());

        // rope_theta <= 0
        let mut bad_theta = good.clone();
        bad_theta[48..52].copy_from_slice(&(-1.0f32).to_le_bytes());
        assert!(NnlmView::from_bytes(bad_theta).is_err());

        // bos_token_id >= vocab_size
        let mut bad_bos = good.clone();
        bad_bos[36..40].copy_from_slice(&999u32.to_le_bytes());
        assert!(NnlmView::from_bytes(bad_bos).is_err());
    }
}
