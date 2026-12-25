//! Importers for upstream libime text/binary `.dict`, Rime `.dict.yaml`, Sogou `.scel`, and TSV.

use std::collections::HashSet;
use std::fs::File;
use std::io::{BufRead, BufReader, Read};
use std::path::{Path, PathBuf};
use nona_pinyin::syllable::encode_pinyin_sequence;
use nona_pinyin::zhuyin::encode_zhuyin_sequence;
use nona_pinyin::SyllableId;
use crate::compiler::DictEntryInput;
use crate::DictError;

/// Parse libime plain-text dictionary (`word\tpinyin\tlog10_prob`, e.g. `dict_sc.txt` / `dict_extb.txt`).
pub fn load_libime_text_dict(path: impl AsRef<Path>) -> Result<Vec<DictEntryInput>, DictError> {
    let f = File::open(path)?;
    let reader = BufReader::new(f);
    let mut entries = Vec::new();
    for line in reader.lines() {
        let line = line?;
        let trimmed = line.trim_start_matches('\u{FEFF}').trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let mut parts = trimmed.split('\t');
        let Some(word) = parts.next() else { continue };
        let Some(pinyin) = parts.next() else { continue };
        let prob = parts
            .next()
            .and_then(|s| s.parse::<f32>().ok())
            .unwrap_or(-2.0)
            .min(0.0);
        if let Some(syllables) = encode_pinyin_sequence(pinyin) {
            entries.push(DictEntryInput {
                word: word.to_string(),
                syllables,
                log10_prob: prob,
            });
        }
    }
    Ok(entries)
}

/// Parse Rime `.dict.yaml` (recursively resolving `import_tables:` siblings, with weight -> log10 calibration).
pub fn load_rime_yaml_dict(path: impl AsRef<Path>) -> Result<Vec<DictEntryInput>, DictError> {
    let mut visited = HashSet::new();
    let mut raw: Vec<(String, Vec<SyllableId>, f64)> = Vec::new();
    load_rime_yaml_recursive(path.as_ref(), &mut visited, &mut raw)?;

    // Calibrate positive Rime frequency weights into log10 probability range [-12.0, -0.05]
    // matching `scripts/rime_to_libime_dict.py` log-ratio calibration.
    let max_w = raw
        .iter()
        .map(|(_, _, w)| *w)
        .fold(1.0f64, f64::max)
        .max(10.0);
    let log_max = max_w.ln();

    let mut out = Vec::with_capacity(raw.len());
    for (word, syllables, w) in raw {
        let log10_prob = if w <= 0.0 {
            -4.5f32
        } else {
            let norm = (w.max(1.0).ln() / log_max).clamp(0.0, 1.0);
            (-6.0 + 5.95 * norm) as f32
        };
        out.push(DictEntryInput {
            word,
            syllables,
            log10_prob,
        });
    }
    Ok(out)
}

