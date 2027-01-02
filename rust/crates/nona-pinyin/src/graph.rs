use smallvec::SmallVec;
use crate::fuzzy::{expand_fuzzy, FuzzyFlags};
use crate::shuangpin::ShuangpinScheme;
use crate::syllable::{qwerty_prefix_syllables, Final, Initial, SyllableId};
use crate::t9::{t9_exact_syllables, t9_initial_abbrevs, t9_prefix_syllables};

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub enum SegEdgeKind {
    /// Complete valid syllable matching the full span.
    Full,
    /// Locked syllable selected explicitly by user on T9 left panel.
    Locked,
    /// Single-initial or partial abbreviation (e.g. `zh`, `n`, or T9 tail prefix).
    Abbrev,
    /// Explicit separator `'` (cost 0, advances position without emitting syllable).
    Separator,
}

#[derive(Clone, Debug)]
pub struct SegEdge {
    pub begin: u16,
    pub end: u16,
    pub kind: SegEdgeKind,
    /// True iff this edge only exists because `end == input.len()` (tail incomplete-syllable prefix
    /// or last-column fallback abbrev) and vanishes once more input is appended.
    pub is_tail_only: bool,
    /// Candidate `(SyllableId, penalty_q1000)` on this span.
    pub syllables: SmallVec<[(SyllableId, i16); 8]>,
}

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub struct SyllableLock {
    pub begin: u16,
    pub end: u16,
    pub syllable: SyllableId,
}

/// Up to 2 physically adjacent alternative keys at a single input byte position,
/// paired with a negative log10 spatial penalty in `q1000` units (e.g. `-650`).
#[derive(Copy, Clone, Eq, PartialEq, Debug, Default)]
pub struct KeyAlts {
    pub alts: [(u8, i16); 2],
    pub len: u8,
}

impl KeyAlts {
    pub const NONE: KeyAlts = KeyAlts {
        alts: [(0, 0), (0, 0)],
        len: 0,
    };

    #[inline]
    pub fn from_slice(items: &[(u8, i16)]) -> Self {
        let mut out = Self::NONE;
        for &(ch, pen) in items {
            if out.len >= 2 {
                break;
            }
            if ch != 0 && pen < 0 {
                out.alts[out.len as usize] = (ch.to_ascii_lowercase(), pen);
                out.len += 1;
            }
        }
        out
    }

    #[inline]
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    #[inline]
    pub fn as_slice(&self) -> &[(u8, i16)] {
        &self.alts[..self.len.min(2) as usize]
    }

    /// Pack up to 2 `(alt_ascii, penalty_magnitude_u16)` entries into a 64-bit integer for zero-alloc JNI transport.
    /// Format: `[alt0_ch:8][alt0_mag:16][alt1_ch:8][alt1_mag:16][reserved:16]`. `0u64` means `KeyAlts::NONE`.
    #[inline]
    pub fn pack_u64(self) -> u64 {
        let mut raw = 0u64;
        if self.len >= 1 {
            let (c0, p0) = self.alts[0];
            let m0 = (-p0).clamp(1, 30_000) as u64;
            raw |= (c0 as u64) | (m0 << 8);
        }
        if self.len >= 2 {
            let (c1, p1) = self.alts[1];
            let m1 = (-p1).clamp(1, 30_000) as u64;
            raw |= ((c1 as u64) << 24) | (m1 << 32);
        }
        raw
    }

    #[inline]
    pub fn unpack_u64(raw: u64) -> Self {
        if raw == 0 {
            return Self::NONE;
        }
        let mut out = Self::NONE;
        let c0 = (raw & 0xFF) as u8;
        let m0 = ((raw >> 8) & 0xFFFF) as u16;
        if c0 != 0 && m0 > 0 {
            out.alts[0] = (c0.to_ascii_lowercase(), -(m0.min(30_000) as i16));
            out.len = 1;
        }
        let c1 = ((raw >> 24) & 0xFF) as u8;
        let m1 = ((raw >> 32) & 0xFFFF) as u16;
        if c1 != 0 && m1 > 0 && out.len < 2 {
            out.alts[out.len as usize] = (c1.to_ascii_lowercase(), -(m1.min(30_000) as i16));
            out.len += 1;
        }
        out
    }
}

#[inline]
fn merge_syl_pen(list: &mut SmallVec<[(SyllableId, i16); 8]>, syl: SyllableId, pen: i16) {
    if let Some(existing) = list.iter_mut().find(|(id, _)| *id == syl) {
        if pen > existing.1 {
            existing.1 = pen;
        }
    } else {
        list.push((syl, pen));
    }
}

