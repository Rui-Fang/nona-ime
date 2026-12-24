//! Core incremental prefix-Arena Lattice decoder and unified IME session state machine
//! supporting T9 9-key, 26-key Full Pinyin, 6 Shuangpin schemes, `u`-mode Chaizi,
//! English 26-key completion, OpenCC multi-stage S2T/T2S, stroke filtering, and user learning.

pub mod arena;
pub mod session;
pub mod snapshot;

pub use arena::{DecodeConfig, DecodedPath, IncrementalDecoder};
pub use session::{
    CandidateItem, CandidateSource, EngineConfig, EngineResources, InputMode, NonaSession,
    PreeditSpan, RescoreJob, T9SideOption,
};
pub use snapshot::{encode_snapshot_to_buf, SNAPSHOT_MAGIC};
