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
    /// Candidate `(SyllableId, penalty_q1000)` on this span.
    pub syllables: SmallVec<[(SyllableId, i16); 8]>,
}

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub struct SyllableLock {
    pub begin: u16,
    pub end: u16,
    pub syllable: SyllableId,
}

/// Compact flat DAG over byte positions `0..=len`.
#[derive(Clone, Debug, Default)]
pub struct SegmentGraph {
    pub input: String,
    /// Edges grouped by `end` position (`edges_ending_at[pos]`) for fast forward DP / Arena expansion.
    pub edges_ending_at: Vec<Vec<SegEdge>>,
    /// Edges grouped by `begin` position (`edges_starting_at[pos]`) for left-panel T9 options & traversal.
    pub edges_starting_at: Vec<Vec<SegEdge>>,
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
            if !exact.is_empty() {
                let mut syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
                for &s in exact {
                    for (fs, pen) in expand_fuzzy(s, fuzzy) {
                        if let Some(existing) = syls.iter_mut().find(|(id, _)| *id == fs) {
                            if pen > existing.1 {
                                existing.1 = pen;
                            }
                        } else {
                            syls.push((fs, pen));
                        }
                    }
                }
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Full,
                    syllables: syls,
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
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: (start + 1) as u16,
                    kind: SegEdgeKind::Abbrev,
                    syllables: syls,
                });
                reachable[start + 1] = true;
            }
        }
    }

    // Full-input abbrev rescue when `n > max_abbr_len` and exact full syllables failed to reach `n`
    // (matches v0.1 libime `canReachEnd` fallback).
    if allow_abbrev && n > max_abbr_len && !reachable[n] {
        return build_t9_graph(digits, locks, fuzzy, true, n);
    }

    g
}

/// Build a deduplicated 26-key Full Pinyin segmentation DAG.
pub fn build_qwerty_graph(input: &str, fuzzy: FuzzyFlags) -> SegmentGraph {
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
            if let Some(id) = parsed_full {
                let syls = expand_fuzzy(id, fuzzy);
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Full,
                    syllables: syls,
                });
                reachable[end] = true;
                added_any = true;
            }
            // Emit initial abbreviation even for `m`, `n`, `r` (whose single-letter strings also parse
            // as rare interjection/alias syllables) so `nh` -> 你好, `rm` -> 人民, `my` -> 没有 work!
            // Single-letter `z`, `c`, `s` also match retroflex initials `zh`, `ch`, `sh` (matching
            // standard Chinese IME abbreviation UX: `wsm` -> 为什么, `ssm` -> 是什么, `zgr` -> 中国人, `cfl` -> 吃饭了).
            if parsed_full.is_none() || (span.len() == 1 && matches!(span, "m" | "n" | "r")) {
                if let Some(ini) = Initial::from_str(span).filter(|&i| i != Initial::Zero) {
                    let ab = SyllableId::new(ini, Final::Zero);
                    let mut syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
                    for (fs, pen) in expand_fuzzy(ab, fuzzy) {
                        syls.push((fs, pen - 1000));
                    }
                    if span.len() == 1 {
                        let retroflex = match ini {
                            Initial::Z => Some(Initial::ZH),
                            Initial::C => Some(Initial::CH),
                            Initial::S => Some(Initial::SH),
                            _ => None,
                        };
                        if let Some(rf) = retroflex {
                            let rf_ab = SyllableId::new(rf, Final::Zero);
                            if !syls.iter().any(|(id, _)| *id == rf_ab) {
                                syls.push((rf_ab, -1040));
                            }
                        }
                    }
                    g.push_edge(SegEdge {
                        begin: start as u16,
                        end: end as u16,
                        kind: SegEdgeKind::Abbrev,
                        syllables: syls,
                    });
                    reachable[end] = true;
                    added_any = true;
                }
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
                            syllables: syls,
                        });
                        reachable[n] = true;
                        added_any = true;
                    }
                }
            }
        }

        // Prevent dead-end on stray `i`/`u`/`v` inside QWERTY input by treating as zero-cost separator hop
        if !added_any {
            g.push_edge(SegEdge {
                begin: start as u16,
                end: (start + 1) as u16,
                kind: SegEdgeKind::Separator,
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
}