/// Compact flat DAG over byte positions `0..=len`.
#[derive(Clone, Debug)]
pub struct SegmentGraph {
    pub input: String,
    /// Edges grouped by `end` position (`edges_ending_at[pos]`) for fast forward DP / Arena expansion.
    pub edges_ending_at: Vec<Vec<SegEdge>>,
    /// Edges grouped by `begin` position (`edges_starting_at[pos]`) for left-panel T9 options & traversal.
    pub edges_starting_at: Vec<Vec<SegEdge>>,
    /// Earliest non-tail column (`<= len`) that may differ from `input[..len-1]` (e.g. an interior
    /// fallback edge just materialized or T9 full-input rescue started). `usize::MAX` if invariant.
    pub changed_from: usize,
    /// Earliest non-tail column (`<= len`) that may change when appending another character
    /// (`len -> len + 1`). `usize::MAX` if all non-tail columns are append-invariant.
    pub future_unstable_from: usize,
}

impl Default for SegmentGraph {
    fn default() -> Self {
        Self {
            input: String::new(),
            edges_ending_at: Vec::new(),
            edges_starting_at: Vec::new(),
            changed_from: usize::MAX,
            future_unstable_from: usize::MAX,
        }
    }
}

impl SegmentGraph {
    pub fn len(&self) -> usize {
        self.input.len()
    }

    pub fn is_empty(&self) -> bool {
        self.input.is_empty()
    }

    fn new(input: &str) -> Self {
        let n = input.len();
        Self {
            input: input.to_string(),
            edges_ending_at: vec![Vec::new(); n + 1],
            edges_starting_at: vec![Vec::new(); n + 1],
            changed_from: usize::MAX,
            future_unstable_from: usize::MAX,
        }
    }

    fn push_edge(&mut self, edge: SegEdge) {
        let b = edge.begin as usize;
        let e = edge.end as usize;
        self.edges_starting_at[b].push(edge.clone());
        self.edges_ending_at[e].push(edge);
    }
}

/// Build a deduplicated T9 segmentation DAG over digit string `digits` (characters `'2'..='9'` and `'1'`/`'\''` separators).
pub fn build_t9_graph(
    digits: &str,
    locks: &[SyllableLock],
    fuzzy: FuzzyFlags,
    allow_abbrev: bool,
    max_abbr_len: usize,
) -> SegmentGraph {
    build_t9_graph_with_alts(digits, &[], locks, fuzzy, allow_abbrev, max_abbr_len)
}

