//! Zero-copy mmap `.ndict` dictionary format and multi-format compiler
//! (libime text/binary `.dict`, Rime `.dict.yaml`, Sogou `.scel`, TSV).

pub mod compiler;
pub mod format;
pub mod importers;
pub mod reader;

pub use compiler::{
    compile_entries_to_bytes, compile_entries_to_bytes_with_lm, compile_entries_to_file,
    compile_entries_to_file_ranked, compile_entries_to_file_with_lm, DictEntryInput,
};
pub use format::{FLAG_HAS_LM_IDS, FLAG_LM_PRESORTED, NDICT_MAGIC, NDICT_MAGIC_V2};
pub use importers::{
    load_chewing_csv_raw, load_libime_binary_dict, load_libime_text_dict, load_rime_yaml_dict,
    load_rime_yaml_single_raw, load_scel_dict,
};
pub use reader::{DictEntryRef, NdictView};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum DictError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid .ndict header or magic")]
    InvalidHeader,
    #[error("corrupted .ndict file: {0}")]
    Corrupted(&'static str),
    #[error("import parse error: {0}")]
    Parse(String),
}