fn load_rime_yaml_recursive(
    path: &Path,
    visited: &mut HashSet<PathBuf>,
    out: &mut Vec<(String, Vec<SyllableId>, f64)>,
) -> Result<(), DictError> {
    let canon = path.canonicalize().unwrap_or_else(|_| path.to_path_buf());
    if !visited.insert(canon) {
        return Ok(());
    }
    let f = File::open(path)?;
    let reader = BufReader::new(f);
    let mut in_header = true;
    let mut in_imports = false;
    let mut imports: Vec<String> = Vec::new();
    let mut col_text = 0usize;
    let mut col_code = 1usize;
    let mut col_weight = 2usize;
    let mut in_columns = false;
    let mut col_idx = 0usize;

    for line in reader.lines() {
        let line = line?;
        let trimmed = line.trim_start_matches('\u{FEFF}').trim();
        if in_header {
            if trimmed == "..." {
                in_header = false;
                continue;
            }
            if trimmed.starts_with('#') || trimmed.is_empty() {
                continue;
            }
            if trimmed.starts_with("import_tables:") {
                in_imports = true;
                in_columns = false;
                continue;
            }
            if trimmed.starts_with("columns:") {
                in_imports = false;
                col_idx = 0;
                let rest = trimmed["columns:".len()..].trim();
                if let (Some(l), Some(r)) = (rest.find('['), rest.rfind(']')) {
                    if l < r {
                        for item in rest[l + 1..r].split(',') {
                            let val = item.trim().trim_matches('"').trim_matches('\'');
                            match val {
                                "text" => col_text = col_idx,
                                "code" => col_code = col_idx,
                                "weight" => col_weight = col_idx,
                                _ => {}
                            }
                            col_idx += 1;
                        }
                        in_columns = false;
                        continue;
                    }
                }
                in_columns = true;
                continue;
            }
            if trimmed.starts_with("- ") {
                let raw_val = trimmed.trim_start_matches("- ");
                let no_comment = raw_val.split('#').next().unwrap_or(raw_val);
                let val = no_comment.trim().trim_matches('"').trim_matches('\'');
                if in_imports && !val.is_empty() {
                    imports.push(val.to_string());
                } else if in_columns {
                    match val {
                        "text" => col_text = col_idx,
                        "code" => col_code = col_idx,
                        "weight" => col_weight = col_idx,
                        _ => {}
                    }
                    col_idx += 1;
                }
            } else if trimmed.contains(':') {
                in_imports = false;
                in_columns = false;
            }
            continue;
        }

        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let line_clean = line.trim_start_matches('\u{FEFF}');
        let cols: Vec<&str> = line_clean.split('\t').collect();
        if cols.len() <= col_text.max(col_code) {
            continue;
        }
        let word = cols[col_text].trim();
        let code = cols[col_code].trim();
        if word.is_empty() || code.is_empty() {
            continue;
        }
        let weight = cols
            .get(col_weight)
            .and_then(|s| s.trim().trim_end_matches('%').parse::<f64>().ok())
            .unwrap_or(100.0);
        if let Some(syllables) = encode_pinyin_sequence(code) {
            out.push((word.to_string(), syllables, weight));
        }
    }

    if let Some(dir) = path.parent() {
        let canonical_dir = std::fs::canonicalize(dir).unwrap_or_else(|_| dir.to_path_buf());
        for imp in imports {
            // Reject absolute paths, parent traversal (`..`), and drive prefixes in `import_tables:`
            let imp_path = Path::new(&imp);
            if imp_path.is_absolute()
                || imp_path
                    .components()
                    .any(|c| matches!(c, std::path::Component::ParentDir | std::path::Component::RootDir | std::path::Component::Prefix(_)))
            {
                continue;
            }
            let candidates = [
                dir.join(format!("{imp}.dict.yaml")),
                dir.join("cn_dicts").join(format!("{imp}.dict.yaml")),
                dir.join("en_dicts").join(format!("{imp}.dict.yaml")),
            ];
            for cand in candidates {
                if cand.is_file() {
                    if let Ok(canon_cand) = std::fs::canonicalize(&cand) {
                        if canon_cand.starts_with(&canonical_dir) {
                            load_rime_yaml_recursive(&canon_cand, visited, out)?;
                            break;
                        }
                    }
                }
            }
        }
    }
    Ok(())
}