/// Build a deduplicated T9 segmentation DAG with optional strict seam-only alternative digits per position.
/// When `key_alts` is empty (or all entries are `KeyAlts::NONE`), output is identical to `build_t9_graph`.
pub fn build_t9_graph_with_alts(
    digits: &str,
    key_alts: &[KeyAlts],
    locks: &[SyllableLock],
    fuzzy: FuzzyFlags,
    allow_abbrev: bool,
    max_abbr_len: usize,
) -> SegmentGraph {
    let mut g = SegmentGraph::new(digits);
    let bytes = digits.as_bytes();
    let n = bytes.len();
    if n == 0 {
        return g;
    }

    // Track reachable start positions (position 0 is always reachable).
    let mut reachable = vec![false; n + 1];
    reachable[0] = true;

    let find_lock_at = |pos: usize| -> Option<SyllableLock> {
        locks.iter().copied().find(|lk| lk.begin as usize == pos && (lk.end as usize) <= n)
    };

    for start in 0..n {
        if !reachable[start] {
            continue;
        }
        // Separator `'1'` or `'\''`
        if bytes[start] == b'\'' || bytes[start] == b'1' {
            g.push_edge(SegEdge {
                begin: start as u16,
                end: (start + 1) as u16,
                kind: SegEdgeKind::Separator,
                is_tail_only: false,
                syllables: SmallVec::new(),
            });
            reachable[start + 1] = true;
            continue;
        }

        // If a user lock begins at `start`, enforce it exclusively.
        if let Some(lk) = find_lock_at(start) {
            let mut syls = SmallVec::new();
            syls.push((lk.syllable, 0));
            g.push_edge(SegEdge {
                begin: lk.begin,
                end: lk.end,
                kind: SegEdgeKind::Locked,
                is_tail_only: false,
                syllables: syls,
            });
            reachable[lk.end as usize] = true;
            continue;
        }

        // Prevent edges from crossing into a locked span.
        let max_end = locks
            .iter()
            .filter(|lk| (lk.begin as usize) > start)
            .map(|lk| lk.begin as usize)
            .min()
            .unwrap_or(n)
            .min(start + 6);

        let mut added_any = false;
        for end in (start + 1)..=max_end {
            if bytes[end - 1] == b'\'' || bytes[end - 1] == b'1' {
                break;
            }
            let span = &digits[start..end];
            let exact = t9_exact_syllables(span);
            let mut full_syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
            for &s in exact {
                for (fs, pen) in expand_fuzzy(s, fuzzy) {
                    merge_syl_pen(&mut full_syls, fs, pen);
                }
            }
            // Strict seam-only spatial drift on T9: allow at most 1 drifted digit and ONLY on spans >= 3 digits
            // so 1–2 digit short syllables (e.g. `ni`, `wo`, `de`) never get polluted by neighbor keys.
            if key_alts.len() >= end && (end - start) >= 3 {
                let mut buf = [0u8; 6];
                let slen = end - start;
                buf[..slen].copy_from_slice(&bytes[start..end]);
                for pos in start..end {
                    let ka = key_alts[pos];
                    if ka.is_empty() {
                        continue;
                    }
                    let orig = buf[pos - start];
                    for &(alt_d, alt_pen) in ka.as_slice() {
                        if !(b'2'..=b'9').contains(&alt_d) || alt_d == orig {
                            continue;
                        }
                        buf[pos - start] = alt_d;
                        if let Ok(alt_span) = std::str::from_utf8(&buf[..slen]) {
                            for &s in t9_exact_syllables(alt_span) {
                                for (fs, fpen) in expand_fuzzy(s, fuzzy) {
                                    merge_syl_pen(&mut full_syls, fs, fpen.saturating_add(alt_pen));
                                }
                            }
                        }
                    }
                    buf[pos - start] = orig;
                }
            }
            if !full_syls.is_empty() {
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Full,
                    is_tail_only: false,
                    syllables: full_syls,
                });
                reachable[end] = true;
                added_any = true;
            }

            // Initial-only abbreviations for short queries (<= max_abbr_len).
            // Kept strictly position-local (independent of total string length `n` once `n > max_abbr_len`)
            // so Arena columns are invariant across append & O(1) backspace.
            let len = end - start;
            if allow_abbrev && n <= max_abbr_len && len <= 2 {
                let mut abbrevs: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
                for &ab in t9_initial_abbrevs(span) {
                    abbrevs.push((ab, -750));
                }
                if !abbrevs.is_empty() {
                    g.push_edge(SegEdge {
                        begin: start as u16,
                        end: end as u16,
                        kind: SegEdgeKind::Abbrev,
                        is_tail_only: false,
                        syllables: abbrevs,
                    });
                    reachable[end] = true;
                    added_any = true;
                }
            }
        }

        // Tail incomplete-syllable prefix reaching end of input (e.g. `9466` -> `zhong`, `5466` -> `jiong`),
        // matching v0.1 libime Stage 2. Only when `max_end == n` and span len >= 2 without exact match.
        if max_end == n {
            let tail_len = n - start;
            if (2..=5).contains(&tail_len) {
                let tail_span = &digits[start..n];
                let has_sep = tail_span.bytes().any(|b| b == b'\'' || b == b'1');
                if !has_sep && t9_exact_syllables(tail_span).is_empty() {
                    let prefs = t9_prefix_syllables(tail_span);
                    if !prefs.is_empty() {
                        let mut syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
                        for &ps in prefs.iter().take(16) {
                            syls.push((ps, -900));
                        }
                        g.push_edge(SegEdge {
                            begin: start as u16,
                            end: n as u16,
                            kind: SegEdgeKind::Abbrev,
                            is_tail_only: true,
                            syllables: syls,
                        });
                        reachable[n] = true;
                        added_any = true;
                    }
                }
            }
        }

        // Fallback single-digit abbrev so the graph never dead-ends on unusual input
        if !added_any {
            let span = &digits[start..start + 1];
            let mut syls = SmallVec::new();
            for &ab in t9_initial_abbrevs(span) {
                syls.push((ab, -2000));
            }
            if !syls.is_empty() {
                let is_last = start + 1 == n;
                if !is_last {
                    let prev_len = n - 1 - start;
                    let cur_len = n - start;
                    let has_alts = key_alts.len() > start
                        && key_alts[start..n.min(key_alts.len())].iter().any(|k| !k.is_empty());
                    if prev_len <= 1
                        || has_alts
                        || (prev_len <= 5 && !t9_prefix_syllables(&digits[start..n - 1]).is_empty())
                    {
                        g.changed_from = g.changed_from.min(start + 1);
                    }
                    if has_alts
                        || (cur_len <= 5 && !t9_prefix_syllables(&digits[start..n]).is_empty())
                    {
                        g.future_unstable_from = g.future_unstable_from.min(start + 1);
                    }
                }
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: (start + 1) as u16,
                    kind: SegEdgeKind::Abbrev,
                    is_tail_only: is_last,
                    syllables: syls,
                });
                reachable[start + 1] = true;
            }
        }
    }

    // The next digit removes initial abbreviations from every earlier column.
    if allow_abbrev && n == max_abbr_len {
        g.future_unstable_from = 1;
    }

    // Full-input abbrev rescue when `n > max_abbr_len` and exact full syllables failed to reach `n`
    // (matches v0.1 libime `canReachEnd` fallback).
    if allow_abbrev && n > max_abbr_len && !reachable[n] {
        let mut rescued = build_t9_graph_with_alts(digits, key_alts, locks, fuzzy, true, n);
        rescued.changed_from = 1;
        rescued.future_unstable_from = 1;
        return rescued;
    }

    g
}

