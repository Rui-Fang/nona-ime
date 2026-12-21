//! OpenCC-compatible multi-stage Max-Forward-Match converter backed by zero-copy mmap.

use std::cmp::Ordering;
use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::path::Path;
use memmap2::Mmap;
use rustc_hash::FxHashMap;
use crate::TextError;

const MAGIC: [u8; 8] = *b"NOCC0001";
const STAGE_COUNT: usize = 6;
const HEADER_SIZE: usize = 16 + STAGE_COUNT * 16; // magic(8) + str_off(4) + pad(4) + 6*(off,len,max_chars,pad)

const STAGE_S2T: usize = 0;
const STAGE_TW_VAR: usize = 1;
const STAGE_TW_PHRASE: usize = 2;
const STAGE_HK_VAR: usize = 3;
const STAGE_T2S: usize = 4;
const STAGE_TW_REV: usize = 5;

#[derive(Copy, Clone, Eq, PartialEq, Hash, Debug, Default)]
#[repr(u8)]
pub enum OpenCcMode {
    #[default]
    Off = 0,
    /// Standard Simplified -> OpenCC Traditional (`STPhrases` + `STCharacters`).
    S2T = 1,
    /// Simplified -> Taiwan Traditional with variant characters (no regional phrase rewriting).
    S2TW = 2,
    /// Simplified -> Taiwan Traditional with variant characters AND regional vocabulary (`TWPhrases`).
    S2TWP = 3,
    /// Simplified -> Hong Kong Traditional with HK variant characters.
    S2HK = 4,
    /// Traditional -> Simplified.
    T2S = 5,
}

impl OpenCcMode {
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::S2T,
            2 => Self::S2TW,
            3 => Self::S2TWP,
            4 => Self::S2HK,
            5 => Self::T2S,
            _ => Self::Off,
        }
    }
}

#[derive(Copy, Clone, Debug, Default)]
struct StageDesc {
    off: u32,
    count: u32,
    max_chars: u32,
}

enum Backing {
    Mmap(Mmap),
    Owned(Vec<u8>),
}

impl Backing {
    fn as_bytes(&self) -> &[u8] {
        match self {
            Backing::Mmap(m) => m,
            Backing::Owned(v) => v,
        }
    }
}

pub struct OpenCcTable {
    backing: Backing,
    strings_off: usize,
    stages: [StageDesc; STAGE_COUNT],
}

impl OpenCcTable {
    pub fn from_file(path: impl AsRef<Path>) -> Result<Self, TextError> {
        let f = File::open(path)?;
        // SAFETY: immutable compiled OpenCC table.
        let mmap = unsafe { Mmap::map(&f)? };
        Self::from_backing(Backing::Mmap(mmap))
    }

    /// # Safety
    /// Underlying file region must remain immutable.
    pub unsafe fn from_file_slice(file: &File, offset: u64, len: usize) -> Result<Self, TextError> {
        let file_len = file.metadata()?.len();
        let end = offset.checked_add(len as u64).ok_or(TextError::InvalidHeader)?;
        if len == 0 || end > file_len {
            return Err(TextError::Corrupted("file slice out of bounds"));
        }
        let mmap = memmap2::MmapOptions::new().offset(offset).len(len).map(file)?;
        Self::from_backing(Backing::Mmap(mmap))
    }

    pub fn from_bytes(bytes: Vec<u8>) -> Result<Self, TextError> {
        Self::from_backing(Backing::Owned(bytes))
    }

