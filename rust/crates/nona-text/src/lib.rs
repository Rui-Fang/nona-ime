//! Zero-copy mmap text & auxiliary lookup tables:
//! - OpenCC multi-stage Simplified/Traditional converter (`opencc.ntab`)
//! - Radical decomposition lookup (`chaizi.ntab`, `u`-mode)
//! - Stroke filter lookup (`stroke.ntab`)
//! - English 26-key completion & T9 mixed-English lookup (`en_words.ntab`)

pub mod chaizi;
pub mod english;
pub mod opencc;
pub mod stroke;

pub use chaizi::ChaiziTable;
pub use english::EnglishTable;
pub use opencc::{OpenCcMode, OpenCcTable};
pub use stroke::StrokeTable;

use thiserror::Error;

#[derive(Debug, Error)]
pub enum TextError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid table header or magic")]
    InvalidHeader,
    #[error("corrupted table data: {0}")]
    Corrupted(&'static str),
}
