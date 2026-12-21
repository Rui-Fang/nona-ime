//! Zhuyin (Bopomofo) syllable-to-Hanyu-Pinyin converter for compiling Taiwan
//! dictionaries (such as `libchewing-data/dict/chewing/tsi.csv`) into `SyllableId`s.

use crate::syllable::SyllableId;

/// Convert a single Zhuyin (Bopomofo) syllable (optionally carrying tone marks `ˊ ˇ ˋ ˙`)
/// into a canonical `SyllableId`.
pub fn zhuyin_to_syllable(raw: &str) -> Option<SyllableId> {
    let mut ini = "";
    let mut med = '\0';
    let mut fin = "";

    for ch in raw.chars() {
        match ch {
            // Tone marks & whitespace
            'ˊ' | 'ˇ' | 'ˋ' | '˙' | 'ˉ' | ' ' | '\t' => continue,
            // Initials
            'ㄅ' => ini = "b",
            'ㄆ' => ini = "p",
            'ㄇ' => ini = "m",
            'ㄈ' => ini = "f",
            'ㄉ' => ini = "d",
            'ㄊ' => ini = "t",
            'ㄋ' => ini = "n",
            'ㄌ' => ini = "l",
            'ㄍ' => ini = "g",
            'ㄎ' => ini = "k",
            'ㄏ' => ini = "h",
            'ㄐ' => ini = "j",
            'ㄑ' => ini = "q",
            'ㄒ' => ini = "x",
            'ㄓ' => ini = "zh",
            'ㄔ' => ini = "ch",
            'ㄕ' => ini = "sh",
            'ㄖ' => ini = "r",
            'ㄗ' => ini = "z",
            'ㄘ' => ini = "c",
            'ㄙ' => ini = "s",
            // Medials
            'ㄧ' => med = 'i',
            'ㄨ' => med = 'u',
            'ㄩ' => med = 'v',
            // Finals
            'ㄚ' => fin = "a",
            'ㄛ' => fin = "o",
            'ㄜ' => fin = "e",
            'ㄝ' => fin = "eh",
            'ㄞ' => fin = "ai",
            'ㄟ' => fin = "ei",
            'ㄠ' => fin = "ao",
            'ㄡ' => fin = "ou",
            'ㄢ' => fin = "an",
            'ㄣ' => fin = "en",
            'ㄤ' => fin = "ang",
            'ㄥ' => fin = "eng",
            'ㄦ' => fin = "er",
            _ => return None,
        }
    }

    if ini.is_empty() && med == '\0' && fin.is_empty() {
        return None;
    }

    let py: String = if ini.is_empty() {
        // Zero-initial syllables
        match (med, fin) {
            ('\0', "eh") => "e".to_string(),
            ('\0', f) if !f.is_empty() => f.to_string(),
            ('i', "") => "yi".to_string(),
            ('i', "a") => "ya".to_string(),
            ('i', "o") => "yo".to_string(),
            ('i', "eh") | ('i', "e") => "ye".to_string(),
            ('i', "ai") => "yai".to_string(),
            ('i', "ao") => "yao".to_string(),
            ('i', "ou") => "you".to_string(),
            ('i', "an") => "yan".to_string(),
            ('i', "en") => "yin".to_string(),
            ('i', "ang") => "yang".to_string(),
            ('i', "eng") => "ying".to_string(),
            ('u', "") => "wu".to_string(),
            ('u', "a") => "wa".to_string(),
            ('u', "o") => "wo".to_string(),
            ('u', "ai") => "wai".to_string(),
            ('u', "ei") => "wei".to_string(),
            ('u', "an") => "wan".to_string(),
            ('u', "en") => "wen".to_string(),
            ('u', "ang") => "wang".to_string(),
            ('u', "eng") => "weng".to_string(),
            ('v', "") => "yu".to_string(),
            ('v', "eh") | ('v', "e") => "yue".to_string(),
            ('v', "an") => "yuan".to_string(),
            ('v', "en") => "yun".to_string(),
            ('v', "eng") => "yong".to_string(),
            _ => return None,
        }
    } else {
        // Syllables with an explicit initial
        match (med, fin) {
            ('\0', "") => match ini {
                "zh" | "ch" | "sh" | "r" | "z" | "c" | "s" => format!("{ini}i"),
                _ => return None,
            },
            ('\0', "eh") => format!("{ini}e"),
            ('\0', f) => format!("{ini}{f}"),
            ('i', "") => format!("{ini}i"),
            ('i', "a") => format!("{ini}ia"),
            ('i', "eh") | ('i', "e") => format!("{ini}ie"),
            ('i', "ao") => format!("{ini}iao"),
            ('i', "ou") => format!("{ini}iu"),
            ('i', "an") => format!("{ini}ian"),
            ('i', "en") => format!("{ini}in"),
            ('i', "ang") => format!("{ini}iang"),
            ('i', "eng") => format!("{ini}ing"),
            ('u', "") => format!("{ini}u"),
            ('u', "a") => format!("{ini}ua"),
            ('u', "o") => match ini {
                "b" | "p" | "m" | "f" => format!("{ini}o"),
                _ => format!("{ini}uo"),
            },
            ('u', "ai") => format!("{ini}uai"),
            ('u', "ei") => format!("{ini}ui"),
            ('u', "an") => format!("{ini}uan"),
            ('u', "en") => format!("{ini}un"),
            ('u', "ang") => format!("{ini}uang"),
            ('u', "eng") => format!("{ini}ong"),
            ('v', "") => match ini {
                "j" | "q" | "x" => format!("{ini}u"),
                "n" | "l" => format!("{ini}v"),
                _ => return None,
            },
            ('v', "eh") | ('v', "e") => match ini {
                "j" | "q" | "x" => format!("{ini}ue"),
                "n" | "l" => format!("{ini}ve"),
                _ => return None,
            },
            ('v', "an") => match ini {
                "j" | "q" | "x" => format!("{ini}uan"),
                "n" | "l" => format!("{ini}van"),
                _ => return None,
            },
            ('v', "en") => match ini {
                "j" | "q" | "x" => format!("{ini}un"),
                _ => return None,
            },
            ('v', "eng") => match ini {
                "j" | "q" | "x" => format!("{ini}iong"),
                _ => return None,
            },
            _ => return None,
        }
    };

    SyllableId::parse(&py)
}

