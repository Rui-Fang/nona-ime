use std::fmt;
use std::sync::OnceLock;
use rustc_hash::FxHashMap;

/// Compact 16-bit encoded syllable: high byte = Initial (1..=24), low byte = Final (1..=36).
/// `Final::Zero` represents an initial-only abbreviation (e.g. `zh`, `n`, `h`).
#[derive(Copy, Clone, Eq, PartialEq, Ord, PartialOrd, Hash, Default)]
#[repr(transparent)]
pub struct SyllableId(pub u16);

impl SyllableId {
    pub const INVALID: SyllableId = SyllableId(0);

    #[inline]
    pub const fn new(initial: Initial, fin: Final) -> Self {
        SyllableId(((initial as u16) << 8) | (fin as u16))
    }

    #[inline]
    pub const fn initial(self) -> Initial {
        Initial::from_u8((self.0 >> 8) as u8)
    }

    #[inline]
    pub const fn fin(self) -> Final {
        Final::from_u8((self.0 & 0xFF) as u8)
    }

    #[inline]
    pub const fn is_valid(self) -> bool {
        self.0 != 0 && (self.0 >> 8) != 0 && (self.0 & 0xFF) != 0
    }

    #[inline]
    pub const fn is_abbrev(self) -> bool {
        self.fin() as u8 == Final::Zero as u8 && self.initial() as u8 != Initial::Zero as u8
    }

    #[inline]
    pub const fn pinyin_len(self) -> usize {
        self.initial().as_str().len() + self.fin().as_str().len()
    }

    pub fn to_pinyin_string(self) -> String {
        let mut s = String::with_capacity(6);
        let init = self.initial().as_str();
        let fin = self.fin().as_str();
        s.push_str(init);
        s.push_str(fin);
        s
    }

    pub fn parse(raw: &str) -> Option<Self> {
        syllable_lookup_map().get(raw).copied()
    }
}

impl fmt::Debug for SyllableId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Syl({})", self.to_pinyin_string())
    }
}

#[derive(Copy, Clone, Eq, PartialEq, Ord, PartialOrd, Hash, Debug)]
#[repr(u8)]
pub enum Initial {
    Invalid = 0,
    B = 1,
    P = 2,
    M = 3,
    F = 4,
    D = 5,
    T = 6,
    N = 7,
    L = 8,
    G = 9,
    K = 10,
    H = 11,
    J = 12,
    Q = 13,
    X = 14,
    ZH = 15,
    CH = 16,
    SH = 17,
    R = 18,
    Z = 19,
    C = 20,
    S = 21,
    Y = 22,
    W = 23,
    Zero = 24,
}

impl Initial {
    pub const ALL: [Initial; 24] = [
        Initial::B, Initial::P, Initial::M, Initial::F,
        Initial::D, Initial::T, Initial::N, Initial::L,
        Initial::G, Initial::K, Initial::H, Initial::J,
        Initial::Q, Initial::X, Initial::ZH, Initial::CH,
        Initial::SH, Initial::R, Initial::Z, Initial::C,
        Initial::S, Initial::Y, Initial::W, Initial::Zero,
    ];

    #[inline]
    pub const fn from_u8(v: u8) -> Self {
        match v {
            1 => Initial::B, 2 => Initial::P, 3 => Initial::M, 4 => Initial::F,
            5 => Initial::D, 6 => Initial::T, 7 => Initial::N, 8 => Initial::L,
            9 => Initial::G, 10 => Initial::K, 11 => Initial::H, 12 => Initial::J,
            13 => Initial::Q, 14 => Initial::X, 15 => Initial::ZH, 16 => Initial::CH,
            17 => Initial::SH, 18 => Initial::R, 19 => Initial::Z, 20 => Initial::C,
            21 => Initial::S, 22 => Initial::Y, 23 => Initial::W, 24 => Initial::Zero,
            _ => Initial::Invalid,
        }
    }