/// Parse a single Rime `.dict.yaml` file (without following `import_tables:`), returning raw
/// `(word, syllables, optional_weight)` tuples so asset builders can apply corpus-specific calibration.
pub fn load_rime_yaml_single_raw(
    path: impl AsRef<Path>,
) -> Result<Vec<(String, Vec<SyllableId>, Option<f64>)>, DictError> {
    let f = File::open(path)?;
    let reader = BufReader::with_capacity(1 << 20, f);
    let mut in_header = true;
    let mut col_text = 0usize;
    let mut col_code = 1usize;
    let mut col_weight = 2usize;
    let mut in_columns = false;
    let mut col_idx = 0usize;
    let mut out = Vec::new();

    for line in reader.lines() {
        let line = line?;
        let trimmed = line.trim_start_matches('\u{FEFF}').trim();
        if in_header {
            if trimmed == "..." {
                in_header = false;
                continue;
            }
            if trimmed.starts_with('#') || trimmed.is_empty() {
                continue;
            }
            if trimmed.starts_with("columns:") {
                col_idx = 0;
                let rest = trimmed["columns:".len()..].trim();
                if let (Some(l), Some(r)) = (rest.find('['), rest.rfind(']')) {
                    if l < r {
                        for item in rest[l + 1..r].split(',') {
                            let val = item.trim().trim_matches('"').trim_matches('\'');
                            match val {
                                "text" => col_text = col_idx,
                                "code" => col_code = col_idx,
                                "weight" => col_weight = col_idx,
                                _ => {}
                            }
                            col_idx += 1;
                        }
                        in_columns = false;
                        continue;
                    }
                }
                in_columns = true;
                continue;
            }
            if trimmed.starts_with("- ") && in_columns {
                let raw_val = trimmed.trim_start_matches("- ");
                let no_comment = raw_val.split('#').next().unwrap_or(raw_val);
                let val = no_comment.trim().trim_matches('"').trim_matches('\'');
                match val {
                    "text" => col_text = col_idx,
                    "code" => col_code = col_idx,
                    "weight" => col_weight = col_idx,
                    _ => {}
                }
                col_idx += 1;
            } else if trimmed.contains(':') {
                in_columns = false;
            }
            continue;
        }
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let line_clean = line.trim_start_matches('\u{FEFF}');
        let cols: Vec<&str> = line_clean.split('\t').collect();
        if cols.len() <= col_text.max(col_code) {
            continue;
        }
        let word = cols[col_text].trim();
        let code = cols[col_code].trim();
        if word.is_empty() || code.is_empty() {
            continue;
        }
        let weight = cols
            .get(col_weight)
            .and_then(|s| s.trim().trim_end_matches('%').parse::<f64>().ok());
        if let Some(syllables) = encode_pinyin_sequence(code) {
            out.push((word.to_string(), syllables, weight));
        }
    }
    Ok(out)
}

/// Parse `libchewing-data/dict/chewing/tsi.csv` (`phrase,freq,zhuyin_seq`) into `(phrase, syllables, freq)`.
pub fn load_chewing_csv_raw(
    path: impl AsRef<Path>,
) -> Result<Vec<(String, Vec<SyllableId>, u64)>, DictError> {
    let f = File::open(path)?;
    let reader = BufReader::with_capacity(1 << 20, f);
    let mut out = Vec::new();
    for line in reader.lines() {
        let line = line?;
        let trimmed = line.trim_start_matches('\u{FEFF}').trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let mut parts = trimmed.splitn(3, ',');
        let Some(word) = parts.next() else { continue };
        let Some(freq_s) = parts.next() else { continue };
        let Some(zhuyin_s) = parts.next() else { continue };
        let word = word.trim();
        if word.is_empty() {
            continue;
        }
        let freq = freq_s.trim().parse::<u64>().unwrap_or(0);
        if let Some(syllables) = encode_zhuyin_sequence(zhuyin_s) {
            out.push((word.to_string(), syllables, freq));
        }
    }
    Ok(out)
}

