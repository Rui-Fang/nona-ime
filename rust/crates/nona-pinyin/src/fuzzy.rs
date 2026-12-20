use bitflags::bitflags;
use smallvec::SmallVec;
use crate::syllable::{is_valid_full_syllable, Final, Initial, SyllableId};

bitflags! {
    #[derive(Copy, Clone, Eq, PartialEq, Hash, Debug, Default)]
    pub struct FuzzyFlags: u32 {
        const Z_ZH     = 1 << 0;
        const C_CH     = 1 << 1;
        const S_SH     = 1 << 2;
        const N_L      = 1 << 3;
        const R_L      = 1 << 4;
        const F_H      = 1 << 5;
        const AN_ANG   = 1 << 6;
        const EN_ENG   = 1 << 7;
        const IN_ING   = 1 << 8;
        const IAN_IANG = 1 << 9;
        const UAN_UANG = 1 << 10;
        const U_OU     = 1 << 11;
        const VE_UE    = 1 << 12;
        const V_U      = 1 << 13;
    }
}

/// Log10*1000 penalty applied to fuzzy-expanded syllables (~ -0.30 log10, matching libime log10(0.5)).
pub const FUZZY_COST_Q1000: i16 = -301;

/// Expand a canonical syllable into `(SyllableId, cost_penalty_q1000)` variants according to `flags`.
/// Always includes `(syl, 0)` first.
pub fn expand_fuzzy(syl: SyllableId, flags: FuzzyFlags) -> SmallVec<[(SyllableId, i16); 8]> {
    let mut out = SmallVec::new();
    out.push((syl, 0));
    if flags.is_empty() || !syl.is_valid() {
        return out;
    }

    let i0 = syl.initial();
    let f0 = syl.fin();

    let mut initials: SmallVec<[Initial; 3]> = SmallVec::new();
    initials.push(i0);
    if flags.contains(FuzzyFlags::Z_ZH) {
        if i0 == Initial::Z { initials.push(Initial::ZH); }
        else if i0 == Initial::ZH { initials.push(Initial::Z); }
    }
    if flags.contains(FuzzyFlags::C_CH) {
        if i0 == Initial::C { initials.push(Initial::CH); }
        else if i0 == Initial::CH { initials.push(Initial::C); }
    }
    if flags.contains(FuzzyFlags::S_SH) {
        if i0 == Initial::S { initials.push(Initial::SH); }
        else if i0 == Initial::SH { initials.push(Initial::S); }
    }
    if flags.contains(FuzzyFlags::N_L) {
        if i0 == Initial::N { initials.push(Initial::L); }
        else if i0 == Initial::L { initials.push(Initial::N); }
    }
    if flags.contains(FuzzyFlags::R_L) {
        if i0 == Initial::R { initials.push(Initial::L); }
        else if i0 == Initial::L { initials.push(Initial::R); }
    }
    if flags.contains(FuzzyFlags::F_H) {
        if i0 == Initial::F { initials.push(Initial::H); }
        else if i0 == Initial::H { initials.push(Initial::F); }
    }

    let mut finals: SmallVec<[Final; 3]> = SmallVec::new();
    finals.push(f0);
    if flags.contains(FuzzyFlags::AN_ANG) {
        if f0 == Final::AN { finals.push(Final::ANG); }
        else if f0 == Final::ANG { finals.push(Final::AN); }
    }
    if flags.contains(FuzzyFlags::EN_ENG) {
        if f0 == Final::EN { finals.push(Final::ENG); }
        else if f0 == Final::ENG { finals.push(Final::EN); }
    }
    if flags.contains(FuzzyFlags::IN_ING) {
        if f0 == Final::IN { finals.push(Final::ING); }
        else if f0 == Final::ING { finals.push(Final::IN); }
    }
    if flags.contains(FuzzyFlags::IAN_IANG) {
        if f0 == Final::IAN { finals.push(Final::IANG); }
        else if f0 == Final::IANG { finals.push(Final::IAN); }
    }
    if flags.contains(FuzzyFlags::UAN_UANG) {
        if f0 == Final::UAN { finals.push(Final::UANG); }
        else if f0 == Final::UANG { finals.push(Final::UAN); }
    }
    if flags.contains(FuzzyFlags::U_OU) {
        if f0 == Final::U { finals.push(Final::OU); }
        else if f0 == Final::OU { finals.push(Final::U); }
    }
    if flags.contains(FuzzyFlags::VE_UE) {
        if f0 == Final::VE {
            finals.push(Final::UE);
        } else if f0 == Final::UE {
            finals.push(Final::VE);
        }
    }
    if flags.contains(FuzzyFlags::V_U) {
        if f0 == Final::V { finals.push(Final::U); }
        else if f0 == Final::U && (i0 == Initial::L || i0 == Initial::N) {
            finals.push(Final::V);
        }
    }

    for &ini in &initials {
        for &fin in &finals {
            if ini == i0 && fin == f0 {
                continue;
            }
            let cand = SyllableId::new(ini, fin);
            if fin == Final::Zero || is_valid_full_syllable(cand) {
                if !out.iter().any(|&(s, _)| s == cand) {
                    out.push((cand, FUZZY_COST_Q1000));
                }
            }
        }
    }
    out
}