    #[inline]
    pub const fn as_str(self) -> &'static str {
        match self {
            Initial::Invalid | Initial::Zero => "",
            Initial::B => "b", Initial::P => "p", Initial::M => "m", Initial::F => "f",
            Initial::D => "d", Initial::T => "t", Initial::N => "n", Initial::L => "l",
            Initial::G => "g", Initial::K => "k", Initial::H => "h", Initial::J => "j",
            Initial::Q => "q", Initial::X => "x", Initial::ZH => "zh", Initial::CH => "ch",
            Initial::SH => "sh", Initial::R => "r", Initial::Z => "z", Initial::C => "c",
            Initial::S => "s", Initial::Y => "y", Initial::W => "w",
        }
    }

    pub fn from_str(s: &str) -> Option<Self> {
        Some(match s {
            "" => Initial::Zero,
            "b" => Initial::B, "p" => Initial::P, "m" => Initial::M, "f" => Initial::F,
            "d" => Initial::D, "t" => Initial::T, "n" => Initial::N, "l" => Initial::L,
            "g" => Initial::G, "k" => Initial::K, "h" => Initial::H, "j" => Initial::J,
            "q" => Initial::Q, "x" => Initial::X, "zh" => Initial::ZH, "ch" => Initial::CH,
            "sh" => Initial::SH, "r" => Initial::R, "z" => Initial::Z, "c" => Initial::C,
            "s" => Initial::S, "y" => Initial::Y, "w" => Initial::W,
            _ => return None,
        })
    }
}

#[derive(Copy, Clone, Eq, PartialEq, Ord, PartialOrd, Hash, Debug)]
#[repr(u8)]
pub enum Final {
    Invalid = 0,
    A = 1,
    AI = 2,
    AN = 3,
    ANG = 4,
    AO = 5,
    E = 6,
    EI = 7,
    EN = 8,
    ENG = 9,
    ER = 10,
    O = 11,
    ONG = 12,
    OU = 13,
    I = 14,
    IA = 15,
    IE = 16,
    IAO = 17,
    IU = 18,
    IAN = 19,
    IN = 20,
    IANG = 21,
    ING = 22,
    IONG = 23,
    U = 24,
    UA = 25,
    UO = 26,
    UAI = 27,
    UI = 28,
    UAN = 29,
    UN = 30,
    UANG = 31,
    V = 32,
    VE = 33,
    UE = 34,
    NG = 35,
    Zero = 36,
    M = 37,
    N = 38,
    HM = 39,
}

impl Final {
    pub const ALL: [Final; 39] = [
        Final::A, Final::AI, Final::AN, Final::ANG, Final::AO,
        Final::E, Final::EI, Final::EN, Final::ENG, Final::ER,
        Final::O, Final::ONG, Final::OU,
        Final::I, Final::IA, Final::IE, Final::IAO, Final::IU,
        Final::IAN, Final::IN, Final::IANG, Final::ING, Final::IONG,
        Final::U, Final::UA, Final::UO, Final::UAI, Final::UI,
        Final::UAN, Final::UN, Final::UANG,
        Final::V, Final::VE, Final::UE, Final::NG, Final::Zero,
        Final::M, Final::N, Final::HM,
    ];

    #[inline]
    pub const fn from_u8(v: u8) -> Self {
        match v {
            1 => Final::A, 2 => Final::AI, 3 => Final::AN, 4 => Final::ANG, 5 => Final::AO,
            6 => Final::E, 7 => Final::EI, 8 => Final::EN, 9 => Final::ENG, 10 => Final::ER,
            11 => Final::O, 12 => Final::ONG, 13 => Final::OU,
            14 => Final::I, 15 => Final::IA, 16 => Final::IE, 17 => Final::IAO, 18 => Final::IU,
            19 => Final::IAN, 20 => Final::IN, 21 => Final::IANG, 22 => Final::ING, 23 => Final::IONG,
            24 => Final::U, 25 => Final::UA, 26 => Final::UO, 27 => Final::UAI, 28 => Final::UI,
            29 => Final::UAN, 30 => Final::UN, 31 => Final::UANG,
            32 => Final::V, 33 => Final::VE, 34 => Final::UE, 35 => Final::NG, 36 => Final::Zero,
            37 => Final::M, 38 => Final::N, 39 => Final::HM,
            _ => Final::Invalid,
        }
    }