/// Parse Sogou `.scel` cell dictionary binary format directly in pure Rust.
pub fn load_scel_dict(path: impl AsRef<Path>) -> Result<Vec<DictEntryInput>, DictError> {
    let mut data = Vec::new();
    File::open(path)?.read_to_end(&mut data)?;
    if data.len() < 0x2628 || &data[0..4] != b"\x40\x15\x00\x00" {
        return Err(DictError::Parse("invalid .scel magic header".into()));
    }

    let read_u16 = |off: usize| -> u16 { u16::from_le_bytes([data[off], data[off + 1]]) };
    let read_utf16le = |off: usize, byte_len: usize| -> String {
        let mut u16s = Vec::with_capacity(byte_len / 2);
        let mut p = off;
        while p + 1 < off + byte_len && p + 1 < data.len() {
            let v = read_u16(p);
            if v == 0 {
                break;
            }
            u16s.push(v);
            p += 2;
        }
        String::from_utf16_lossy(&u16s)
    };

    // Pinyin table starts at 0x1540 (magic 0x9D 0x01 0x00 0x00)
    let mut py_table: Vec<Option<SyllableId>> = Vec::new();
    let mut pos = 0x1544usize;
    while pos + 4 <= 0x2628 && pos + 4 <= data.len() {
        let idx = read_u16(pos) as usize;
        let len = read_u16(pos + 2) as usize;
        pos += 4;
        if pos + len > data.len() {
            break;
        }
        let s_raw = read_utf16le(pos, len).to_lowercase();
        let s = s_raw.trim().trim_end_matches(|c: char| matches!(c, '1'..='5'));
        pos += len;
        if idx >= py_table.len() {
            py_table.resize(idx + 1, None);
        }
        py_table[idx] = SyllableId::parse(s);
    }

    // Word entries start at 0x2628
    let mut entries = Vec::new();
    let mut cur = 0x2628usize;
    while cur + 4 <= data.len() {
        let same_count = read_u16(cur) as usize;
        let py_byte_len = read_u16(cur + 2) as usize;
        cur += 4;
        if py_byte_len % 2 != 0 || cur + py_byte_len > data.len() {
            break;
        }
        let mut syls = Vec::with_capacity(py_byte_len / 2);
        let mut valid_py = true;
        for i in (0..py_byte_len).step_by(2) {
            let py_idx = read_u16(cur + i) as usize;
            if let Some(Some(s)) = py_table.get(py_idx) {
                syls.push(*s);
            } else {
                valid_py = false;
                break;
            }
        }
        cur += py_byte_len;
        for _ in 0..same_count {
            if cur + 2 > data.len() {
                break;
            }
            let word_len = read_u16(cur) as usize;
            cur += 2;
            if cur + word_len + 2 > data.len() {
                break;
            }
            let word = read_utf16le(cur, word_len);
            cur += word_len;
            let ext_len = read_u16(cur) as usize;
            cur += 2;
            let freq = if ext_len >= 2 && cur + 2 <= data.len() {
                read_u16(cur) as f32
            } else {
                100.0
            };
            cur = cur.saturating_add(ext_len);
            if valid_py && !word.is_empty() && !syls.is_empty() {
                let prob = (-5.0 + (freq.max(1.0).ln() / 12.0) * 4.5).clamp(-6.0, -0.2);
                entries.push(DictEntryInput {
                    word,
                    syllables: syls.clone(),
                    log10_prob: prob,
                });
            }
        }
    }
    Ok(entries)
}

