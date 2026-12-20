use smallvec::SmallVec;
use crate::fuzzy::{expand_fuzzy, FuzzyFlags};
use crate::shuangpin::ShuangpinScheme;
use crate::syllable::{Final, Initial, SyllableId};
use crate::t9::{t9_exact_syllables, t9_initial_abbrevs};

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
                    abbrevs.push((ab, -1200));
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
        for end in (start + 1)..=max_end {
            if bytes[end - 1] == b'\'' {
                break;
            }
            let span = &lower[start..end];
            if let Some(id) = SyllableId::parse(span) {
                let syls = expand_fuzzy(id, fuzzy);
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Full,
                    syllables: syls,
                });
                reachable[end] = true;
            } else if let Some(ini) = Initial::from_str(span).filter(|&i| i != Initial::Zero) {
                let ab = SyllableId::new(ini, Final::Zero);
                let mut syls = SmallVec::new();
                for (fs, pen) in expand_fuzzy(ab, fuzzy) {
                    syls.push((fs, pen - 1000));
                }
                g.push_edge(SegEdge {
                    begin: start as u16,
                    end: end as u16,
                    kind: SegEdgeKind::Abbrev,
                    syllables: syls,
                });
                reachable[end] = true;
            }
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
        // Single-key trailing or fallback initial abbreviation
        let single = scheme.lookup_single(bytes[pos]);
        let mut syls: SmallVec<[(SyllableId, i16); 8]> = SmallVec::new();
        for &s in single {
            syls.push((s, -1000));
        }
        g.push_edge(SegEdge {
            begin: pos as u16,
            end: (pos + 1) as u16,
            kind: SegEdgeKind::Abbrev,
            syllables: syls,
        });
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
}