    #[inline]
    pub const fn as_str(self) -> &'static str {
        match self {
            Final::Invalid | Final::Zero => "",
            Final::A => "a", Final::AI => "ai", Final::AN => "an", Final::ANG => "ang", Final::AO => "ao",
            Final::E => "e", Final::EI => "ei", Final::EN => "en", Final::ENG => "eng", Final::ER => "er",
            Final::O => "o", Final::ONG => "ong", Final::OU => "ou",
            Final::I => "i", Final::IA => "ia", Final::IE => "ie", Final::IAO => "iao", Final::IU => "iu",
            Final::IAN => "ian", Final::IN => "in", Final::IANG => "iang", Final::ING => "ing", Final::IONG => "iong",
            Final::U => "u", Final::UA => "ua", Final::UO => "uo", Final::UAI => "uai", Final::UI => "ui",
            Final::UAN => "uan", Final::UN => "un", Final::UANG => "uang",
            Final::V => "v", Final::VE => "ve", Final::UE => "ue", Final::NG => "ng",
            Final::M => "m", Final::N => "n", Final::HM => "hm",
        }
    }

    pub fn from_str(s: &str) -> Option<Self> {
        Some(match s {
            "" => Final::Zero,
            "a" => Final::A, "ai" => Final::AI, "an" => Final::AN, "ang" => Final::ANG, "ao" => Final::AO,
            "e" => Final::E, "ei" => Final::EI, "en" => Final::EN, "eng" => Final::ENG, "er" => Final::ER,
            "o" => Final::O, "ong" => Final::ONG, "ou" => Final::OU,
            "i" => Final::I, "ia" => Final::IA, "ie" => Final::IE, "iao" => Final::IAO, "iu" => Final::IU,
            "ian" => Final::IAN, "in" => Final::IN, "iang" => Final::IANG, "ing" => Final::ING, "iong" => Final::IONG,
            "u" => Final::U, "ua" => Final::UA, "uo" => Final::UO, "uai" => Final::UAI, "ui" => Final::UI,
            "uan" => Final::UAN, "un" => Final::UN, "uang" => Final::UANG,
            "v" | "ü" => Final::V, "ve" | "üe" => Final::VE, "ue" => Final::UE, "ng" => Final::NG,
            _ => return None,
        })
    }
}

#[derive(Copy, Clone, Eq, PartialEq, Debug)]
pub struct Syllable {
    pub text: &'static str,
    pub id: SyllableId,
}

/// Complete Mandarin Pinyin valid full syllables (matching libime/rime standard set).
pub const VALID_SYLLABLES: &[&str] = &[
    // Zero initial
    "a", "ai", "an", "ang", "ao",
    "e", "ei", "en", "eng", "er",
    "o", "ou",
    // B
    "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
    // P
    "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
    // M
    "m", "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
    // F
    "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
    // D
    "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "duang", "dui", "dun", "duo",
    // T
    "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
    // N
    "n", "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ng", "ni", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve",
    // L
    "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lun", "luo", "lv", "lve",
    // G
    "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
    // K
    "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
    // H
    "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hm", "hng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
    // J
    "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
    // Q
    "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
    // X
    "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
    // ZH
    "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo",
    // CH
    "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo",
    // SH
    "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo",
    // R
    "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
    // Z
    "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
    // C
    "ca", "cai", "can", "cang", "cao", "ce", "cei", "cen", "ceng", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
    // S
    "sa", "sai", "san", "sang", "sao", "se", "sei", "sen", "seng", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
    // Y
    "ya", "yai", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
    // W
    "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
];