/// Build a deduplicated 26-key Full Pinyin segmentation DAG.
pub fn build_qwerty_graph(input: &str, fuzzy: FuzzyFlags) -> SegmentGraph {
    build_qwerty_graph_with_alts(input, &[], fuzzy)
}

/// Build a deduplicated 26-key Full Pinyin segmentation DAG with optional spatial touch-drift alternatives.
/// When `key_alts` is empty (or all entries are `KeyAlts::NONE`), output is identical to `build_qwerty_graph`.
pub fn build_qwerty_graph_with_alts(
    input: &str,
    key_alts: &[KeyAlts],
    fuzzy: FuzzyFlags,
) -> SegmentGraph {
    let lower = input.to_ascii_lowercase();
    let mut g = SegmentGraph::new(&lower);
    let bytes = lower.as_bytes();
    let n = bytes.len();
    if n == 0 {
        return g;
    }

    let mut reachable = vec![false; n + 1];
    reachable[0] = true;

    for start in 0..n {
        if !reachable[start] {
            continue;
        }
        if bytes[start] == b'\'' {
            g.push_edge(SegEdge {
                begin: start as u16,
                end: (start + 1) as u16,
                kind: SegEdgeKind::Separator,
                is_tail_only: false,
                syllables: SmallVec::new(),
            });
            reachable[start + 1] = true;
            continue;
        }

        let max_end = (start + 6).min(n);
        let mut added_any = false;
        for end in (start + 1)..=max_end {
            if bytes[end - 1] == b'\'' {
                break;
            }
            let span = &lower[start..end];
            let parsed_full = SyllableId::parse(span);
            let mut full_syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
            if let Some(id) = parsed_full {
                for (fs, pen) in expand_fuzzy(id, fuzzy) {
                    merge_syl_pen(&mut full_syls, fs, pen);
                }
            }

            // Spatial touch-drift expansion for QWERTY: pick up to 2 drifted positions in `start..end`
            // (with smallest penalty magnitude) and emit valid Mandarin full syllables with summed spatial penalty.
            if key_alts.len() >= end {
                let slen = end - start;
                let mut drifted: SmallVec<[(usize, i16); 6]> = SmallVec::new();
                for pos in start..end {
                    let ka = key_alts[pos];
                    if !ka.is_empty() {
                        drifted.push((pos - start, ka.alts[0].1));
                    }
                }
                if !drifted.is_empty() {
                    if drifted.len() > 2 {
                        drifted.sort_unstable_by(|a, b| b.1.cmp(&a.1));
                        drifted.truncate(2);
                    }
                    let mut buf = [0u8; 6];
                    buf[..slen].copy_from_slice(&bytes[start..end]);
                    // 1-position substitutions
                    for &(rel, _) in &drifted {
                        let ka = key_alts[start + rel];
                        let orig = buf[rel];
                        for &(alt_c, alt_p) in ka.as_slice() {
                            if !alt_c.is_ascii_lowercase() || alt_c == orig {
                                continue;
                            }
                            buf[rel] = alt_c;
                            if let Ok(alt_s) = std::str::from_utf8(&buf[..slen]) {
                                if let Some(id) = SyllableId::parse(alt_s) {
                                    for (fs, fpen) in expand_fuzzy(id, fuzzy) {
                                        merge_syl_pen(&mut full_syls, fs, fpen.saturating_add(alt_p));
                                    }
                                }
                            }
                        }
                        buf[rel] = orig;
                    }
                    // 2-position substitutions (only when 2 positions drifted in the same syllable)
                    if drifted.len() == 2 {
                        let r0 = drifted[0].0;
                        let r1 = drifted[1].0;
                        let ka0 = key_alts[start + r0];
                        let ka1 = key_alts[start + r1];
                        let orig0 = buf[r0];
                        let orig1 = buf[r1];
                        for &(c0, p0) in ka0.as_slice() {
                            if !c0.is_ascii_lowercase() || c0 == orig0 {
                                continue;
                            }
                            buf[r0] = c0;
                            for &(c1, p1) in ka1.as_slice() {
                                if !c1.is_ascii_lowercase() || c1 == orig1 {
                                    continue;
                                }
                                let sum_p = p0.saturating_add(p1);
                                if sum_p < -2800 {
                                    continue;
                                }
                                buf[r1] = c1;
                                if let Ok(alt_s) = std::str::from_utf8(&buf[..slen]) {
                                    if let Some(id) = SyllableId::parse(alt_s) {
                                        for (fs, fpen) in expand_fuzzy(id, fuzzy) {
                                            merge_syl_pen(&mut full_syls, fs, fpen.saturating_add(sum_p));
                                        }
                                    }
                                }
                            }
                        }
                        let _ = orig0;
                        let _ = orig1;
                    }
                }
            }

            if !full_syls.is_empty() {
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Full,
                    is_tail_only: false,
                    syllables: full_syls,
                });
                reachable[end] = true;
                added_any = true;
            }
            // Emit initial abbreviation even for `m`, `n`, `r` (whose single-letter strings also parse
            // as rare interjection/alias syllables) so `nh` -> 你好, `rm` -> 人民, `my` -> 没有 work!
            // Single-letter `z`, `c`, `s` also match retroflex initials `zh`, `ch`, `sh` (matching
            // standard Chinese IME abbreviation UX: `wsm` -> 为什么, `ssm` -> 是什么, `zgr` -> 中国人, `cfl` -> 吃饭了).
            let mut abbr_syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
            if parsed_full.is_none() || (span.len() == 1 && matches!(span, "m" | "n" | "r")) {
                if let Some(ini) = Initial::from_str(span).filter(|&i| i != Initial::Zero) {
                    let ab = SyllableId::new(ini, Final::Zero);
                    for (fs, pen) in expand_fuzzy(ab, fuzzy) {
                        merge_syl_pen(&mut abbr_syls, fs, pen - 1000);
                    }
                    if span.len() == 1 {
                        let retroflex = match ini {
                            Initial::Z => Some(Initial::ZH),
                            Initial::C => Some(Initial::CH),
                            Initial::S => Some(Initial::SH),
                            _ => None,
                        };
                        if let Some(rf) = retroflex {
                            merge_syl_pen(&mut abbr_syls, SyllableId::new(rf, Final::Zero), -1040);
                        }
                    }
                }
            }
            // Single-letter spatial drift for initial abbreviations (e.g. drifted `wsm`)
            if span.len() == 1 && key_alts.len() > start {
                for &(alt_c, alt_p) in key_alts[start].as_slice() {
                    if !alt_c.is_ascii_lowercase() || alt_c == bytes[start] {
                        continue;
                    }
                    let one = [alt_c];
                    if let Ok(as_str) = std::str::from_utf8(&one) {
                        if let Some(ini) = Initial::from_str(as_str).filter(|&i| i != Initial::Zero) {
                            let ab = SyllableId::new(ini, Final::Zero);
                            let base_p = alt_p.saturating_sub(1000);
                            for (fs, pen) in expand_fuzzy(ab, fuzzy) {
                                merge_syl_pen(&mut abbr_syls, fs, pen.saturating_add(base_p));
                            }
                            let retroflex = match ini {
                                Initial::Z => Some(Initial::ZH),
                                Initial::C => Some(Initial::CH),
                                Initial::S => Some(Initial::SH),
                                _ => None,
                            };
                            if let Some(rf) = retroflex {
                                merge_syl_pen(
                                    &mut abbr_syls,
                                    SyllableId::new(rf, Final::Zero),
                                    alt_p.saturating_sub(1040),
                                );
                            }
                        }
                    }
                }
            }
            if !abbr_syls.is_empty() {
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Abbrev,
                    is_tail_only: false,
                    syllables: abbr_syls,
                });
                reachable[end] = true;
                added_any = true;
            }
        }

        // Partial-final tail matching at end of input (e.g. `zhon` -> `zhong`, `don` -> `dong`, `jion` -> `jiong`)
        if n - start >= 2 && n - start <= 5 {
            let tail = &lower[start..n];
            if !tail.contains('\'') && SyllableId::parse(tail).is_none() {
                let prefs = qwerty_prefix_syllables(tail);
                if !prefs.is_empty() {
                    let mut syls = SmallVec::new();
                    for &ps in prefs.iter().take(12) {
                        for (fs, pen) in expand_fuzzy(ps, fuzzy) {
                            let adj = pen - 900;
                            if let Some(existing) = syls.iter_mut().find(|(id, _)| *id == fs) {
                                if adj > existing.1 {
                                    existing.1 = adj;
                                }
                            } else {
                                syls.push((fs, adj));
                            }
                        }
                    }
                    if !syls.is_empty() {
                        g.push_edge(SegEdge {
                            begin: start as u16,
                            end: n as u16,
                            kind: SegEdgeKind::Abbrev,
                            is_tail_only: true,
                            syllables: syls,
                        });
                        reachable[n] = true;
                        added_any = true;
                    }
                }
            }
        }

        // Prevent dead-end on stray `i`/`u`/`v` inside QWERTY input by treating as zero-cost separator hop.
        // No Mandarin syllable ever begins with `i`, `u`, or `v`, so unless spatial drift alternatives
        // exist at `start`, this separator edge is permanently invariant across all future appends/pops.
        if !added_any {
            let can_gain_later = !matches!(bytes[start], b'i' | b'u' | b'v')
                || (key_alts.len() > start && !key_alts[start].is_empty());
            let is_last = start + 1 == n;
            let tail_only = can_gain_later && is_last;
            if can_gain_later && !is_last && start + 6 > n {
                g.changed_from = g.changed_from.min(start + 1);
                g.future_unstable_from = g.future_unstable_from.min(start + 1);
            }
            g.push_edge(SegEdge {
                begin: start as u16,
                end: (start + 1) as u16,
                kind: SegEdgeKind::Separator,
                is_tail_only: tail_only,
                syllables: SmallVec::new(),
            });
            reachable[start + 1] = true;
        }
    }

    g
}

