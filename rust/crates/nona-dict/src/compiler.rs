use std::collections::VecDeque;
use std::fs::File;
use std::io::Write;
use std::path::Path;
use rustc_hash::FxHashMap;
use nona_pinyin::{pinyin_to_t9_digits, SyllableId};
use crate::format::{
    NdictHeader, Posting, SylNode, T9Node, FLAG_HAS_LM_IDS, FLAG_LM_PRESORTED, HEADER_SIZE,
    HEADER_SIZE_V2, NDICT_MAGIC, NDICT_MAGIC_V2,
};
use crate::DictError;

#[derive(Clone, Debug)]
pub struct DictEntryInput {
    pub word: String,
    pub syllables: Vec<SyllableId>,
    /// Log10 probability (<= 0.0), quantized to `i16` (`cost * 1000.0`).
    pub log10_prob: f32,
}

#[derive(Default)]
struct BuildSylNode {
    syl_id: u16,
    children: Vec<usize>,
    posting_ids: Vec<u32>,
}

#[derive(Default)]
struct BuildT9Node {
    children: [u32; 8], // 0 = absent, else index into build_t9_nodes
    posting_ids: Vec<u32>,
}

pub fn compile_entries_to_file(
    entries: &[DictEntryInput],
    out_path: impl AsRef<Path>,
) -> Result<usize, DictError> {
    let bytes = compile_entries_to_bytes(entries)?;
    write_atomic(&bytes, out_path)
}

/// Compile entries pre-sorting every node's postings by `(dict_cost + rank_fn(word))` descending.
pub fn compile_entries_to_file_ranked<F: Fn(&str) -> i32>(
    entries: &[DictEntryInput],
    out_path: impl AsRef<Path>,
    rank_fn: F,
) -> Result<usize, DictError> {
    let bytes = compile_entries_to_bytes_ranked(entries, Some(&rank_fn))?;
    write_atomic(&bytes, out_path)
}

/// Compile entries into `.ndict` v2, embedding pre-resolved LM word IDs tied to `(lm_crc32, lm_vocab_count)`
/// and pre-sorting every node's postings by `(dict_cost + rank_fn(word, lm_word_id))` descending.
pub fn compile_entries_to_file_with_lm<W, R>(
    entries: &[DictEntryInput],
    out_path: impl AsRef<Path>,
    lm_crc32: u32,
    lm_vocab_count: u32,
    word_id_fn: W,
    rank_fn: R,
) -> Result<usize, DictError>
where
    W: Fn(&str) -> u32,
    R: Fn(&str, u32) -> i32,
{
    let bytes = compile_entries_to_bytes_with_lm(
        entries,
        lm_crc32,
        lm_vocab_count,
        &word_id_fn,
        &rank_fn,
    )?;
    write_atomic(&bytes, out_path)
}