    fn from_backing(backing: Backing) -> Result<Self, TextError> {
        let r = backing.as_bytes();
        if r.len() < HEADER_SIZE || r[0..8] != MAGIC {
            return Err(TextError::InvalidHeader);
        }
        let rd = |o: usize| u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]);
        let strings_off = rd(8) as usize;
        if strings_off > r.len() {
            return Err(TextError::Corrupted("strings_off out of bounds"));
        }
        let mut stages = [StageDesc::default(); STAGE_COUNT];
        for (i, st) in stages.iter_mut().enumerate() {
            let base = 16 + i * 16;
            st.off = rd(base);
            st.count = rd(base + 4);
            st.max_chars = rd(base + 8);
            let end = (st.off as usize) + (st.count as usize) * 12;
            if end > r.len() {
                return Err(TextError::Corrupted("stage out of bounds"));
            }
        }
        Ok(Self {
            backing,
            strings_off,
            stages,
        })
    }

    pub fn convert(&self, input: &str, mode: OpenCcMode) -> String {
        if mode == OpenCcMode::Off || input.is_empty() {
            return input.to_string();
        }
        match mode {
            OpenCcMode::Off => input.to_string(),
            OpenCcMode::S2T => self.apply_stage(input, STAGE_S2T),
            OpenCcMode::S2TW => {
                let s1 = self.apply_stage(input, STAGE_S2T);
                self.apply_stage(&s1, STAGE_TW_VAR)
            }
            OpenCcMode::S2TWP => {
                let s1 = self.apply_stage(input, STAGE_S2T);
                let s2 = self.apply_stage(&s1, STAGE_TW_PHRASE);
                self.apply_stage(&s2, STAGE_TW_VAR)
            }
            OpenCcMode::S2HK => {
                let s1 = self.apply_stage(input, STAGE_S2T);
                self.apply_stage(&s1, STAGE_HK_VAR)
            }
            OpenCcMode::T2S => {
                let s1 = self.apply_stage(input, STAGE_TW_REV);
                self.apply_stage(&s1, STAGE_T2S)
            }
        }
    }

    fn lookup_stage(&self, stage_idx: usize, key: &[u8]) -> Option<&str> {
        let st = self.stages[stage_idx];
        if st.count == 0 {
            return None;
        }
        let r = self.backing.as_bytes();
        let base = st.off as usize;
        let str_base = self.strings_off;
        let mut lo = 0usize;
        let mut hi = st.count as usize;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let o = base + mid * 12;
            let k_off = u32::from_le_bytes([r[o], r[o + 1], r[o + 2], r[o + 3]]) as usize;
            let k_len = u16::from_le_bytes([r[o + 4], r[o + 5]]) as usize;
            let Some(cand) = r.get(str_base + k_off..str_base + k_off + k_len) else {
                return None;
            };
            match cand.cmp(key) {
                Ordering::Equal => {
                    let v_off = u32::from_le_bytes([r[o + 6], r[o + 7], r[o + 8], r[o + 9]]) as usize;
                    let v_len = u16::from_le_bytes([r[o + 10], r[o + 11]]) as usize;
                    return r.get(str_base + v_off..str_base + v_off + v_len)
                        .and_then(|s| std::str::from_utf8(s).ok());
                }
                Ordering::Less => lo = mid + 1,
                Ordering::Greater => hi = mid,
            }
        }
        None
    }

    /// Exact OpenCC Max-Forward-Match segmentation for one conversion stage.
    fn apply_stage(&self, input: &str, stage_idx: usize) -> String {
        let max_chars = self.stages[stage_idx].max_chars as usize;
        if max_chars == 0 {
            return input.to_string();
        }
        // Precompute char byte boundaries
        let mut boundaries: Vec<usize> = input.char_indices().map(|(i, _)| i).collect();
        boundaries.push(input.len());
        let char_len = boundaries.len() - 1;

        let mut out = String::with_capacity(input.len());
        let mut ci = 0usize;
        while ci < char_len {
            let max_span = max_chars.min(char_len - ci);
            let mut matched = false;
            for span in (1..=max_span).rev() {
                let slice = &input[boundaries[ci]..boundaries[ci + span]];
                if let Some(val) = self.lookup_stage(stage_idx, slice.as_bytes()) {
                    out.push_str(val);
                    ci += span;
                    matched = true;
                    break;
                }
            }
            if !matched {
                out.push_str(&input[boundaries[ci]..boundaries[ci + 1]]);
                ci += 1;
            }
        }
        out
    }

    /// Compile from OpenCC official `data/dictionary/` directory into `opencc.ntab`.
    pub fn compile_from_opencc_dir(
        dict_dir: impl AsRef<Path>,
        out_path: impl AsRef<Path>,
    ) -> Result<usize, TextError> {
        let d = dict_dir.as_ref();
        let read_stage = |files: &[&str]| -> Result<Vec<(String, String)>, TextError> {
            let mut map: FxHashMap<String, String> = FxHashMap::default();
            for &name in files {
                let p = d.join(name);
                if !p.is_file() {
                    continue;
                }
                let f = File::open(p)?;
                for line in BufReader::new(f).lines() {
                    let line = line?;
                    let t = line.trim();
                    if t.is_empty() || t.starts_with('#') {
                        continue;
                    }
                    let mut parts = t.split('\t');
                    let (Some(k), Some(vals)) = (parts.next(), parts.next()) else { continue };
                    // OpenCC picks the first candidate when multiple space-separated variants exist.
                    let first_val = vals.split(' ').next().unwrap_or("").trim();
                    if !k.is_empty() && !first_val.is_empty() {
                        // Earlier files in slice take precedence if duplicate key appears.
                        map.entry(k.to_string()).or_insert_with(|| first_val.to_string());
                    }
                }
            }
            let mut vec: Vec<(String, String)> = map.into_iter().collect();
            vec.sort_unstable_by(|a, b| a.0.as_bytes().cmp(b.0.as_bytes()));
            Ok(vec)
        };

        let stages_data = [
            read_stage(&["STPhrases.txt", "STCharacters.txt"])?,
            read_stage(&["TWVariantsPhrases.txt", "TWVariants.txt"])?,
            read_stage(&["TWPhrases.txt", "TWPhrasesIT.txt", "TWPhrasesName.txt", "TWPhrasesOther.txt"])?,
            read_stage(&["HKVariantsPhrases.txt", "HKVariants.txt"])?,
            read_stage(&["TSPhrases.txt", "TSCharacters.txt"])?,
            read_stage(&["TWVariantsRevPhrases.txt", "TWVariantsRev.txt"])?,
        ];

        let bytes = Self::serialize_stages(&stages_data);
        let tmp = out_path.as_ref().with_extension("ntab.tmp");
        {
            let mut f = File::create(&tmp)?;
            f.write_all(&bytes)?;
            f.sync_all()?;
        }
        std::fs::rename(&tmp, out_path)?;
        Ok(bytes.len())
    }

    pub fn serialize_stages(stages_data: &[Vec<(String, String)>; STAGE_COUNT]) -> Vec<u8> {
        let mut strings: Vec<u8> = Vec::new();
        let mut str_map: FxHashMap<String, (u32, u16)> = FxHashMap::default();
        let mut intern = |s: &str| -> (u32, u16) {
            if let Some(&loc) = str_map.get(s) {
                return loc;
            }
            let off = strings.len() as u32;
            let len = s.len() as u16;
            strings.extend_from_slice(s.as_bytes());
            str_map.insert(s.to_string(), (off, len));
            (off, len)
        };

        let mut out = vec![0u8; HEADER_SIZE];
        let mut descs = [StageDesc::default(); STAGE_COUNT];
        for (i, entries) in stages_data.iter().enumerate() {
            let off = out.len() as u32;
            let mut max_chars = 0u32;
            for (k, v) in entries {
                max_chars = max_chars.max(k.chars().count() as u32);
                let (ko, kl) = intern(k);
                let (vo, vl) = intern(v);
                out.extend_from_slice(&ko.to_le_bytes());
                out.extend_from_slice(&kl.to_le_bytes());
                out.extend_from_slice(&vo.to_le_bytes());
                out.extend_from_slice(&vl.to_le_bytes());
            }
            descs[i] = StageDesc {
                off,
                count: entries.len() as u32,
                max_chars,
            };
        }
        let strings_off = out.len() as u32;
        out.extend_from_slice(&strings);

        out[0..8].copy_from_slice(&MAGIC);
        out[8..12].copy_from_slice(&strings_off.to_le_bytes());
        for (i, d) in descs.iter().enumerate() {
            let base = 16 + i * 16;
            out[base..base + 4].copy_from_slice(&d.off.to_le_bytes());
            out[base + 4..base + 8].copy_from_slice(&d.count.to_le_bytes());
            out[base + 8..base + 12].copy_from_slice(&d.max_chars.to_le_bytes());
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_opencc_phrase_disambiguation_and_tw_variants() {
        let mut stages: [Vec<(String, String)>; STAGE_COUNT] = Default::default();
        stages[STAGE_S2T] = vec![
            ("发".into(), "發".into()),
            ("头发".into(), "頭髮".into()),
            ("现".into(), "現".into()),
            ("后".into(), "後".into()),
            ("皇后".into(), "皇后".into()),
            ("里".into(), "裏".into()),
        ];
        stages[STAGE_S2T].sort_unstable_by(|a, b| a.0.as_bytes().cmp(b.0.as_bytes()));
        stages[STAGE_TW_VAR] = vec![("裏".into(), "裡".into())];
        let bytes = OpenCcTable::serialize_stages(&stages);
        let tbl = OpenCcTable::from_bytes(bytes).unwrap();

        assert_eq!(tbl.convert("头发发现", OpenCcMode::S2T), "頭髮發現");
        assert_eq!(tbl.convert("皇后后面", OpenCcMode::S2T), "皇后後面");
        assert_eq!(tbl.convert("这里", OpenCcMode::S2T), "這裏".replace("這", "这"));
        assert_eq!(tbl.convert("里", OpenCcMode::S2TW), "裡");
    }
}
