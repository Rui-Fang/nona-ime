use std::sync::OnceLock;
use rustc_hash::FxHashMap;
use crate::syllable::{is_valid_full_syllable, Final, Initial, SyllableId};

#[derive(Copy, Clone, Eq, PartialEq, Hash, Debug, Default)]
#[repr(u8)]
pub enum ShuangpinScheme {
    #[default]
    Xiaohe = 0,
    Ziranma = 1,
    Microsoft = 2,
    Sogou = 3,
    Ziguang = 4,
    SmartAbc = 5,
}

impl ShuangpinScheme {
    pub fn from_u8(v: u8) -> Self {
        match v {
            0 => Self::Xiaohe,
            1 => Self::Ziranma,
            2 => Self::Microsoft,
            3 => Self::Sogou,
            4 => Self::Ziguang,
            5 => Self::SmartAbc,
            _ => Self::Xiaohe,
        }
    }

    pub fn from_name(name: &str) -> Self {
        match name.to_ascii_lowercase().as_str() {
            "xiaohe" | "小鹤" => Self::Xiaohe,
            "ziranma" | "自然码" => Self::Ziranma,
            "microsoft" | "ms" | "微软" => Self::Microsoft,
            "sogou" | "搜狗" => Self::Sogou,
            "ziguang" | "紫光" => Self::Ziguang,
            "abc" | "smartabc" | "智能abc" => Self::SmartAbc,
            _ => Self::Xiaohe,
        }
    }

    /// Look up all valid full syllables matching a 2-key Shuangpin code (e.g. `"xh"` -> `[xi, ...]`).
    pub fn lookup_pair(self, pair: &str) -> &'static [SyllableId] {
        let idx = self as usize;
        all_tables()[idx].pairs.get(pair).map(|v| v.as_slice()).unwrap_or(&[])
    }

    /// Look up initial-only abbreviations matching a 1-key Shuangpin prefix (while typing odd key count).
    pub fn lookup_single(self, key: u8) -> &'static [SyllableId] {
        let idx = self as usize;
        all_tables()[idx].singles.get(&key).map(|v| v.as_slice()).unwrap_or(&[])
    }

    /// Whether `b` is a valid key in this Shuangpin scheme (usually `a..=z`, plus `;` for MS/Sogou/Ziguang).
    pub fn is_valid_key(self, b: u8) -> bool {
        b.is_ascii_lowercase()
            || (b == b';' && matches!(self, Self::Microsoft | Self::Sogou | Self::Ziguang))
    }
}

struct SpTable {
    pairs: FxHashMap<String, Vec<SyllableId>>,
    singles: FxHashMap<u8, Vec<SyllableId>>,
}

struct SchemeSpec {
    /// Zero-initial mode: `Some(b'o')` means `o` + final key; `None` means Xiaohe/Ziranma self-leading style.
    zero_key: Option<u8>,
    /// Also allow `o` as zero-initial fallback (Xiaohe / Ziranma allow `aa`, `an`, `ah` etc.).
    self_zero: bool,
    initials: &'static [(Initial, u8)],
    finals: &'static [(Final, u8)],
}

const SPEC_XIAOHE: SchemeSpec = SchemeSpec {
    zero_key: Some(b'o'),
    self_zero: true,
    initials: &[(Initial::CH, b'i'), (Initial::SH, b'u'), (Initial::ZH, b'v')],
    finals: &[
        (Final::AI, b'd'), (Final::AN, b'j'), (Final::ANG, b'h'), (Final::AO, b'c'),
        (Final::EI, b'w'), (Final::EN, b'f'), (Final::ENG, b'g'), (Final::ER, b'r'),
        (Final::IA, b'x'), (Final::IAN, b'm'), (Final::IANG, b'l'), (Final::IAO, b'n'),
        (Final::IE, b'p'), (Final::IN, b'b'), (Final::ING, b'k'), (Final::IONG, b's'),
        (Final::IU, b'q'), (Final::ONG, b's'), (Final::OU, b'z'), (Final::UA, b'x'),
        (Final::UAI, b'k'), (Final::UAN, b'r'), (Final::UANG, b'l'), (Final::UE, b't'),
        (Final::UI, b'v'), (Final::UN, b'y'), (Final::UO, b'o'), (Final::VE, b't'),
        (Final::V, b'v'),
    ],
};