fn write_atomic(bytes: &[u8], out_path: impl AsRef<Path>) -> Result<usize, DictError> {
    let tmp = out_path.as_ref().with_extension("ndict.tmp");
    {
        let mut f = File::create(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
    }
    std::fs::rename(&tmp, out_path)?;
    Ok(bytes.len())
}

/// Compile entries into a zero-copy `.ndict` byte buffer in O(N) time.
pub fn compile_entries_to_bytes(entries: &[DictEntryInput]) -> Result<Vec<u8>, DictError> {
    compile_entries_to_bytes_ranked(entries, None::<&fn(&str) -> i32>)
}

pub fn compile_entries_to_bytes_ranked<F: Fn(&str) -> i32>(
    entries: &[DictEntryInput],
    rank_fn: Option<&F>,
) -> Result<Vec<u8>, DictError> {
    compile_entries_internal(
        entries,
        None::<(u32, u32, &fn(&str) -> u32)>,
        rank_fn.map(|f| move |w: &str, _wid: u32| f(w)),
    )
}

pub fn compile_entries_to_bytes_with_lm<W, R>(
    entries: &[DictEntryInput],
    lm_crc32: u32,
    lm_vocab_count: u32,
    word_id_fn: &W,
    rank_fn: &R,
) -> Result<Vec<u8>, DictError>
where
    W: Fn(&str) -> u32,
    R: Fn(&str, u32) -> i32,
{
    compile_entries_internal(
        entries,
        Some((lm_crc32, lm_vocab_count, word_id_fn)),
        Some(move |w: &str, wid: u32| rank_fn(w, wid)),
    )
}

fn compile_entries_internal<W, R>(
    entries: &[DictEntryInput],
    lm_meta: Option<(u32, u32, &W)>,
    rank_fn: Option<R>,
) -> Result<Vec<u8>, DictError>
where
    W: Fn(&str) -> u32,
    R: Fn(&str, u32) -> i32,
{
    // 1. Deduplicate identical `(syllables, word)` keeping best log10_prob.
    let mut dedup: FxHashMap<(Vec<SyllableId>, String), i16> = FxHashMap::default();
    dedup.reserve(entries.len());
    for e in entries {
        if e.word.is_empty()
            || e.syllables.is_empty()
            || e.syllables.len() > 64
            || e.word.len() > u16::MAX as usize
        {
            continue;
        }
        let q = (e.log10_prob * 1000.0).round().clamp(-32000.0, 15000.0) as i16;
        dedup
            .entry((e.syllables.clone(), e.word.clone()))
            .and_modify(|old| {
                if q > *old {
                    *old = q;
                }
            })
            .or_insert(q);
    }

    // 2. Build syllable trie & deduplicated string/syl_seq pools.
    let mut syl_nodes = vec![BuildSylNode::default()];
    let mut syl_child_map: Vec<FxHashMap<u16, usize>> = vec![FxHashMap::default()];
    let mut strings_pool: Vec<u8> = Vec::new();
    let mut string_map: FxHashMap<String, (u32, u16)> = FxHashMap::default();
    let mut syl_seqs_pool: Vec<u16> = Vec::new();
    let mut syl_seq_map: FxHashMap<Vec<SyllableId>, u32> = FxHashMap::default();

    struct RawPost {
        word_off: u32,
        word_len: u16,
        cost_q1000: i16,
        sort_score: i32,
        syl_seq_off: u32,
        lm_word_id: u32,
        t9_digits: String,
    }
    let mut raw_posts: Vec<RawPost> = Vec::with_capacity(dedup.len());
    let mut word_id_cache: FxHashMap<u32, u32> = FxHashMap::default();

    // Group entries by syllable sequence to insert cleanly into syllable trie.
    for ((syls, word), cost_q1000) in dedup {
        let (word_off, word_len, lm_word_id) = if let Some(&loc) = string_map.get(&word) {
            let wid = word_id_cache.get(&loc.0).copied().unwrap_or(u32::MAX);
            (loc.0, loc.1, wid)
        } else {
            let off = u32::try_from(strings_pool.len())
                .map_err(|_| DictError::Corrupted("string pool exceeds u32"))?;
            let len = u16::try_from(word.len())
                .map_err(|_| DictError::Corrupted("word length exceeds u16"))?;
            let wid = lm_meta.map(|(_, _, f)| f(&word)).unwrap_or(u32::MAX);
            if lm_meta.is_some() {
                word_id_cache.insert(off, wid);
            }
            strings_pool.extend_from_slice(word.as_bytes());
            string_map.insert(word, (off, len));
            (off, len, wid)
        };
        let word_str = unsafe {
            std::str::from_utf8_unchecked(&strings_pool[word_off as usize..word_off as usize + word_len as usize])
        };
        let sort_score = (cost_q1000 as i32)
            .saturating_add(rank_fn.as_ref().map(|f| f(word_str, lm_word_id)).unwrap_or(0));

        let syl_seq_off = if let Some(&off) = syl_seq_map.get(&syls) {
            off
        } else {
            let off = u32::try_from(syl_seqs_pool.len())
                .map_err(|_| DictError::Corrupted("syllable pool exceeds u32"))?;
            let slen = u16::try_from(syls.len())
                .map_err(|_| DictError::Corrupted("syllable count exceeds u16"))?;
            syl_seqs_pool.push(slen);
            for s in &syls {
                syl_seqs_pool.push(s.0);
            }
            syl_seq_map.insert(syls.clone(), off);
            off
        };

        // Compute T9 digits for this syllable sequence
        let mut t9_digits = String::with_capacity(syls.len() * 4);
        for &s in &syls {
            t9_digits.push_str(&pinyin_to_t9_digits(&s.to_pinyin_string()));
        }

        let mut cur = 0usize;
        for &s in &syls {
            let next = if let Some(&nid) = syl_child_map[cur].get(&s.0) {
                nid
            } else {
                let nid = syl_nodes.len();
                syl_nodes.push(BuildSylNode {
                    syl_id: s.0,
                    children: Vec::new(),
                    posting_ids: Vec::new(),
                });
                syl_child_map.push(FxHashMap::default());
                syl_child_map[cur].insert(s.0, nid);
                syl_nodes[cur].children.push(nid);
                nid
            };
            cur = next;
        }
        let pid = raw_posts.len() as u32;
        syl_nodes[cur].posting_ids.push(pid);
        raw_posts.push(RawPost {
            word_off,
            word_len,
            cost_q1000,
            sort_score,
            syl_seq_off,
            lm_word_id,
            t9_digits,
        });
    }

    // 3. BFS-pack syllable trie so every node's children are contiguous & sorted by `syl_id`,
    //    and every node's postings are contiguous & sorted by `cost_q1000` descending.
    let mut packed_syl_nodes: Vec<SylNode> = Vec::with_capacity(syl_nodes.len());
    let mut final_postings: Vec<Posting> = Vec::with_capacity(raw_posts.len());
    let mut final_lm_ids: Vec<u32> = if lm_meta.is_some() {
        Vec::with_capacity(raw_posts.len())
    } else {
        Vec::new()
    };
    let mut final_sort_scores: Vec<i32> = Vec::with_capacity(raw_posts.len());
    let mut raw_to_final_post: Vec<u32> = vec![0; raw_posts.len()];

    let mut bfs: VecDeque<usize> = VecDeque::new();
    let mut old_to_new: Vec<u32> = vec![0; syl_nodes.len()];
    bfs.push_back(0);
    packed_syl_nodes.push(SylNode::default());

    while let Some(old_id) = bfs.pop_front() {
        let new_id = old_to_new[old_id] as usize;
        let mut children = std::mem::take(&mut syl_nodes[old_id].children);
        children.sort_unstable_by_key(|&c| syl_nodes[c].syl_id);
        let child_start = u32::try_from(packed_syl_nodes.len())
            .map_err(|_| DictError::Corrupted("syl nodes exceed u32"))?;
        let child_count = u16::try_from(children.len())
            .map_err(|_| DictError::Corrupted("syl child count exceeds u16"))?;
        for &c in &children {
            let cid = packed_syl_nodes.len() as u32;
            old_to_new[c] = cid;
            packed_syl_nodes.push(SylNode {
                syl_id: syl_nodes[c].syl_id,
                ..Default::default()
            });
            bfs.push_back(c);
        }

        let mut pids = std::mem::take(&mut syl_nodes[old_id].posting_ids);
        pids.sort_unstable_by(|&a, &b| {
            raw_posts[b as usize]
                .sort_score
                .cmp(&raw_posts[a as usize].sort_score)
                .then_with(|| raw_posts[a as usize].word_off.cmp(&raw_posts[b as usize].word_off))
        });
        let post_start = final_postings.len() as u32;
        let post_count = pids.len() as u32;
        for pid in pids {
            let rp = &raw_posts[pid as usize];
            let final_id = final_postings.len() as u32;
            raw_to_final_post[pid as usize] = final_id;
            final_sort_scores.push(rp.sort_score);
            if lm_meta.is_some() {
                final_lm_ids.push(rp.lm_word_id);
            }
            final_postings.push(Posting {
                word_off: rp.word_off,
                word_len: rp.word_len,
                cost_q1000: rp.cost_q1000,
                syl_seq_off: rp.syl_seq_off,
            });
        }

        packed_syl_nodes[new_id].child_count = child_count;
        packed_syl_nodes[new_id].child_start = child_start;
        packed_syl_nodes[new_id].post_start = post_start;
        packed_syl_nodes[new_id].post_count = post_count;
    }

    // 4. Build derived T9 digit trie over `t9_digits` pointing to `final_postings` indices.
    let mut t9_build = vec![BuildT9Node::default()];
    for (raw_pid, rp) in raw_posts.iter().enumerate() {
        if rp.t9_digits.is_empty() || rp.t9_digits.len() > 64 {
            continue;
        }
        let mut cur = 0usize;
        let mut ok = true;
        for b in rp.t9_digits.bytes() {
            if !(b'2'..=b'9').contains(&b) {
                ok = false;
                break;
            }
            let d = (b - b'2') as usize;
            let next = t9_build[cur].children[d];
            if next == 0 {
                let nid = t9_build.len() as u32;
                t9_build[cur].children[d] = nid;
                t9_build.push(BuildT9Node::default());
                cur = nid as usize;
            } else {
                cur = next as usize;
            }
        }
        if ok {
            t9_build[cur].posting_ids.push(raw_to_final_post[raw_pid]);
        }
    }

    // 5. BFS-pack T9 trie with 8-bit child mask & cost-sorted posting index slice.
    let mut packed_t9_nodes: Vec<T9Node> = Vec::with_capacity(t9_build.len());
    let mut packed_t9_idx: Vec<u32> = Vec::with_capacity(final_postings.len());
    let mut t9_bfs: VecDeque<usize> = VecDeque::new();
    let mut t9_old_to_new: Vec<u32> = vec![0; t9_build.len()];
    t9_bfs.push_back(0);
    packed_t9_nodes.push(T9Node::default());

    while let Some(old_id) = t9_bfs.pop_front() {
        let new_id = t9_old_to_new[old_id] as usize;
        let children = t9_build[old_id].children;
        let mut mask = 0u8;
        let child_start = packed_t9_nodes.len() as u32;
        for (d, &cid_old) in children.iter().enumerate() {
            if cid_old != 0 {
                mask |= 1u8 << d;
                let cid_new = packed_t9_nodes.len() as u32;
                t9_old_to_new[cid_old as usize] = cid_new;
                packed_t9_nodes.push(T9Node::default());
                t9_bfs.push_back(cid_old as usize);
            }
        }
        let mut pids = std::mem::take(&mut t9_build[old_id].posting_ids);
        pids.sort_unstable_by(|&a, &b| {
            final_sort_scores[b as usize]
                .cmp(&final_sort_scores[a as usize])
                .then_with(|| a.cmp(&b))
        });
        // Cap per-T9-node postings to u16::MAX (never exceeded in practice)
        if pids.len() > u16::MAX as usize {
            pids.truncate(u16::MAX as usize);
        }
        let post_start = packed_t9_idx.len() as u32;
        let post_count = pids.len() as u16;
        packed_t9_idx.extend_from_slice(&pids);

        packed_t9_nodes[new_id] = T9Node {
            child_mask: mask,
            _pad: 0,
            post_count,
            child_start,
            post_start,
        };
    }

    // 6. Serialize aligned sections into single byte buffer.
    let align4 = |v: &mut Vec<u8>| {
        while v.len() % 4 != 0 {
            v.push(0);
        }
    };

    let is_v2 = lm_meta.is_some();
    let hdr_sz = if is_v2 { HEADER_SIZE_V2 } else { HEADER_SIZE };
    let mut out = vec![0u8; hdr_sz];

    let checked_u32 = |v: usize, msg: &'static str| -> Result<u32, DictError> {
        u32::try_from(v).map_err(|_| DictError::Corrupted(msg))
    };

    let syl_nodes_off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
    for n in &packed_syl_nodes {
        out.extend_from_slice(&n.syl_id.to_le_bytes());
        out.extend_from_slice(&n.child_count.to_le_bytes());
        out.extend_from_slice(&n.child_start.to_le_bytes());
        out.extend_from_slice(&n.post_start.to_le_bytes());
        out.extend_from_slice(&n.post_count.to_le_bytes());
    }
    align4(&mut out);

    let t9_nodes_off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
    for n in &packed_t9_nodes {
        out.push(n.child_mask);
        out.push(0);
        out.extend_from_slice(&n.post_count.to_le_bytes());
        out.extend_from_slice(&n.child_start.to_le_bytes());
        out.extend_from_slice(&n.post_start.to_le_bytes());
    }
    align4(&mut out);

    let t9_idx_off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
    for &idx in &packed_t9_idx {
        out.extend_from_slice(&idx.to_le_bytes());
    }
    align4(&mut out);

    let postings_off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
    for p in &final_postings {
        out.extend_from_slice(&p.word_off.to_le_bytes());
        out.extend_from_slice(&p.word_len.to_le_bytes());
        out.extend_from_slice(&p.cost_q1000.to_le_bytes());
        out.extend_from_slice(&p.syl_seq_off.to_le_bytes());
    }
    align4(&mut out);

    let syl_seqs_off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
    for &s in &syl_seqs_pool {
        out.extend_from_slice(&s.to_le_bytes());
    }
    align4(&mut out);

    let strings_off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
    out.extend_from_slice(&strings_pool);

    let (lm_crc32, lm_vocab_count, lm_ids_off) = if let Some((crc, vocab, _)) = lm_meta {
        align4(&mut out);
        let off = checked_u32(out.len(), "ndict exceeds 4GiB")?;
        for &wid in &final_lm_ids {
            out.extend_from_slice(&wid.to_le_bytes());
        }
        (crc, vocab, off)
    } else {
        (0, 0, 0)
    };
    let _ = checked_u32(out.len(), "ndict exceeds 4GiB")?;

    let crc = crc32fast::hash(&out[hdr_sz..]);
    let mut flags = if rank_fn.is_some() { FLAG_LM_PRESORTED } else { 0 };
    if is_v2 {
        flags |= FLAG_HAS_LM_IDS;
    }
    let header = NdictHeader {
        magic: if is_v2 { NDICT_MAGIC_V2 } else { NDICT_MAGIC },
        crc32: crc,
        flags,
        entry_count: final_postings.len() as u32,
        syl_nodes_off,
        syl_nodes_len: packed_syl_nodes.len() as u32,
        t9_nodes_off,
        t9_nodes_len: packed_t9_nodes.len() as u32,
        t9_idx_off,
        t9_idx_len: packed_t9_idx.len() as u32,
        postings_off,
        postings_len: final_postings.len() as u32,
        syl_seqs_off,
        syl_seqs_len: syl_seqs_pool.len() as u32,
        strings_off,
        strings_len: strings_pool.len() as u32,
        lm_crc32,
        lm_vocab_count,
        lm_ids_off,
    };
    if is_v2 {
        out[0..HEADER_SIZE_V2].copy_from_slice(&header.to_bytes_v2());
    } else {
        out[0..HEADER_SIZE].copy_from_slice(&header.to_bytes());
    }
    Ok(out)
}
