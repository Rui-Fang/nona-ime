//! Zero-allocation flat binary snapshot encoder for single-call DirectByteBuffer JNI transfer.
//!
//! Layout (little-endian):
//! - Header (32 bytes):
//!   - `magic: u32` (`0x4E4F4E41` = "NONA")
//!   - `flags: u32` (bit0=composing, bit1=has_locks, bit2=is_chaizi, bit3=has_commit, bit4=neural_eligible)
//!   - `revision: u64`
//!   - `cand_count: u16`, `preedit_count: u16`, `t9_opt_count: u16`, `stroke_len: u16`
//!   - `commit_len: u32`, `total_bytes: u32`
//! - `commit_utf8` (`commit_len` bytes)
//! - `stroke_digits` (`stroke_len` ASCII bytes)
//! - `preedit_spans`: repeated `[locked: u8, len: u16, utf8_bytes]`
//! - `t9_options`: repeated `[begin: u16, end: u16, syl_id: u16, len: u8, utf8_bytes]`
//! - `candidates`: repeated `[source: u8, display_len: u16, comment_len: u16, display_utf8, comment_utf8]`

use crate::session::NonaSession;

pub const SNAPSHOT_MAGIC: u32 = 0x4E4F_4E41;
pub const FLAG_COMPOSING: u32 = 1 << 0;
pub const FLAG_HAS_LOCKS: u32 = 1 << 1;
pub const FLAG_IS_CHAIZI: u32 = 1 << 2;
pub const FLAG_HAS_COMMIT: u32 = 1 << 3;
pub const FLAG_NEURAL_ELIGIBLE: u32 = 1 << 4;

/// Encode session state (top `max_candidates` for the visible bar) into `out` buffer.
/// Returns number of bytes written (0 if buffer too small).
pub fn encode_snapshot_to_buf(
    session: &mut NonaSession,
    max_candidates: usize,
    out: &mut [u8],
) -> usize {
    if out.len() < 32 {
        return 0;
    }
    let commit_len_peek = session.pending_commit.as_deref().map(|s| s.len()).unwrap_or(0);
    let stroke_len_peek = session.stroke_filter().len();
    if 32 + commit_len_peek + stroke_len_peek > out.len() {
        return 0;
    }
    let commit = session.take_commit();
    let commit_bytes = commit.as_deref().unwrap_or("").as_bytes();
    let stroke = session.stroke_filter();
    let preedits = session.preedit_spans();
    let t9_opts = session.t9_options();
    let cands = session.display_order();
    let cand_n = cands.len().min(max_candidates).min(u16::MAX as usize);

    let mut flags = 0u32;
    if session.is_composing() {
        flags |= FLAG_COMPOSING;
    }
    if session.has_locks() {
        flags |= FLAG_HAS_LOCKS;
    }
    if session.is_chaizi_mode() {
        flags |= FLAG_IS_CHAIZI;
    }
    if !commit_bytes.is_empty() {
        flags |= FLAG_HAS_COMMIT;
    }

    if session.neural_gate_reason() == "none" {
        flags |= FLAG_NEURAL_ELIGIBLE;
    }

    let mut pos = 32usize;
    let write_slice = |buf: &mut [u8], pos: &mut usize, data: &[u8]| -> bool {
        if *pos + data.len() > buf.len() {
            return false;
        }
        buf[*pos..*pos + data.len()].copy_from_slice(data);
        *pos += data.len();
        true
    };

    if !write_slice(out, &mut pos, commit_bytes) {
        return 0;
    }
    if !write_slice(out, &mut pos, stroke) {
        return 0;
    }

    let mut preedit_written = 0u16;
    for sp in preedits {
        let tb = sp.text.as_bytes();
        if tb.len() > u16::MAX as usize || pos + 3 + tb.len() > out.len() {
            break;
        }
        out[pos] = sp.locked as u8;
        out[pos + 1..pos + 3].copy_from_slice(&(tb.len() as u16).to_le_bytes());
        pos += 3;
        out[pos..pos + tb.len()].copy_from_slice(tb);
        pos += tb.len();
        preedit_written += 1;
    }

    let mut t9_written = 0u16;
    for opt in t9_opts {
        let lb = opt.label.as_bytes();
        if lb.len() > u8::MAX as usize || pos + 7 + lb.len() > out.len() {
            break;
        }
        out[pos..pos + 2].copy_from_slice(&opt.begin.to_le_bytes());
        out[pos + 2..pos + 4].copy_from_slice(&opt.end.to_le_bytes());
        out[pos + 4..pos + 6].copy_from_slice(&opt.syllable.0.to_le_bytes());
        out[pos + 6] = lb.len() as u8;
        pos += 7;
        out[pos..pos + lb.len()].copy_from_slice(lb);
        pos += lb.len();
        t9_written += 1;
    }

    let mut cand_written = 0u16;
    for &index in &cands[..cand_n] {
        let c = &session.canonical_candidates()[index];
        let db = c.display.as_bytes();
        let cb = c.comment.as_bytes();
        if db.len() > u16::MAX as usize
            || cb.len() > u16::MAX as usize
            || pos + 5 + db.len() + cb.len() > out.len()
        {
            break;
        }
        out[pos] = c.source as u8;
        out[pos + 1..pos + 3].copy_from_slice(&(db.len() as u16).to_le_bytes());
        out[pos + 3..pos + 5].copy_from_slice(&(cb.len() as u16).to_le_bytes());
        pos += 5;
        out[pos..pos + db.len()].copy_from_slice(db);
        pos += db.len();
        out[pos..pos + cb.len()].copy_from_slice(cb);
        pos += cb.len();
        cand_written += 1;
    }

    // Write 32-byte header
    out[0..4].copy_from_slice(&SNAPSHOT_MAGIC.to_le_bytes());
    out[4..8].copy_from_slice(&flags.to_le_bytes());
    out[8..16].copy_from_slice(&session.revision.to_le_bytes());
    out[16..18].copy_from_slice(&cand_written.to_le_bytes());
    out[18..20].copy_from_slice(&preedit_written.to_le_bytes());
    out[20..22].copy_from_slice(&t9_written.to_le_bytes());
    out[22..24].copy_from_slice(&(stroke.len() as u16).to_le_bytes());
    out[24..28].copy_from_slice(&(commit_bytes.len() as u32).to_le_bytes());
    out[28..32].copy_from_slice(&(pos as u32).to_le_bytes());
    pos
}