fn parse_canonical(s: &str) -> Option<SyllableId> {
    if s.is_empty() {
        return None;
    }
    // Special nasal/interjection syllables (distinct from initial-only Final::Zero abbreviations)
    match s {
        "m" => return Some(SyllableId::new(Initial::Zero, Final::M)),
        "n" => return Some(SyllableId::new(Initial::Zero, Final::N)),
        "ng" => return Some(SyllableId::new(Initial::Zero, Final::NG)),
        "hm" => return Some(SyllableId::new(Initial::Zero, Final::HM)),
        "hng" => return Some(SyllableId::new(Initial::H, Final::NG)),
        _ => {}
    }
    let (init, rest) = if let Some(r) = s.strip_prefix("zh") {
        (Initial::ZH, r)
    } else if let Some(r) = s.strip_prefix("ch") {
        (Initial::CH, r)
    } else if let Some(r) = s.strip_prefix("sh") {
        (Initial::SH, r)
    } else {
        let first = &s[..1];
        if let Some(i) = Initial::from_str(first) {
            if i != Initial::Zero {
                (i, &s[1..])
            } else {
                (Initial::Zero, s)
            }
        } else {
            (Initial::Zero, s)
        }
    };
    let fin = Final::from_str(rest)?;
    // Canonicalize ue/ve and j/q/x/y+v
    let fin = match (init, fin) {
        (Initial::L | Initial::N, Final::UE) => Final::VE,
        (Initial::J | Initial::Q | Initial::X | Initial::Y, Final::V) => Final::U,
        (Initial::J | Initial::Q | Initial::X | Initial::Y, Final::VE) => Final::UE,
        (_, f) => f,
    };
    Some(SyllableId::new(init, fin))
}

pub fn syllable_lookup_map() -> &'static FxHashMap<&'static str, SyllableId> {
    static MAP: OnceLock<FxHashMap<&'static str, SyllableId>> = OnceLock::new();
    MAP.get_or_init(|| {
        let mut m = FxHashMap::default();
        for &syl in VALID_SYLLABLES {
            if let Some(id) = parse_canonical(syl) {
                m.insert(syl, id);
            }
        }
        // Common alternate spellings used in Rime / user input / dict_sc.txt
        for (alias, canon) in [
            ("lue", "lve"),
            ("nue", "nve"),
            ("lü", "lv"),
            ("nü", "nv"),
            ("lüe", "lve"),
            ("nüe", "nve"),
            ("jv", "ju"),
            ("qv", "qu"),
            ("xv", "xu"),
            ("yv", "yu"),
            ("jü", "ju"),
            ("qü", "qu"),
            ("xü", "xu"),
            ("yü", "yu"),
            ("jve", "jue"),
            ("qve", "que"),
            ("xve", "xue"),
            ("yve", "yue"),
            ("jüe", "jue"),
            ("qüe", "que"),
            ("xüe", "xue"),
            ("yüe", "yue"),
            ("r", "er"),
        ] {
            if let Some(&id) = m.get(canon) {
                m.insert(alias, id);
            }
        }
        m
    })
}

/// Strict prefix map for 26-key QWERTY partial-final matching (e.g. `"zhon"` -> `[zhong]`, `"don"` -> `[dong]`).
pub fn qwerty_prefix_syllables(prefix: &str) -> &'static [SyllableId] {
    static PREF: OnceLock<FxHashMap<String, Vec<SyllableId>>> = OnceLock::new();
    let map = PREF.get_or_init(|| {
        let mut m: FxHashMap<String, Vec<SyllableId>> = FxHashMap::default();
        for &syl in VALID_SYLLABLES {
            if matches!(syl, "m" | "n" | "ng" | "hm" | "hng") {
                continue;
            }
            let Some(id) = parse_canonical(syl) else { continue };
            for len in 2..syl.len() {
                let p = &syl[..len];
                let v = m.entry(p.to_string()).or_default();
                if !v.contains(&id) {
                    v.push(id);
                }
            }
        }
        for v in m.values_mut() {
            v.sort();
            v.dedup();
        }
        m
    });
    map.get(prefix).map(|v| v.as_slice()).unwrap_or(&[])
}