/// Build a Shuangpin segmentation DAG (2-key pairs + optional trailing 1-key initial abbrev).
pub fn build_shuangpin_graph(
    input: &str,
    scheme: ShuangpinScheme,
    fuzzy: FuzzyFlags,
) -> SegmentGraph {
    let lower = input.to_ascii_lowercase();
    let mut g = SegmentGraph::new(&lower);
    let bytes = lower.as_bytes();
    let n = bytes.len();
    if n == 0 {
        return g;
    }

    let mut pos = 0;
    while pos < n {
        if bytes[pos] == b'\'' {
            g.push_edge(SegEdge {
                begin: pos as u16,
                end: (pos + 1) as u16,
                kind: SegEdgeKind::Separator,
                is_tail_only: false,
                syllables: SmallVec::new(),
            });
            pos += 1;
            continue;
        }
        if pos + 2 <= n && scheme.is_valid_key(bytes[pos]) && scheme.is_valid_key(bytes[pos + 1]) {
            let pair = &lower[pos..pos + 2];
            let matched = scheme.lookup_pair(pair);
            if !matched.is_empty() {
                let mut syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
                for &s in matched {
                    for (fs, pen) in expand_fuzzy(s, fuzzy) {
                        if !syls.iter().any(|(id, _)| *id == fs) {
                            syls.push((fs, pen));
                        }
                    }
                }
                g.push_edge(SegEdge {
                    begin: pos as u16,
                    end: (pos + 2) as u16,
                    kind: SegEdgeKind::Full,
                    is_tail_only: false,
                    syllables: syls,
                });
                pos += 2;
                continue;
            }
        }
        // Single-key trailing or fallback initial abbreviation (with fuzzy expansion + `;` safe skip)
        let single = scheme.lookup_single(bytes[pos]);
        if single.is_empty() {
            g.push_edge(SegEdge {
                begin: pos as u16,
                end: (pos + 1) as u16,
                kind: SegEdgeKind::Separator,
                is_tail_only: false,
                syllables: SmallVec::new(),
            });
        } else {
            let mut syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
            for &s in single {
                for (fs, pen) in expand_fuzzy(s, fuzzy) {
                    let adj = pen - 1000;
                    if let Some(existing) = syls.iter_mut().find(|(id, _)| *id == fs) {
                        if adj > existing.1 {
                            existing.1 = adj;
                        }
                    } else {
                        syls.push((fs, adj));
                    }
                }
            }
            g.push_edge(SegEdge {
                begin: pos as u16,
                end: (pos + 1) as u16,
                kind: SegEdgeKind::Abbrev,
                is_tail_only: false,
                syllables: syls,
            });
        }
        pos += 1;
    }

    g
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_t9_xian_ambiguity_and_lock() {
        // 9426 -> xian, xi'an, zhan, etc.
        let g = build_t9_graph("9426", &[], FuzzyFlags::empty(), true, 6);
        let full_4 = g.edges_ending_at[4]
            .iter()
            .find(|e| e.begin == 0 && e.kind == SegEdgeKind::Full)
            .expect("0..4 full edge");
        assert!(full_4.syllables.iter().any(|(s, _)| *s == SyllableId::parse("xian").unwrap()));
        assert!(full_4.syllables.iter().any(|(s, _)| *s == SyllableId::parse("zhan").unwrap()));
        // Also 0..2 (xi) + 2..4 (an)
        assert!(g.edges_ending_at[2].iter().any(|e| e.begin == 0 && e.syllables.iter().any(|(s, _)| *s == SyllableId::parse("xi").unwrap())));
        assert!(g.edges_ending_at[4].iter().any(|e| e.begin == 2 && e.syllables.iter().any(|(s, _)| *s == SyllableId::parse("an").unwrap())));

        // Lock 0..2 to `xi` -> prevents 0..4 `zhan`
        let locks = [SyllableLock { begin: 0, end: 2, syllable: SyllableId::parse("xi").unwrap() }];
        let g_locked = build_t9_graph("9426", &locks, FuzzyFlags::empty(), true, 6);
        assert!(g_locked.edges_ending_at[4].iter().all(|e| e.begin != 0));
    }

    #[test]
    fn test_shuangpin_xiaohe() {
        // 小鹤双拼: ni hc -> ni hao; vs -> zhong; gu -> shu
        let g = build_shuangpin_graph("nihc", ShuangpinScheme::Xiaohe, FuzzyFlags::empty());
        assert_eq!(g.edges_ending_at[2].len(), 1);
        assert!(g.edges_ending_at[2][0].syllables.iter().any(|(s, _)| *s == SyllableId::parse("ni").unwrap()));
        assert!(g.edges_ending_at[4][0].syllables.iter().any(|(s, _)| *s == SyllableId::parse("hao").unwrap()));
    }

    #[test]
    fn test_fuzzy_expansion() {
        let zhi = SyllableId::parse("zhi").unwrap();
        let ex = expand_fuzzy(zhi, FuzzyFlags::Z_ZH);
        assert!(ex.iter().any(|(s, p)| *s == SyllableId::parse("zi").unwrap() && *p < 0));
    }

    #[test]
    fn test_t9_abbrev_zh_ch_sh_and_tail_prefix() {
        // '9' -> zh, '4' -> g; '7' -> sh, '5' -> j; '2' -> ch
        let g = build_t9_graph("94", &[], FuzzyFlags::empty(), true, 6);
        assert!(g.edges_ending_at[1].iter().any(|e| e.kind == SegEdgeKind::Abbrev
            && e.syllables.iter().any(|(s, _)| s.initial() == Initial::ZH && s.fin() == Final::Zero)));
        let g75 = build_t9_graph("75", &[], FuzzyFlags::empty(), true, 6);
        assert!(g75.edges_ending_at[1].iter().any(|e| e.kind == SegEdgeKind::Abbrev
            && e.syllables.iter().any(|(s, _)| s.initial() == Initial::SH && s.fin() == Final::Zero)));
        // Tail incomplete syllable prefix: 9466 -> zhong
        let g_tail = build_t9_graph("9466", &[], FuzzyFlags::empty(), true, 6);
        assert!(g_tail.edges_ending_at[4].iter().any(|e| e.begin == 0
            && e.syllables.iter().any(|(s, _)| *s == SyllableId::parse("zhong").unwrap())));
        // Rare nasal interjections m/n excluded from exact T9
        assert!(t9_exact_syllables("6").iter().all(|s| {
            let py = s.to_pinyin_string();
            py != "m" && py != "n"
        }));
    }

    #[test]
    fn test_qwerty_mnr_abbrev_tail_prefix_and_stray_recovery() {
        let g_nh = build_qwerty_graph("nh", FuzzyFlags::empty());
        assert!(g_nh.edges_ending_at[1].iter().any(|e| e.kind == SegEdgeKind::Abbrev
            && e.syllables.iter().any(|(s, _)| s.initial() == Initial::N && s.fin() == Final::Zero)));
        let g_tail = build_qwerty_graph("zhon", FuzzyFlags::empty());
        assert!(g_tail.edges_ending_at[4].iter().any(|e| e.begin == 0
            && e.syllables.iter().any(|(s, _)| *s == SyllableId::parse("zhong").unwrap())));
        // Stray 'u'/'v' does not dead-end the graph
        let g_stray = build_qwerty_graph("niuvhao", FuzzyFlags::empty());
        assert!(!g_stray.edges_ending_at[7].is_empty());
    }

    #[test]
    fn test_sogou_shuangpin_u_umlaut_and_unicode_tones() {
        // Sogou Shuangpin maps ü (Final::V) to 'y' (ny -> nv, ly -> lv); Ziranma keeps 'v'.
        let sg = build_shuangpin_graph("nyly", ShuangpinScheme::Sogou, FuzzyFlags::empty());
        assert!(sg.edges_ending_at[2][0]
            .syllables
            .iter()
            .any(|(s, _)| *s == SyllableId::parse("nv").unwrap()));
        assert!(sg.edges_ending_at[4][0]
            .syllables
            .iter()
            .any(|(s, _)| *s == SyllableId::parse("lv").unwrap()));

        let zm = build_shuangpin_graph("nvlv", ShuangpinScheme::Ziranma, FuzzyFlags::empty());
        assert!(zm.edges_ending_at[2][0]
            .syllables
            .iter()
            .any(|(s, _)| *s == SyllableId::parse("nv").unwrap()));

        // Unicode ü/üe + tone digits + tone diacritics in encode_pinyin_sequence
        let seq = crate::syllable::encode_pinyin_sequence("lü3 nü3 ni3 hao3 huā lǜ").unwrap();
        assert_eq!(seq.len(), 6);
        assert_eq!(seq[0], SyllableId::parse("lv").unwrap());
        assert_eq!(seq[1], SyllableId::parse("nv").unwrap());
        assert_eq!(seq[2], SyllableId::parse("ni").unwrap());
        assert_eq!(seq[3], SyllableId::parse("hao").unwrap());
        assert_eq!(seq[4], SyllableId::parse("hua").unwrap());
        assert_eq!(seq[5], SyllableId::parse("lv").unwrap());
        for s in seq {
            assert_eq!(s.pinyin_len(), s.to_pinyin_string().len());
        }

        // Single-letter z/c/s must emit retroflex zh/ch/sh abbrev even with fuzzy OFF (`wsm` -> 为什么)
        let gw = build_qwerty_graph("wsm", FuzzyFlags::empty());
        assert!(gw.edges_ending_at[2]
            .iter()
            .any(|e| e.kind == SegEdgeKind::Abbrev
                && e.syllables.iter().any(|(s, _)| s.initial() == Initial::SH)));
    }

    #[test]
    fn test_spatial_key_alts_qwerty_and_t9() {
        // Pack / unpack roundtrip
        let ka = KeyAlts::from_slice(&[(b'I', -650), (b'o', -1200)]);
        assert_eq!(KeyAlts::unpack_u64(ka.pack_u64()), ka);
        assert_eq!(KeyAlts::unpack_u64(0), KeyAlts::NONE);

        // QWERTY drift: `nuhap` with `u`->`i` (-650) and `p`->`o` (-600) recovers `ni` + `hao`
        let alts = [
            KeyAlts::NONE,
            KeyAlts::from_slice(&[(b'i', -650)]),
            KeyAlts::NONE,
            KeyAlts::NONE,
            KeyAlts::from_slice(&[(b'o', -600)]),
        ];
        let g = build_qwerty_graph_with_alts("nuhap", &alts, FuzzyFlags::empty());
        assert!(g.edges_ending_at[2]
            .iter()
            .any(|e| e.begin == 0
                && e.kind == SegEdgeKind::Full
                && e.syllables.iter().any(|&(s, p)| s == SyllableId::parse("ni").unwrap() && p == -650)));
        assert!(g.edges_ending_at[5]
            .iter()
            .any(|e| e.begin == 2
                && e.kind == SegEdgeKind::Full
                && e.syllables.iter().any(|&(s, p)| s == SyllableId::parse("hao").unwrap() && p == -600)));

        // T9 strict seam drift: `64423` with pos 4 (`3` -> `6`, -1800) recovers `hao` at 2..5
        let t9_alts = [
            KeyAlts::NONE,
            KeyAlts::NONE,
            KeyAlts::NONE,
            KeyAlts::NONE,
            KeyAlts::from_slice(&[(b'6', -1800)]),
        ];
        let gt = build_t9_graph_with_alts("64423", &t9_alts, &[], FuzzyFlags::empty(), true, 6);
        assert!(gt.edges_ending_at[5]
            .iter()
            .any(|e| e.begin == 2
                && e.kind == SegEdgeKind::Full
                && e.syllables.iter().any(|&(s, p)| s == SyllableId::parse("hao").unwrap() && p == -1800)));
    }

    #[test]
    fn test_t9_short_key_alts_does_not_panic_on_fallback_edge() {
        // Trigger the single-digit fallback (`!added_any`) when `start < key_alts.len() < digits.len()`
        let short_alts = [
            KeyAlts::NONE,
            KeyAlts::from_slice(&[(b'3', -1800)]),
            KeyAlts::NONE,
        ];
        let g = build_t9_graph_with_alts("7777777", &short_alts, &[], FuzzyFlags::empty(), false, 0);
        assert_eq!(g.len(), 7);
        assert!(!g.edges_ending_at[7].is_empty());
    }
}