/// Parse a space-separated Zhuyin sequence (e.g. `"ㄖㄨㄢˇ ㄊㄧˇ"`) into `Vec<SyllableId>`.
pub fn encode_zhuyin_sequence(seq: &str) -> Option<Vec<SyllableId>> {
    let mut out = Vec::new();
    for tok in seq.split_whitespace() {
        out.push(zhuyin_to_syllable(tok)?);
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_zhuyin_to_pinyin_taiwan_phrases() {
        let cases = [
            ("ㄖㄨㄢˇ ㄊㄧˇ", "ruan'ti"),
            ("ㄌㄜˋ ㄙㄜˋ", "le'se"),
            ("ㄧㄥˊ ㄇㄨˋ", "ying'mu"),
            ("ㄙㄨㄟˊ ㄕㄣ ㄉㄧㄝˊ", "sui'shen'die"),
            ("ㄗㄨㄛˋ ㄧㄝˋ ㄒㄧˋ ㄊㄨㄥˇ", "zuo'ye'xi'tong"),
            ("ㄖㄣˊ ㄍㄨㄥ ㄓˋ ㄏㄨㄟˋ", "ren'gong'zhi'hui"),
            ("ㄐㄧˋ ㄧˋ ㄊㄧˇ", "ji'yi'ti"),
            ("ㄩㄝˋ ㄌㄧㄤ˙", "yue'liang"),
            ("ㄋㄩˇ ㄌㄩˋ", "nv'lv"),
            ("ㄐㄩㄣ ㄒㄩㄝˇ", "jun'xue"),
            ("ㄦˊ ㄊㄨㄥˊ", "er'tong"),
            ("ㄨㄥ ㄧㄥ ㄩㄥ", "weng'ying'yong"),
        ];
        for (zh, expected) in cases {
            let syls = encode_zhuyin_sequence(zh).unwrap_or_else(|| panic!("failed on {zh}"));
            let got = syls
                .iter()
                .map(|s| s.to_pinyin_string())
                .collect::<Vec<_>>()
                .join("'");
            assert_eq!(got, expected, "mismatch for {zh}");
        }
    }
}