/// Normalize Unicode tone-marked pinyin syllable (e.g. `huā` -> `hua`, `nǚ` -> `nv`, `lǜ` -> `lv`)
/// and strip optional `;aux` suffix used by auxiliary-code Rime tables.
fn normalize_pinyin_token(raw: &str) -> std::borrow::Cow<'_, str> {
    let base = raw.split(';').next().unwrap_or(raw);
    if base.bytes().all(|b| b.is_ascii_lowercase()) {
        return std::borrow::Cow::Borrowed(base);
    }
    if base.is_ascii() {
        return std::borrow::Cow::Owned(base.to_ascii_lowercase());
    }
    let mut out = String::with_capacity(base.len());
    for ch in base.chars() {
        match ch {
            'ā' | 'á' | 'ǎ' | 'à' | 'Ā' | 'Á' | 'Ǎ' | 'À' => out.push('a'),
            'ē' | 'é' | 'ě' | 'è' | 'ê' | 'ế' | 'ề' | 'Ē' | 'É' | 'Ě' | 'È' => out.push('e'),
            'ī' | 'í' | 'ǐ' | 'ì' | 'Ī' | 'Í' | 'Ǐ' | 'Ì' => out.push('i'),
            'ō' | 'ó' | 'ǒ' | 'ò' | 'Ō' | 'Ó' | 'Ǒ' | 'Ò' => out.push('o'),
            'ū' | 'ú' | 'ǔ' | 'ù' | 'Ū' | 'Ú' | 'Ǔ' | 'Ù' => out.push('u'),
            'ǖ' | 'ǘ' | 'ǚ' | 'ǜ' | 'ü' | 'Ǖ' | 'Ǘ' | 'Ǚ' | 'Ǜ' | 'Ü' => out.push('v'),
            'ń' | 'ň' | 'ǹ' | 'Ń' | 'Ň' | 'Ǹ' => out.push('n'),
            'ḿ' | 'Ḿ' => out.push('m'),
            'a'..='z' => out.push(ch),
            'A'..='Z' => out.push(ch.to_ascii_lowercase()),
            '1'..='5' => out.push(ch),
            _ => {
                for lc in ch.to_lowercase() {
                    out.push(lc);
                }
            }
        }
    }
    std::borrow::Cow::Owned(out)
}

/// Parse an apostrophe- or space-separated full pinyin string (e.g. `ni'hao`, `ni hao`, or `nǐ hǎo`)
/// into a sequence of canonical `SyllableId`s.
pub fn encode_pinyin_sequence(pinyin: &str) -> Option<Vec<SyllableId>> {
    let mut out = Vec::new();
    for part in pinyin.split(|c: char| c == '\'' || c == ' ' || c == '\t') {
        let p = part.trim();
        if p.is_empty() {
            continue;
        }
        let lower = normalize_pinyin_token(p);
        let stripped = lower
            .strip_suffix(|c: char| matches!(c, '1'..='5'))
            .unwrap_or(&lower);
        if stripped.is_empty() {
            return None;
        }
        let id = SyllableId::parse(stripped).or_else(|| {
            // Allow single-initial abbreviation in custom phrases/user entries
            Initial::from_str(stripped)
                .filter(|&i| i != Initial::Zero)
                .map(|i| SyllableId::new(i, Final::Zero))
        })?;
        out.push(id);
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

/// Returns whether `(initial, final)` is a valid full Mandarin syllable.
pub fn is_valid_full_syllable(id: SyllableId) -> bool {
    static SET: OnceLock<rustc_hash::FxHashSet<SyllableId>> = OnceLock::new();
    let set = SET.get_or_init(|| {
        let mut s = rustc_hash::FxHashSet::default();
        for &syl in VALID_SYLLABLES {
            if let Some(id) = parse_canonical(syl) {
                s.insert(id);
            }
        }
        s
    });
    set.contains(&id)
}
