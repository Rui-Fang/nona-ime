//! Pure-Rust zero-copy mmap quantized 3-gram Kneser-Ney language model (`.nlm`)
//! with ARPA compiler and built-in Top-K next-word prediction.

pub mod compiler;
pub mod format;
pub mod reader;

pub use compiler::{
    compile_arpa_to_bytes, compile_arpa_to_bytes_calibrated, compile_arpa_to_file,
    compile_arpa_to_file_calibrated, ArpaCompileOptions,
};
pub use format::NLM_MAGIC;
pub use reader::{LmState, NlmView, PreparedLmState};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum LmError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid .nlm header or magic")]
    InvalidHeader,
    #[error("corrupted .nlm file: {0}")]
    Corrupted(&'static str),
    #[error("ARPA parse error: {0}")]
    Parse(String),
}