/// Compatibility reader for legacy `libime` binary `.dict` (magic `0x000fc613`, version 1/2, zstd-compressed Cedar DATrie).
pub fn load_libime_binary_dict(path: impl AsRef<Path>) -> Result<Vec<DictEntryInput>, DictError> {
    let mut f = File::open(path)?;
    let mut hdr = [0u8; 8];
    f.read_exact(&mut hdr)?;
    let magic = u32::from_le_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
    let version = u32::from_le_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);
    if magic != 0x000fc613 || (version != 1 && version != 2) {
        return Err(DictError::Parse(format!(
            "unsupported libime .dict magic={magic:#x} version={version}"
        )));
    }
    const MAX_LIBIME_PAYLOAD_BYTES: u64 = 128 * 1024 * 1024;
    let mut payload = Vec::new();
    if version == 2 {
        let decoder = zstd::stream::Decoder::new(f)
            .map_err(|e| DictError::Parse(format!("zstd decode init: {e}")))?;
        decoder.take(MAX_LIBIME_PAYLOAD_BYTES + 1).read_to_end(&mut payload)?;
    } else {
        f.take(MAX_LIBIME_PAYLOAD_BYTES + 1).read_to_end(&mut payload)?;
    }
    if payload.len() as u64 > MAX_LIBIME_PAYLOAD_BYTES {
        return Err(DictError::Parse("libime .dict exceeds 128MB safety limit".into()));
    }
    // Parse libime Cedar DATrie serialized stream:
    // `[u32 size][u32 capacity][u32 ordered_flag?]` -> actual libime DATrie::load format:
    // Let's parse exact libime `DATriePrivate::load` layout:
    //   `uint32_t size` (number of nodes in `m_array`: each node is 8 bytes `{int32_t value; int32_t check}`)
    //   followed by `size` nodes of 8 bytes (if `size > 0`), plus `m_ninfo`, `m_block`, etc.
    if payload.len() < 4 {
        return Err(DictError::Parse("truncated libime DATrie".into()));
    }
    let array_size = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]) as usize;
    let array_bytes_end = 4usize
        .checked_add(array_size.checked_mul(8).ok_or_else(|| DictError::Parse("overflow".into()))?)
        .ok_or_else(|| DictError::Parse("overflow".into()))?;
    if array_bytes_end > payload.len() {
        return Err(DictError::Parse("truncated DATrie node array".into()));
    }
    let mut base = vec![0i32; array_size];
    let mut check = vec![0i32; array_size];
    for i in 0..array_size {
        let o = 4 + i * 8;
        base[i] = i32::from_le_bytes([payload[o], payload[o + 1], payload[o + 2], payload[o + 3]]);
        check[i] = i32::from_le_bytes([payload[o + 4], payload[o + 5], payload[o + 6], payload[o + 7]]);
    }

    // Walk Cedar double-array trie from root=0 to extract `encoded_pinyin + '!' + hanzi -> float`
    // Guard against cyclic/malformed tables with a visited bitvec and max key depth.
    let mut entries = Vec::new();
    if array_size == 0 {
        return Ok(entries);
    }
    let mut visited = vec![false; array_size];
    visited[0] = true;
    let mut stack: Vec<(usize, Vec<u8>)> = vec![(0, Vec::new())];
    while let Some((node, key)) = stack.pop() {
        if key.len() >= 256 {
            continue;
        }
        let b = base[node];
        if b < 0 {
            continue;
        }
        let base_u = b as usize;
        // Check terminal transition (label 0)
        if base_u < array_size && check[base_u] == node as i32 {
            let raw_val = base[base_u] as u32;
            let cost = f32::from_bits(raw_val);
            if cost.is_finite() {
                if let Some(sep) = key.iter().position(|&ch| ch == b'!') {
                    let py_bytes = &key[..sep];
                    let word_bytes = &key[sep + 1..];
                    if py_bytes.len() % 2 == 0 {
                        if let Ok(word) = std::str::from_utf8(word_bytes) {
                            let mut syls = Vec::with_capacity(py_bytes.len() / 2);
                            let mut ok = true;
                            for pair in py_bytes.chunks_exact(2) {
                                // libime encodes Initial as 'A'..='X' (1..=24) and Final as 'A'..='...' (1..=36)
                                let ini = pair[0].saturating_sub(b'A').saturating_add(1);
                                let fin = pair[1].saturating_sub(b'A').saturating_add(1);
                                let id = SyllableId(((ini as u16) << 8) | (fin as u16));
                                if !id.is_valid() {
                                    ok = false;
                                    break;
                                }
                                syls.push(id);
                            }
                            if ok && !syls.is_empty() && !word.is_empty() {
                                entries.push(DictEntryInput {
                                    word: word.to_string(),
                                    syllables: syls,
                                    log10_prob: cost.min(0.0),
                                });
                            }
                        }
                    }
                }
            }
        }
        for label in 1u8..=255u8 {
            let next = base_u ^ (label as usize);
            if next < array_size && next != node && check[next] == node as i32 && !visited[next] {
                visited[next] = true;
                let mut next_key = key.clone();
                next_key.push(label);
                stack.push((next, next_key));
            }
        }
    }
    Ok(entries)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::compiler::compile_entries_to_bytes;
    use crate::reader::NdictView;

    #[test]
    fn test_compile_and_lookup_roundtrip() {
        let entries = vec![
            DictEntryInput {
                word: "你好".into(),
                syllables: encode_pinyin_sequence("ni'hao").unwrap(),
                log10_prob: -0.5,
            },
            DictEntryInput {
                word: "拟好".into(),
                syllables: encode_pinyin_sequence("ni'hao").unwrap(),
                log10_prob: -3.2,
            },
            DictEntryInput {
                word: "西安".into(),
                syllables: encode_pinyin_sequence("xi'an").unwrap(),
                log10_prob: -0.8,
            },
            DictEntryInput {
                word: "先".into(),
                syllables: encode_pinyin_sequence("xian").unwrap(),
                log10_prob: -0.4,
            },
        ];
        let bytes = compile_entries_to_bytes(&entries).unwrap();
        let view = NdictView::from_bytes(bytes).unwrap();
        assert_eq!(view.entry_count(), 4);

        let mut hits = Vec::new();
        view.lookup_t9_exact("64426", |e| {
            hits.push((e.word.to_string(), e.cost_q1000));
            true
        });
        assert_eq!(hits.len(), 2);
        assert_eq!(hits[0].0, "你好");
        assert_eq!(hits[1].0, "拟好");

        // Verify exact syllable separation on 9426 (`xi'an` vs `xian`)
        let mut xian_words = Vec::new();
        view.lookup_syllables(&encode_pinyin_sequence("xi'an").unwrap(), |e| {
            xian_words.push(e.word.to_string());
            true
        });
        assert_eq!(xian_words, vec!["西安"]);
    }

    #[test]
    fn test_rime_yaml_bom_flow_columns_and_malformed_scel() {
        let dir = std::env::temp_dir().join("nona_dict_importer_reg_test");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        // UTF-8 BOM + single-line flow columns + Unicode ü + tone digits
        let yaml = dir.join("flow.dict.yaml");
        std::fs::write(
            &yaml,
            "\u{feff}---\nname: test\ncolumns: [text, weight, code]\n...\n旅行\t500\tlü3 xing2\n女人\t300\tnü3 ren2\n",
        )
        .unwrap();
        let entries = load_rime_yaml_dict(&yaml).unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].word, "旅行");
        assert_eq!(entries[1].word, "女人");

        // Malformed .scel with odd py_byte_len must NOT panic
        let scel = dir.join("odd.scel");
        let mut bytes = vec![0u8; 0x2628 + 16];
        bytes[0..8].copy_from_slice(&[0x40, 0x15, 0x00, 0x00, 0x44, 0x43, 0x53, 0x01]);
        // At 0x2628: same=1, py_byte_len=3 (odd!)
        bytes[0x2628..0x262a].copy_from_slice(&1u16.to_le_bytes());
        bytes[0x262a..0x262c].copy_from_slice(&3u16.to_le_bytes());
        std::fs::write(&scel, &bytes).unwrap();
        let scel_res = load_scel_dict(&scel);
        assert!(scel_res.is_ok());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_ndict_v2_lm_ids_roundtrip_and_v1_compat() {
        let entries = vec![
            DictEntryInput {
                word: "你好".into(),
                syllables: encode_pinyin_sequence("ni'hao").unwrap(),
                log10_prob: -0.5,
            },
            DictEntryInput {
                word: "西安".into(),
                syllables: encode_pinyin_sequence("xi'an").unwrap(),
                log10_prob: -0.8,
            },
            DictEntryInput {
                word: "先".into(),
                syllables: encode_pinyin_sequence("xian").unwrap(),
                log10_prob: -0.4,
            },
        ];

        // v2 with pre-resolved LM IDs
        let lm_crc = 0xDEAD_BEEFu32;
        let lm_vocab = 12_345u32;
        let map_id = |w: &str| match w {
            "你好" => 42,
            "西安" => 99,
            "先" => 7,
            _ => 0,
        };
        let rank_fn = |_w: &str, _wid: u32| 0i32;
        let v2_bytes = crate::compiler::compile_entries_to_bytes_with_lm(
            &entries,
            lm_crc,
            lm_vocab,
            &map_id,
            &rank_fn,
        )
        .unwrap();
        let v2 = NdictView::from_bytes(v2_bytes).unwrap();
        v2.validate_integrity().unwrap();
        assert!(v2.has_lm_ids());
        assert!(v2.matches_lm(lm_crc, lm_vocab));
        assert!(!v2.matches_lm(lm_crc ^ 1, lm_vocab));
        assert!(!v2.matches_lm(lm_crc, lm_vocab + 1));

        let mut t9_ids = Vec::new();
        v2.lookup_t9_exact("64426", |e| {
            t9_ids.push((e.word.to_string(), e.lm_word_id));
            true
        });
        assert_eq!(t9_ids, vec![("你好".to_string(), 42)]);

        let mut syl_ids = Vec::new();
        v2.lookup_syllables(&encode_pinyin_sequence("xi'an").unwrap(), |e| {
            syl_ids.push((e.word.to_string(), e.lm_word_id));
            true
        });
        assert_eq!(syl_ids, vec![("西安".to_string(), 99)]);

        // v1 backward compatibility (external dicts without LM IDs)
        let v1_bytes = compile_entries_to_bytes(&entries).unwrap();
        let v1 = NdictView::from_bytes(v1_bytes).unwrap();
        v1.validate_integrity().unwrap();
        assert!(!v1.has_lm_ids());
        assert!(!v1.matches_lm(lm_crc, lm_vocab));
        let mut v1_ids = Vec::new();
        v1.lookup_t9_exact("64426", |e| {
            v1_ids.push((e.word.to_string(), e.lm_word_id));
            true
        });
        assert_eq!(v1_ids, vec![("你好".to_string(), u32::MAX)]);
    }
}
