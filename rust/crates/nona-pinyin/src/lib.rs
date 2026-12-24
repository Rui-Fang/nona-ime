//! Core Mandarin Pinyin phonology, 16-bit syllable encoding, fuzzy rules,
//! T9 digit mapping, 6 Shuangpin schemes, and compact segmentation graphs.

pub mod fuzzy;
pub mod graph;
pub mod shuangpin;
pub mod syllable;
pub mod t9;
pub mod zhuyin;

pub use fuzzy::FuzzyFlags;
pub use graph::{
    build_qwerty_graph, build_qwerty_graph_with_alts, build_shuangpin_graph, build_t9_graph,
    build_t9_graph_with_alts, KeyAlts, SegEdge, SegEdgeKind, SegmentGraph, SyllableLock,
};
pub use shuangpin::ShuangpinScheme;
pub use syllable::{Final, Initial, Syllable, SyllableId, VALID_SYLLABLES};
pub use t9::{letter_to_t9_digit, pinyin_to_t9_digits, t9_exact_syllables, t9_prefix_syllables};
pub use zhuyin::{encode_zhuyin_sequence, zhuyin_to_syllable};