const SPEC_ZIRANMA: SchemeSpec = SchemeSpec {
    zero_key: Some(b'o'),
    self_zero: true,
    initials: &[(Initial::CH, b'i'), (Initial::SH, b'u'), (Initial::ZH, b'v')],
    finals: &[
        (Final::AI, b'l'), (Final::AN, b'j'), (Final::ANG, b'h'), (Final::AO, b'k'),
        (Final::EI, b'z'), (Final::EN, b'f'), (Final::ENG, b'g'), (Final::ER, b'r'),
        (Final::IA, b'w'), (Final::IAN, b'm'), (Final::IANG, b'd'), (Final::IAO, b'c'),
        (Final::IE, b'x'), (Final::IN, b'n'), (Final::ING, b'y'), (Final::IONG, b's'),
        (Final::IU, b'q'), (Final::ONG, b's'), (Final::OU, b'b'), (Final::UA, b'w'),
        (Final::UAI, b'y'), (Final::UAN, b'r'), (Final::UANG, b'd'), (Final::UE, b't'),
        (Final::UI, b'v'), (Final::UN, b'p'), (Final::UO, b'o'), (Final::VE, b't'),
        (Final::V, b'v'),
    ],
};

const SPEC_MICROSOFT: SchemeSpec = SchemeSpec {
    zero_key: Some(b'o'),
    self_zero: false,
    initials: &[(Initial::CH, b'i'), (Initial::SH, b'u'), (Initial::ZH, b'v')],
    finals: &[
        (Final::AI, b'l'), (Final::AN, b'j'), (Final::ANG, b'h'), (Final::AO, b'k'),
        (Final::EI, b'z'), (Final::EN, b'f'), (Final::ENG, b'g'), (Final::ER, b'r'),
        (Final::IA, b'w'), (Final::IAN, b'm'), (Final::IANG, b'd'), (Final::IAO, b'c'),
        (Final::IE, b'x'), (Final::IN, b'n'), (Final::ING, b';'), (Final::IONG, b's'),
        (Final::IU, b'q'), (Final::ONG, b's'), (Final::OU, b'b'), (Final::UA, b'w'),
        (Final::UAI, b'y'), (Final::UAN, b'r'), (Final::UANG, b'd'), (Final::UE, b't'),
        (Final::UI, b'v'), (Final::UN, b'p'), (Final::UO, b'o'), (Final::VE, b'v'),
        (Final::V, b'y'),
    ],
};

const SPEC_SOGOU: SchemeSpec = SchemeSpec {
    zero_key: Some(b'o'),
    self_zero: false,
    initials: &[(Initial::CH, b'i'), (Initial::SH, b'u'), (Initial::ZH, b'v')],
    finals: &[
        (Final::AI, b'l'), (Final::AN, b'j'), (Final::ANG, b'h'), (Final::AO, b'k'),
        (Final::EI, b'z'), (Final::EN, b'f'), (Final::ENG, b'g'), (Final::ER, b'r'),
        (Final::IA, b'w'), (Final::IAN, b'm'), (Final::IANG, b'd'), (Final::IAO, b'c'),
        (Final::IE, b'x'), (Final::IN, b'n'), (Final::ING, b';'), (Final::IONG, b's'),
        (Final::IU, b'q'), (Final::ONG, b's'), (Final::OU, b'b'), (Final::UA, b'w'),
        (Final::UAI, b'y'), (Final::UAN, b'r'), (Final::UANG, b'd'), (Final::UE, b't'),
        (Final::UI, b'v'), (Final::UN, b'p'), (Final::UO, b'o'), (Final::VE, b't'),
        (Final::V, b'v'),
    ],
};

const SPEC_ZIGUANG: SchemeSpec = SchemeSpec {
    zero_key: Some(b'o'),
    self_zero: false,
    initials: &[(Initial::CH, b'a'), (Initial::SH, b'i'), (Initial::ZH, b'u')],
    finals: &[
        (Final::AI, b'p'), (Final::AN, b'r'), (Final::ANG, b's'), (Final::AO, b'q'),
        (Final::EI, b'k'), (Final::EN, b'w'), (Final::ENG, b't'), (Final::ER, b'j'),
        (Final::IA, b'x'), (Final::IAN, b'f'), (Final::IANG, b'g'), (Final::IAO, b'b'),
        (Final::IE, b'd'), (Final::IN, b'y'), (Final::ING, b';'), (Final::IONG, b'h'),
        (Final::IU, b'j'), (Final::ONG, b'h'), (Final::OU, b'z'), (Final::UA, b'x'),
        (Final::UAI, b'y'), (Final::UAN, b'l'), (Final::UANG, b'g'), (Final::UE, b'n'),
        (Final::UI, b'n'), (Final::UN, b'm'), (Final::UO, b'o'), (Final::VE, b'n'),
        (Final::V, b'v'),
    ],
};

