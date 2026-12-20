use std::sync::OnceLock;
use rustc_hash::FxHashMap;
use crate::syllable::{Final, Initial, SyllableId, VALID_SYLLABLES};

/// Map ASCII letter `a..=z` / `A..=Z` to T9 digit `'2'..='9'` (returns `0` for non-letters).
#[inline]
pub const fn letter_to_t9_digit(b: u8) -> u8 {
    match b.to_ascii_lowercase() {
        b'a' | b'b' | b'c' => b'2',
        b'd' | b'e' | b'f' => b'3',
        b'g' | b'h' | b'i' => b'4',
        b'j' | b'k' | b'l' => b'5',
        b'm' | b'n' | b'o' => b'6',
        b'p' | b'q' | b'r' | b's' => b'7',
        b't' | b'u' | b'v' => b'8',
        b'w' | b'x' | b'y' | b'z' => b'9',
        _ => 0,
    }
}

/// Convert a ASCII pinyin string (ignoring `'`) into its T9 digit string.
pub fn pinyin_to_t9_digits(pinyin: &str) -> String {
    let mut out = String::with_capacity(pinyin.len());
    for b in pinyin.bytes() {
        let d = letter_to_t9_digit(b);
        if d != 0 {
            out.push(d as char);
        }
    }
    out
}

/// Convert a single `SyllableId` to its T9 digit string.
pub fn syllable_to_t9_digits(id: SyllableId) -> String {
    pinyin_to_t9_digits(&id.to_pinyin_string())
}

struct T9Tables {
    /// Exact digit string (len 1..=6) -> all valid full syllables whose T9 encoding equals the digits.
    exact: FxHashMap<String, Vec<SyllableId>>,
    /// Strict prefix digit string (len 1..=5) -> all valid full syllables whose T9 encoding starts with digits.
    prefix: FxHashMap<String, Vec<SyllableId>>,
    /// 1-2 digit initial abbreviations (e.g. "2" -> b/c, "94" -> zh, "24" -> ch, "74" -> sh).
    initial_abbrev: FxHashMap<String, Vec<SyllableId>>,
}

fn tables() -> &'static T9Tables {
    static TABLES: OnceLock<T9Tables> = OnceLock::new();
    TABLES.get_or_init(|| {
        let mut exact: FxHashMap<String, Vec<SyllableId>> = FxHashMap::default();
        let mut prefix: FxHashMap<String, Vec<SyllableId>> = FxHashMap::default();
        let mut initial_abbrev: FxHashMap<String, Vec<SyllableId>> = FxHashMap::default();

        for &syl_str in VALID_SYLLABLES {
            // Match v0.1 libime: exclude rare nasal interjections (`m`, `n`, `ng`, `hm`, `hng`) from T9 exact syllables
            // so `6` offers `o` rather than locking `Final::M`/`Final::N`, `64` doesn't pollute with `ng`,
            // and `46` doesn't suppress `g`/`h` initial fallback.
            if matches!(syl_str, "m" | "n" | "ng" | "hm" | "hng") {
                continue;
            }
            let Some(id) = SyllableId::parse(syl_str) else { continue };
            let digits = pinyin_to_t9_digits(syl_str);
            if digits.is_empty() {
                continue;
            }
            exact.entry(digits.clone()).or_default().push(id);
            for len in 1..digits.len() {
                let p = &digits[..len];
                let vec = prefix.entry(p.to_string()).or_default();
                if !vec.contains(&id) {
                    vec.push(id);
                }
            }
        }

        for &ini in &Initial::ALL {
            if ini == Initial::Zero || ini == Initial::Invalid {
                continue;
            }
            let d = pinyin_to_t9_digits(ini.as_str());
            if !d.is_empty() {
                let id = SyllableId::new(ini, Final::Zero);
                let vec = initial_abbrev.entry(d.clone()).or_default();
                if !vec.contains(&id) {
                    vec.push(id);
                }
                // Match v0.1 libime: also map `zh`/`ch`/`sh` under single digits `"9"`/`"2"`/`"7"`
                // so 1-key-per-char T9 abbreviations (e.g. `94`->中国, `75`->时间, `23`->吃饭) work!
                if d.len() == 2 {
                    let first = d[..1].to_string();
                    let v1 = initial_abbrev.entry(first).or_default();
                    if !v1.contains(&id) {
                        v1.push(id);
                    }
                }
            }
        }

        // Deterministic ordering
        for v in exact.values_mut() { v.sort(); v.dedup(); }
        for v in prefix.values_mut() { v.sort(); v.dedup(); }
        for v in initial_abbrev.values_mut() { v.sort(); v.dedup(); }

        T9Tables { exact, prefix, initial_abbrev }
    })
}

/// All valid full syllables matching `digits` exactly (e.g. `"64"` -> `[mi, ni]`).
pub fn t9_exact_syllables(digits: &str) -> &'static [SyllableId] {
    tables().exact.get(digits).map(|v| v.as_slice()).unwrap_or(&[])
}

/// All valid full syllables whose T9 digits strictly start with `digits`.
pub fn t9_prefix_syllables(digits: &str) -> &'static [SyllableId] {
    tables().prefix.get(digits).map(|v| v.as_slice()).unwrap_or(&[])
}

/// Initial-only abbreviation syllables matching `digits` (len 1 or 2, e.g. `"94"` -> `[zh]`, `"6"` -> `[m, n]`).
pub fn t9_initial_abbrevs(digits: &str) -> &'static [SyllableId] {
    tables().initial_abbrev.get(digits).map(|v| v.as_slice()).unwrap_or(&[])
}