const SPEC_SMART_ABC: SchemeSpec = SchemeSpec {
    zero_key: Some(b'o'),
    self_zero: false,
    initials: &[(Initial::CH, b'e'), (Initial::SH, b'v'), (Initial::ZH, b'a')],
    finals: &[
        (Final::AI, b'l'), (Final::AN, b'j'), (Final::ANG, b'h'), (Final::AO, b'k'),
        (Final::EI, b'q'), (Final::EN, b'f'), (Final::ENG, b'g'), (Final::ER, b'r'),
        (Final::IA, b'd'), (Final::IAN, b'w'), (Final::IANG, b't'), (Final::IAO, b'z'),
        (Final::IE, b'x'), (Final::IN, b'c'), (Final::ING, b'y'), (Final::IONG, b's'),
        (Final::IU, b'r'), (Final::ONG, b's'), (Final::OU, b'b'), (Final::UA, b'd'),
        (Final::UAI, b'c'), (Final::UAN, b'p'), (Final::UANG, b't'), (Final::UE, b'm'),
        (Final::UI, b'm'), (Final::UN, b'n'), (Final::UO, b'o'), (Final::VE, b'm'),
        (Final::V, b'v'),
    ],
};

fn build_table(spec: &SchemeSpec) -> SpTable {
    let mut pairs: FxHashMap<String, Vec<SyllableId>> = FxHashMap::default();
    let mut singles: FxHashMap<u8, Vec<SyllableId>> = FxHashMap::default();

    let mut init_keys: Vec<(Initial, u8)> = Vec::new();
    for &ini in &Initial::ALL {
        let s = ini.as_str();
        if s.len() == 1 {
            init_keys.push((ini, s.as_bytes()[0]));
        }
    }
    init_keys.extend_from_slice(spec.initials);

    let mut final_keys: Vec<(Final, u8)> = Vec::new();
    for &fin in &Final::ALL {
        let s = fin.as_str();
        if s.len() == 1 && fin != Final::V {
            final_keys.push((fin, s.as_bytes()[0]));
        }
    }
    final_keys.extend_from_slice(spec.finals);

    let mut push_pair = |k1: u8, k2: u8, id: SyllableId| {
        if !is_valid_full_syllable(id) {
            return;
        }
        let mut s = String::with_capacity(2);
        s.push(k1 as char);
        s.push(k2 as char);
        let v = pairs.entry(s).or_default();
        if !v.contains(&id) {
            v.push(id);
        }
    };

    // Regular initial + final combinations
    for &(ini, k1) in &init_keys {
        singles.entry(k1).or_default().push(SyllableId::new(ini, Final::Zero));
        for &(fin, k2) in &final_keys {
            // Canonicalize j/q/x/y + V/VE
            let canon_fin = match (ini, fin) {
                (Initial::J | Initial::Q | Initial::X | Initial::Y, Final::V) => Final::U,
                (Initial::J | Initial::Q | Initial::X | Initial::Y, Final::VE) => Final::UE,
                (Initial::L | Initial::N, Final::UE) => Final::VE,
                (_, f) => f,
            };
            push_pair(k1, k2, SyllableId::new(ini, canon_fin));
        }
    }

    // Zero-initial syllables: a, ai, an, ang, ao, e, ei, en, eng, er, o, ou
    let zero_finals = [
        Final::A, Final::AI, Final::AN, Final::ANG, Final::AO,
        Final::E, Final::EI, Final::EN, Final::ENG, Final::ER,
        Final::O, Final::OU,
    ];
    for &fin in &zero_finals {
        let id = SyllableId::new(Initial::Zero, fin);
        let fstr = fin.as_str().as_bytes();
        // Standard `o` + final key
        if let Some(zk) = spec.zero_key {
            for &(f2, k2) in &final_keys {
                if f2 == fin {
                    push_pair(zk, k2, id);
                }
            }
        }
        // Xiaohe / Ziranma self-leading zero-initial convention:
        // 1-letter finals double (`aa`, `ee`, `oo`), 2-letter keep literal (`ai`, `an`, `ao`, `ei`, `en`, `er`, `ou`),
        // 3-letter use first letter + final key (`ah` for ang, `eg` for eng).
        if spec.self_zero {
            match fstr.len() {
                1 => push_pair(fstr[0], fstr[0], id),
                2 => push_pair(fstr[0], fstr[1], id),
                3 => {
                    for &(f2, k2) in &final_keys {
                        if f2 == fin {
                            push_pair(fstr[0], k2, id);
                        }
                    }
                }
                _ => {}
            }
        }
        // Single-key zero-initial vowel fallback
        if fstr.len() == 1 {
            let v = singles.entry(fstr[0]).or_default();
            if !v.contains(&id) {
                v.push(id);
            }
        }
    }

    for v in pairs.values_mut() { v.sort(); v.dedup(); }
    for v in singles.values_mut() { v.sort(); v.dedup(); }
    SpTable { pairs, singles }
}

fn all_tables() -> &'static [SpTable; 6] {
    static ALL: OnceLock<[SpTable; 6]> = OnceLock::new();
    ALL.get_or_init(|| [
        build_table(&SPEC_XIAOHE),
        build_table(&SPEC_ZIRANMA),
        build_table(&SPEC_MICROSOFT),
        build_table(&SPEC_SOGOU),
        build_table(&SPEC_ZIGUANG),
        build_table(&SPEC_SMART_ABC),
    ])
}
