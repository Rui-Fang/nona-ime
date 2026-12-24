//! Quantized Q4_0 / Q8_0 SIMD kernels (ARM64 NEON + runtime `dotprod`, x86_64 AVX2, scalar fallback).

use crate::pool::global_pool;

pub const GROUP_SIZE: usize = 32;
pub const Q4_0_BLOCK_BYTES: usize = 18; // 2B f16 scale + 16B packed nibbles
pub const Q8_0_BLOCK_BYTES: usize = 34; // 2B f16 scale + 32B int8

/// Quantized activation block (32 weights): f32 scale + 32 aligned int8 values.
#[repr(C, align(16))]
#[derive(Copy, Clone)]
pub struct ActQ8Block {
    pub qs: [i8; 32],
    pub scale: f32,
}

impl Default for ActQ8Block {
    fn default() -> Self {
        Self {
            qs: [0; 32],
            scale: 0.0,
        }
    }
}

/// Return active SIMD GEMM backend identifier for diagnostics.
pub fn active_simd_backend() -> &'static str {
    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("i8mm") {
            return "aarch64-i8mm";
        }
        if std::arch::is_aarch64_feature_detected!("dotprod") {
            return "aarch64-dotprod";
        }
        return "aarch64-neon";
    }
    #[cfg(target_arch = "x86_64")]
    {
        if std::arch::is_x86_feature_detected!("avx2") {
            return "x86_64-avx2";
        }
        return "x86_64-scalar";
    }
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    {
        "scalar"
    }
}

/// Fast IEEE-754 binary16 (f16) -> f32 conversion (branchless fast path for normal numbers).
#[inline(always)]
pub fn f16_to_f32(bits: u16) -> f32 {
    let exp = ((bits >> 10) & 0x1F) as u32;
    let sign = ((bits as u32) & 0x8000) << 16;
    let frac = (bits & 0x03FF) as u32;
    if exp != 0 && exp != 31 {
        return f32::from_bits(sign | ((exp + 112) << 23) | (frac << 13));
    }
    if exp == 0 {
        if frac == 0 {
            return f32::from_bits(sign);
        }
        let mut f = frac;
        let mut e = 127i32 - 14;
        while (f & 0x0400) == 0 {
            f <<= 1;
            e -= 1;
        }
        f &= 0x03FF;
        f32::from_bits(sign | ((e as u32) << 23) | (f << 13))
    } else {
        f32::from_bits(sign | 0x7F80_0000 | (frac << 13))
    }
}

/// Dequantize a single Q8_0 weight row (`row_bytes.len() == (cols / 32) * 34`) into `dst[..cols]`.
pub fn dequantize_q8_row(row_bytes: &[u8], dst: &mut [f32]) {
    let nb = dst.len() / GROUP_SIZE;
    for b in 0..nb {
        let blk = &row_bytes[b * Q8_0_BLOCK_BYTES..(b + 1) * Q8_0_BLOCK_BYTES];
        let scale = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
        let out = &mut dst[b * GROUP_SIZE..(b + 1) * GROUP_SIZE];
        for j in 0..GROUP_SIZE {
            out[j] = (blk[2 + j] as i8 as f32) * scale;
        }
    }
}

/// Quantize `m` activation rows (`src` is `[m, k]` f32) into `[m, k/32]` `ActQ8Block`s.
pub fn quantize_activations_q8(src: &[f32], m: usize, k: usize, dst: &mut Vec<ActQ8Block>) {
    let nb = k / GROUP_SIZE;
    dst.resize(m * nb, ActQ8Block::default());
    for r in 0..m {
        let row = &src[r * k..(r + 1) * k];
        let out_row = &mut dst[r * nb..(r + 1) * nb];
        for b in 0..nb {
            let s = &row[b * GROUP_SIZE..(b + 1) * GROUP_SIZE];
            let mut max_abs = 0.0f32;
            for &v in s {
                let a = v.abs();
                if a > max_abs {
                    max_abs = a;
                }
            }
            if max_abs <= 1e-10 {
                out_row[b] = ActQ8Block::default();
            } else {
                let scale = max_abs / 127.0;
                let inv = 127.0 / max_abs;
                let mut qs = [0i8; 32];
                for j in 0..GROUP_SIZE {
                    qs[j] = (s[j] * inv).round().clamp(-127.0, 127.0) as i8;
                }
                out_row[b] = ActQ8Block { qs, scale };
            }
        }
    }
}

// =========================================================================
// Inner 32-element block dot products (`i8 x i8 -> i32`)
// =========================================================================

#[inline(always)]
fn dot_i8x32_scalar(w: &[i8; 32], a: &[i8; 32]) -> i32 {
    let mut sum = 0i32;
    for j in 0..32 {
        sum += (w[j] as i32) * (a[j] as i32);
    }
    sum
}

#[inline(always)]
fn unpack_q4_block_scalar(blk: &[u8]) -> (f32, [i8; 32]) {
    let scale = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
    let mut w = [0i8; 32];
    for j in 0..16 {
        let byte = blk[2 + j];
        w[j] = ((byte & 0x0F) as i8) - 8;
        w[j + 16] = ((byte >> 4) as i8) - 8;
    }
    (scale, w)
}

#[cfg(target_arch = "aarch64")]
#[repr(C, align(16))]
#[derive(Copy, Clone)]
struct ActI8mmPairBlock {
    c: [std::arch::aarch64::int8x16_t; 4],
    sc: std::arch::aarch64::float32x4_t, // [t0.scale, t1.scale, t0.scale, t1.scale]
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm")]
unsafe fn pack_activations_i8mm(act_q8: &[ActQ8Block], m: usize, nb: usize) -> Vec<ActI8mmPairBlock> {
    use std::arch::aarch64::*;
    let num_pairs = (m + 1) / 2;
    let mut pairs: Vec<ActI8mmPairBlock> = Vec::with_capacity(num_pairs * nb);
    pairs.set_len(num_pairs * nb);
    let zero8 = vdup_n_s8(0);

    for p in 0..num_pairs {
        let r0 = p * 2;
        let r1 = r0 + 1;
        let has_r1 = r1 < m;
        let a0 = act_q8.as_ptr().add(r0 * nb);
        let a1 = if has_r1 { act_q8.as_ptr().add(r1 * nb) } else { a0 };
        let dst = pairs.as_mut_ptr().add(p * nb);

        for b in 0..nb {
            let p0 = &*a0.add(b);
            let q0 = p0.qs.as_ptr();
            let (c0, c1, c2, c3, s1) = if has_r1 {
                let p1 = &*a1.add(b);
                let q1 = p1.qs.as_ptr();
                (
                    vcombine_s8(vld1_s8(q0), vld1_s8(q1)),
                    vcombine_s8(vld1_s8(q0.add(8)), vld1_s8(q1.add(8))),
                    vcombine_s8(vld1_s8(q0.add(16)), vld1_s8(q1.add(16))),
                    vcombine_s8(vld1_s8(q0.add(24)), vld1_s8(q1.add(24))),
                    p1.scale,
                )
            } else {
                (
                    vcombine_s8(vld1_s8(q0), zero8),
                    vcombine_s8(vld1_s8(q0.add(8)), zero8),
                    vcombine_s8(vld1_s8(q0.add(16)), zero8),
                    vcombine_s8(vld1_s8(q0.add(24)), zero8),
                    0.0f32,
                )
            };
            let sc_arr = [p0.scale, s1, p0.scale, s1];
            *dst.add(b) = ActI8mmPairBlock {
                c: [c0, c1, c2, c3],
                sc: vld1q_f32(sc_arr.as_ptr()),
            };
        }
    }
    pairs
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm")]
#[inline]
unsafe fn smmla_s32(
    mut acc: std::arch::aarch64::int32x4_t,
    a: std::arch::aarch64::int8x16_t,
    b: std::arch::aarch64::int8x16_t,
) -> std::arch::aarch64::int32x4_t {
    core::arch::asm!(
        "smmla {acc:v}.4s, {a:v}.16b, {b:v}.16b",
        acc = inout(vreg) acc,
        a = in(vreg) a,
        b = in(vreg) b,
        options(pure, nomem, nostack),
    );
    acc
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm")]
#[inline]
unsafe fn i8mm_sweep_2rows(
    w_c: &[[std::arch::aarch64::int8x16_t; 4]],
    w_sc: &[std::arch::aarch64::float32x4_t],
    act_pairs: &[ActI8mmPairBlock],
    out_ptr: *mut f32,
    m: usize,
    row: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let num_pairs = (m + 1) / 2;
    let mut p = 0usize;

    // 2 weight rows x 4 token pairs (8 tokens = 16 outputs per block iteration)
    while p + 4 <= num_pairs {
        let a0 = act_pairs.as_ptr().add(p * nb);
        let a1 = act_pairs.as_ptr().add((p + 1) * nb);
        let a2 = act_pairs.as_ptr().add((p + 2) * nb);
        let a3 = act_pairs.as_ptr().add((p + 3) * nb);
        let mut acc0 = vdupq_n_f32(0.0);
        let mut acc1 = vdupq_n_f32(0.0);
        let mut acc2 = vdupq_n_f32(0.0);
        let mut acc3 = vdupq_n_f32(0.0);
        let z = vdupq_n_s32(0);

        for b in 0..nb {
            let wc = *w_c.get_unchecked(b);
            let wsc = *w_sc.get_unchecked(b);
            let b0 = &*a0.add(b);
            let b1 = &*a1.add(b);
            let b2 = &*a2.add(b);
            let b3 = &*a3.add(b);

            let mut d0 = smmla_s32(z, wc[0], b0.c[0]);
            let mut d1 = smmla_s32(z, wc[0], b1.c[0]);
            let mut d2 = smmla_s32(z, wc[0], b2.c[0]);
            let mut d3 = smmla_s32(z, wc[0], b3.c[0]);

            d0 = smmla_s32(d0, wc[1], b0.c[1]);
            d1 = smmla_s32(d1, wc[1], b1.c[1]);
            d2 = smmla_s32(d2, wc[1], b2.c[1]);
            d3 = smmla_s32(d3, wc[1], b3.c[1]);

            d0 = smmla_s32(d0, wc[2], b0.c[2]);
            d1 = smmla_s32(d1, wc[2], b1.c[2]);
            d2 = smmla_s32(d2, wc[2], b2.c[2]);
            d3 = smmla_s32(d3, wc[2], b3.c[2]);

            d0 = smmla_s32(d0, wc[3], b0.c[3]);
            d1 = smmla_s32(d1, wc[3], b1.c[3]);
            d2 = smmla_s32(d2, wc[3], b2.c[3]);
            d3 = smmla_s32(d3, wc[3], b3.c[3]);

            acc0 = vfmaq_f32(acc0, vcvtq_f32_s32(d0), vmulq_f32(wsc, b0.sc));
            acc1 = vfmaq_f32(acc1, vcvtq_f32_s32(d1), vmulq_f32(wsc, b1.sc));
            acc2 = vfmaq_f32(acc2, vcvtq_f32_s32(d2), vmulq_f32(wsc, b2.sc));
            acc3 = vfmaq_f32(acc3, vcvtq_f32_s32(d3), vmulq_f32(wsc, b3.sc));
        }

        let accs = [acc0, acc1, acc2, acc3];
        for k in 0..4 {
            let t0 = (p + k) * 2;
            let t1 = t0 + 1;
            let v = accs[k];
            *out_ptr.add(t0 * n_total + row) = vgetq_lane_f32(v, 0);
            *out_ptr.add(t0 * n_total + row + 1) = vgetq_lane_f32(v, 2);
            if t1 < m {
                *out_ptr.add(t1 * n_total + row) = vgetq_lane_f32(v, 1);
                *out_ptr.add(t1 * n_total + row + 1) = vgetq_lane_f32(v, 3);
            }
        }
        p += 4;
    }

    // Remaining token pairs (1 pair at a time)
    while p < num_pairs {
        let a0 = act_pairs.as_ptr().add(p * nb);
        let mut acc0 = vdupq_n_f32(0.0);
        let z = vdupq_n_s32(0);
        for b in 0..nb {
            let wc = *w_c.get_unchecked(b);
            let wsc = *w_sc.get_unchecked(b);
            let b0 = &*a0.add(b);
            let mut d0 = smmla_s32(z, wc[0], b0.c[0]);
            d0 = smmla_s32(d0, wc[1], b0.c[1]);
            d0 = smmla_s32(d0, wc[2], b0.c[2]);
            d0 = smmla_s32(d0, wc[3], b0.c[3]);
            acc0 = vfmaq_f32(acc0, vcvtq_f32_s32(d0), vmulq_f32(wsc, b0.sc));
        }
        let t0 = p * 2;
        let t1 = t0 + 1;
        *out_ptr.add(t0 * n_total + row) = vgetq_lane_f32(acc0, 0);
        *out_ptr.add(t0 * n_total + row + 1) = vgetq_lane_f32(acc0, 2);
        if t1 < m {
            *out_ptr.add(t1 * n_total + row) = vgetq_lane_f32(acc0, 1);
            *out_ptr.add(t1 * n_total + row + 1) = vgetq_lane_f32(acc0, 3);
        }
        p += 1;
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm,dotprod")]
unsafe fn gemm_q4_q8_row_chunk_aarch64_i8mm(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    act_pairs: &[ActI8mmPairBlock],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let row_bytes = nb * Q4_0_BLOCK_BYTES;
    let mask_lo = vdupq_n_u8(0x0F);
    let bias8 = vdupq_n_s8(8);

    let mut w_c: Vec<[int8x16_t; 4]> = Vec::with_capacity(nb);
    let mut w_sc: Vec<float32x4_t> = Vec::with_capacity(nb);
    w_c.set_len(nb);
    w_sc.set_len(nb);

    let mut row = n_start;
    while row + 2 <= n_end {
        let w_row0 = w_bytes.as_ptr().add(row * row_bytes);
        let w_row1 = w_bytes.as_ptr().add((row + 1) * row_bytes);
        for b in 0..nb {
            let blk0 = w_row0.add(b * Q4_0_BLOCK_BYTES);
            let blk1 = w_row1.add(b * Q4_0_BLOCK_BYTES);
            let s0 = f16_to_f32(u16::from_le_bytes([*blk0, *blk0.add(1)]));
            let s1 = f16_to_f32(u16::from_le_bytes([*blk1, *blk1.add(1)]));
            let sc_arr = [s0, s0, s1, s1];
            *w_sc.get_unchecked_mut(b) = vld1q_f32(sc_arr.as_ptr());

            let p0 = vld1q_u8(blk0.add(2));
            let w0_lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p0, mask_lo)), bias8);
            let w0_hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p0, 4)), bias8);

            let p1 = vld1q_u8(blk1.add(2));
            let w1_lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p1, mask_lo)), bias8);
            let w1_hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p1, 4)), bias8);

            *w_c.get_unchecked_mut(b) = [
                vcombine_s8(vget_low_s8(w0_lo), vget_low_s8(w1_lo)),
                vcombine_s8(vget_high_s8(w0_lo), vget_high_s8(w1_lo)),
                vcombine_s8(vget_low_s8(w0_hi), vget_low_s8(w1_hi)),
                vcombine_s8(vget_high_s8(w0_hi), vget_high_s8(w1_hi)),
            ];
        }
        i8mm_sweep_2rows(&w_c, &w_sc, act_pairs, out_ptr, m, row, n_total, nb);
        row += 2;
    }
    if row < n_end {
        gemm_q4_q8_row_chunk_aarch64_dotprod(w_bytes, act_q8, out_ptr, m, row, n_end, n_total, nb);
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "i8mm,dotprod")]
unsafe fn gemm_q8_q8_row_chunk_aarch64_i8mm(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    act_pairs: &[ActI8mmPairBlock],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let row_bytes = nb * Q8_0_BLOCK_BYTES;

    let mut w_c: Vec<[int8x16_t; 4]> = Vec::with_capacity(nb);
    let mut w_sc: Vec<float32x4_t> = Vec::with_capacity(nb);
    w_c.set_len(nb);
    w_sc.set_len(nb);

    let mut row = n_start;
    while row + 2 <= n_end {
        let w_row0 = w_bytes.as_ptr().add(row * row_bytes);
        let w_row1 = w_bytes.as_ptr().add((row + 1) * row_bytes);
        for b in 0..nb {
            let blk0 = w_row0.add(b * Q8_0_BLOCK_BYTES);
            let blk1 = w_row1.add(b * Q8_0_BLOCK_BYTES);
            let s0 = f16_to_f32(u16::from_le_bytes([*blk0, *blk0.add(1)]));
            let s1 = f16_to_f32(u16::from_le_bytes([*blk1, *blk1.add(1)]));
            let sc_arr = [s0, s0, s1, s1];
            *w_sc.get_unchecked_mut(b) = vld1q_f32(sc_arr.as_ptr());

            let q0 = blk0.add(2) as *const i8;
            let q1 = blk1.add(2) as *const i8;
            *w_c.get_unchecked_mut(b) = [
                vcombine_s8(vld1_s8(q0), vld1_s8(q1)),
                vcombine_s8(vld1_s8(q0.add(8)), vld1_s8(q1.add(8))),
                vcombine_s8(vld1_s8(q0.add(16)), vld1_s8(q1.add(16))),
                vcombine_s8(vld1_s8(q0.add(24)), vld1_s8(q1.add(24))),
            ];
        }
        i8mm_sweep_2rows(&w_c, &w_sc, act_pairs, out_ptr, m, row, n_total, nb);
        row += 2;
    }
    if row < n_end {
        gemm_q8_q8_row_chunk_aarch64_dotprod(w_bytes, act_q8, out_ptr, m, row, n_end, n_total, nb);
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
unsafe fn gemm_q4_q8_row_chunk_aarch64_dotprod(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let row_bytes = nb * Q4_0_BLOCK_BYTES;
    let mask_lo = vdupq_n_u8(0x0F);
    let bias8 = vdupq_n_s8(8);

    // Unpack each weight row ONCE into L1-resident scratch buffers, then sweep all `m` tokens in 4-wide SIMD tiles!
    let mut w_lo_buf: Vec<int8x16_t> = Vec::with_capacity(nb);
    let mut w_hi_buf: Vec<int8x16_t> = Vec::with_capacity(nb);
    let mut w_sc_buf: Vec<f32> = Vec::with_capacity(nb);
    w_lo_buf.set_len(nb);
    w_hi_buf.set_len(nb);
    w_sc_buf.set_len(nb);

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q4_0_BLOCK_BYTES);
            *w_sc_buf.get_unchecked_mut(b) = f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)]));
            let packed = vld1q_u8(blk.add(2));
            *w_lo_buf.get_unchecked_mut(b) =
                vsubq_s8(vreinterpretq_s8_u8(vandq_u8(packed, mask_lo)), bias8);
            *w_hi_buf.get_unchecked_mut(b) =
                vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(packed, 4)), bias8);
        }

        let mut r0 = 0usize;
        while r0 + 4 <= m {
            let a0 = act_q8.as_ptr().add(r0 * nb);
            let a1 = act_q8.as_ptr().add((r0 + 1) * nb);
            let a2 = act_q8.as_ptr().add((r0 + 2) * nb);
            let a3 = act_q8.as_ptr().add((r0 + 3) * nb);
            let mut acc_v = vdupq_n_f32(0.0);
            let z = vdupq_n_s32(0);

            for b in 0..nb {
                let w_lo = *w_lo_buf.get_unchecked(b);
                let w_hi = *w_hi_buf.get_unchecked(b);
                let w_sc = *w_sc_buf.get_unchecked(b);

                let p0 = &*a0.add(b);
                let p1 = &*a1.add(b);
                let p2 = &*a2.add(b);
                let p3 = &*a3.add(b);

                let d0 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p0.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p0.qs.as_ptr().add(16)),
                );
                let d1 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p1.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p1.qs.as_ptr().add(16)),
                );
                let d2 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p2.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p2.qs.as_ptr().add(16)),
                );
                let d3 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p3.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p3.qs.as_ptr().add(16)),
                );

                // Vectorized horizontal sum of all 4 token dot products in 3 instructions (zero addv stalls)
                let s01 = vpaddq_s32(d0, d1);
                let s23 = vpaddq_s32(d2, d3);
                let sums_i32 = vpaddq_s32(s01, s23);
                let sums_f32 = vcvtq_f32_s32(sums_i32);

                let sc_arr = [p0.scale, p1.scale, p2.scale, p3.scale];
                let act_sc = vld1q_f32(sc_arr.as_ptr());
                acc_v = vfmaq_f32(acc_v, sums_f32, vmulq_n_f32(act_sc, w_sc));
            }
            *out_ptr.add(r0 * n_total + row) = vgetq_lane_f32(acc_v, 0);
            *out_ptr.add((r0 + 1) * n_total + row) = vgetq_lane_f32(acc_v, 1);
            *out_ptr.add((r0 + 2) * n_total + row) = vgetq_lane_f32(acc_v, 2);
            *out_ptr.add((r0 + 3) * n_total + row) = vgetq_lane_f32(acc_v, 3);
            r0 += 4;
        }
        while r0 < m {
            let a0 = act_q8.as_ptr().add(r0 * nb);
            let mut acc0 = 0.0f32;
            let z = vdupq_n_s32(0);
            for b in 0..nb {
                let w_lo = *w_lo_buf.get_unchecked(b);
                let w_hi = *w_hi_buf.get_unchecked(b);
                let w_sc = *w_sc_buf.get_unchecked(b);
                let p0 = &*a0.add(b);
                let d0 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p0.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p0.qs.as_ptr().add(16)),
                );
                acc0 += (vaddvq_s32(d0) as f32) * (w_sc * p0.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc0;
            r0 += 1;
        }
    }
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
unsafe fn gemm_q8_q8_row_chunk_aarch64_dotprod(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let row_bytes = nb * Q8_0_BLOCK_BYTES;

    let mut w_lo_buf: Vec<int8x16_t> = Vec::with_capacity(nb);
    let mut w_hi_buf: Vec<int8x16_t> = Vec::with_capacity(nb);
    let mut w_sc_buf: Vec<f32> = Vec::with_capacity(nb);
    w_lo_buf.set_len(nb);
    w_hi_buf.set_len(nb);
    w_sc_buf.set_len(nb);

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q8_0_BLOCK_BYTES);
            *w_sc_buf.get_unchecked_mut(b) = f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)]));
            *w_lo_buf.get_unchecked_mut(b) = vld1q_s8(blk.add(2) as *const i8);
            *w_hi_buf.get_unchecked_mut(b) = vld1q_s8(blk.add(18) as *const i8);
        }

        let mut r0 = 0usize;
        while r0 + 4 <= m {
            let a0 = act_q8.as_ptr().add(r0 * nb);
            let a1 = act_q8.as_ptr().add((r0 + 1) * nb);
            let a2 = act_q8.as_ptr().add((r0 + 2) * nb);
            let a3 = act_q8.as_ptr().add((r0 + 3) * nb);
            let mut acc_v = vdupq_n_f32(0.0);
            let z = vdupq_n_s32(0);

            for b in 0..nb {
                let w_lo = *w_lo_buf.get_unchecked(b);
                let w_hi = *w_hi_buf.get_unchecked(b);
                let w_sc = *w_sc_buf.get_unchecked(b);

                let p0 = &*a0.add(b);
                let p1 = &*a1.add(b);
                let p2 = &*a2.add(b);
                let p3 = &*a3.add(b);

                let d0 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p0.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p0.qs.as_ptr().add(16)),
                );
                let d1 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p1.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p1.qs.as_ptr().add(16)),
                );
                let d2 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p2.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p2.qs.as_ptr().add(16)),
                );
                let d3 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p3.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p3.qs.as_ptr().add(16)),
                );

                let s01 = vpaddq_s32(d0, d1);
                let s23 = vpaddq_s32(d2, d3);
                let sums_i32 = vpaddq_s32(s01, s23);
                let sums_f32 = vcvtq_f32_s32(sums_i32);

                let sc_arr = [p0.scale, p1.scale, p2.scale, p3.scale];
                let act_sc = vld1q_f32(sc_arr.as_ptr());
                acc_v = vfmaq_f32(acc_v, sums_f32, vmulq_n_f32(act_sc, w_sc));
            }
            *out_ptr.add(r0 * n_total + row) = vgetq_lane_f32(acc_v, 0);
            *out_ptr.add((r0 + 1) * n_total + row) = vgetq_lane_f32(acc_v, 1);
            *out_ptr.add((r0 + 2) * n_total + row) = vgetq_lane_f32(acc_v, 2);
            *out_ptr.add((r0 + 3) * n_total + row) = vgetq_lane_f32(acc_v, 3);
            r0 += 4;
        }
        while r0 < m {
            let a0 = act_q8.as_ptr().add(r0 * nb);
            let mut acc0 = 0.0f32;
            let z = vdupq_n_s32(0);
            for b in 0..nb {
                let w_lo = *w_lo_buf.get_unchecked(b);
                let w_hi = *w_hi_buf.get_unchecked(b);
                let w_sc = *w_sc_buf.get_unchecked(b);
                let p0 = &*a0.add(b);
                let d0 = vdotq_s32(
                    vdotq_s32(z, w_lo, vld1q_s8(p0.qs.as_ptr())),
                    w_hi,
                    vld1q_s8(p0.qs.as_ptr().add(16)),
                );
                acc0 += (vaddvq_s32(d0) as f32) * (w_sc * p0.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc0;
            r0 += 1;
        }
    }
}

#[cfg(target_arch = "aarch64")]
#[inline(always)]
unsafe fn neon_dot_i8x16(a: std::arch::aarch64::int8x16_t, b: std::arch::aarch64::int8x16_t) -> i32 {
    use std::arch::aarch64::*;
    let p0 = vmull_s8(vget_low_s8(a), vget_low_s8(b));
    let p1 = vmull_s8(vget_high_s8(a), vget_high_s8(b));
    vaddvq_s32(vaddq_s32(vpaddlq_s16(p0), vpaddlq_s16(p1)))
}

#[cfg(target_arch = "aarch64")]
unsafe fn gemm_q4_q8_row_chunk_aarch64_neon(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let row_bytes = nb * Q4_0_BLOCK_BYTES;
    let mask_lo = vdupq_n_u8(0x0F);
    let bias8 = vdupq_n_s8(8);

    for row in n_start..n_end {
        let w_row = &w_bytes[row * row_bytes..(row + 1) * row_bytes];
        for r0 in 0..m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let mut acc = 0.0f32;
            for b in 0..nb {
                let blk = w_row.as_ptr().add(b * Q4_0_BLOCK_BYTES);
                let w_scale = f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)]));
                let packed = vld1q_u8(blk.add(2));
                let w_lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(packed, mask_lo)), bias8);
                let w_hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(packed, 4)), bias8);
                let p0 = a0.get_unchecked(b);
                let d = neon_dot_i8x16(w_lo, vld1q_s8(p0.qs.as_ptr()))
                    + neon_dot_i8x16(w_hi, vld1q_s8(p0.qs.as_ptr().add(16)));
                acc += (d as f32) * (w_scale * p0.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc;
        }
    }
}

#[cfg(target_arch = "aarch64")]
unsafe fn gemm_q8_q8_row_chunk_aarch64_neon(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::aarch64::*;
    let row_bytes = nb * Q8_0_BLOCK_BYTES;
    for row in n_start..n_end {
        let w_row = &w_bytes[row * row_bytes..(row + 1) * row_bytes];
        for r0 in 0..m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let mut acc = 0.0f32;
            for b in 0..nb {
                let blk = w_row.as_ptr().add(b * Q8_0_BLOCK_BYTES);
                let w_scale = f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)]));
                let w_lo = vld1q_s8(blk.add(2) as *const i8);
                let w_hi = vld1q_s8(blk.add(18) as *const i8);
                let p0 = a0.get_unchecked(b);
                let d = neon_dot_i8x16(w_lo, vld1q_s8(p0.qs.as_ptr()))
                    + neon_dot_i8x16(w_hi, vld1q_s8(p0.qs.as_ptr().add(16)));
                acc += (d as f32) * (w_scale * p0.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc;
        }
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
unsafe fn avx2_dot_i8x32(
    w: std::arch::x86_64::__m256i,
    a: std::arch::x86_64::__m256i,
    ones16: std::arch::x86_64::__m256i,
) -> i32 {
    use std::arch::x86_64::*;
    // `|w| * sign(a, w)` via `maddubs_epi16(abs(w), sign(a, w))`
    let aw = _mm256_sign_epi8(w, w);
    let sa = _mm256_sign_epi8(a, w);
    let p16 = _mm256_maddubs_epi16(aw, sa);
    let p32 = _mm256_madd_epi16(p16, ones16);
    let lo = _mm256_castsi256_si128(p32);
    let hi = _mm256_extracti128_si256(p32, 1);
    let sum4 = _mm_add_epi32(lo, hi);
    let sum2 = _mm_add_epi32(sum4, _mm_srli_si128(sum4, 8));
    let sum1 = _mm_add_epi32(sum2, _mm_srli_si128(sum2, 4));
    _mm_cvtsi128_si32(sum1)
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
unsafe fn gemm_q4_q8_row_chunk_x86_avx2(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::x86_64::*;
    let row_bytes = nb * Q4_0_BLOCK_BYTES;
    let mask_lo = _mm_set1_epi8(0x0F);
    let bias8 = _mm256_set1_epi8(8);
    let ones16 = _mm256_set1_epi16(1);

    let mut w_v_buf: Vec<__m256i> = Vec::with_capacity(nb);
    let mut w_sc_buf: Vec<f32> = Vec::with_capacity(nb);
    w_v_buf.set_len(nb);
    w_sc_buf.set_len(nb);

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q4_0_BLOCK_BYTES);
            *w_sc_buf.get_unchecked_mut(b) = f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)]));
            let packed = _mm_loadu_si128(blk.add(2) as *const __m128i);
            let lo = _mm_and_si128(packed, mask_lo);
            let hi = _mm_and_si128(_mm_srli_epi16(packed, 4), mask_lo);
            *w_v_buf.get_unchecked_mut(b) = _mm256_sub_epi8(_mm256_set_m128i(hi, lo), bias8);
        }

        let mut r0 = 0usize;
        while r0 + 4 <= m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let a1 = &act_q8[(r0 + 1) * nb..(r0 + 2) * nb];
            let a2 = &act_q8[(r0 + 2) * nb..(r0 + 3) * nb];
            let a3 = &act_q8[(r0 + 3) * nb..(r0 + 4) * nb];
            let mut acc0 = 0.0f32;
            let mut acc1 = 0.0f32;
            let mut acc2 = 0.0f32;
            let mut acc3 = 0.0f32;
            for b in 0..nb {
                let wv = *w_v_buf.get_unchecked(b);
                let w_scale = *w_sc_buf.get_unchecked(b);

                let p0 = a0.get_unchecked(b);
                let d0 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i), ones16);
                acc0 += (d0 as f32) * (w_scale * p0.scale);

                let p1 = a1.get_unchecked(b);
                let d1 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p1.qs.as_ptr() as *const __m256i), ones16);
                acc1 += (d1 as f32) * (w_scale * p1.scale);

                let p2 = a2.get_unchecked(b);
                let d2 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p2.qs.as_ptr() as *const __m256i), ones16);
                acc2 += (d2 as f32) * (w_scale * p2.scale);

                let p3 = a3.get_unchecked(b);
                let d3 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p3.qs.as_ptr() as *const __m256i), ones16);
                acc3 += (d3 as f32) * (w_scale * p3.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc0;
            *out_ptr.add((r0 + 1) * n_total + row) = acc1;
            *out_ptr.add((r0 + 2) * n_total + row) = acc2;
            *out_ptr.add((r0 + 3) * n_total + row) = acc3;
            r0 += 4;
        }
        while r0 < m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let mut acc0 = 0.0f32;
            for b in 0..nb {
                let wv = *w_v_buf.get_unchecked(b);
                let w_scale = *w_sc_buf.get_unchecked(b);
                let p0 = a0.get_unchecked(b);
                let d0 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i), ones16);
                acc0 += (d0 as f32) * (w_scale * p0.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc0;
            r0 += 1;
        }
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
unsafe fn gemm_q8_q8_row_chunk_x86_avx2(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    use std::arch::x86_64::*;
    let row_bytes = nb * Q8_0_BLOCK_BYTES;
    let ones16 = _mm256_set1_epi16(1);

    let mut w_v_buf: Vec<__m256i> = Vec::with_capacity(nb);
    let mut w_sc_buf: Vec<f32> = Vec::with_capacity(nb);
    w_v_buf.set_len(nb);
    w_sc_buf.set_len(nb);

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q8_0_BLOCK_BYTES);
            *w_sc_buf.get_unchecked_mut(b) = f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)]));
            *w_v_buf.get_unchecked_mut(b) = _mm256_loadu_si256(blk.add(2) as *const __m256i);
        }

        let mut r0 = 0usize;
        while r0 + 4 <= m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let a1 = &act_q8[(r0 + 1) * nb..(r0 + 2) * nb];
            let a2 = &act_q8[(r0 + 2) * nb..(r0 + 3) * nb];
            let a3 = &act_q8[(r0 + 3) * nb..(r0 + 4) * nb];
            let mut acc0 = 0.0f32;
            let mut acc1 = 0.0f32;
            let mut acc2 = 0.0f32;
            let mut acc3 = 0.0f32;
            for b in 0..nb {
                let wv = *w_v_buf.get_unchecked(b);
                let w_scale = *w_sc_buf.get_unchecked(b);

                let p0 = a0.get_unchecked(b);
                let d0 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i), ones16);
                acc0 += (d0 as f32) * (w_scale * p0.scale);

                let p1 = a1.get_unchecked(b);
                let d1 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p1.qs.as_ptr() as *const __m256i), ones16);
                acc1 += (d1 as f32) * (w_scale * p1.scale);

                let p2 = a2.get_unchecked(b);
                let d2 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p2.qs.as_ptr() as *const __m256i), ones16);
                acc2 += (d2 as f32) * (w_scale * p2.scale);

                let p3 = a3.get_unchecked(b);
                let d3 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p3.qs.as_ptr() as *const __m256i), ones16);
                acc3 += (d3 as f32) * (w_scale * p3.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc0;
            *out_ptr.add((r0 + 1) * n_total + row) = acc1;
            *out_ptr.add((r0 + 2) * n_total + row) = acc2;
            *out_ptr.add((r0 + 3) * n_total + row) = acc3;
            r0 += 4;
        }
        while r0 < m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let mut acc0 = 0.0f32;
            for b in 0..nb {
                let wv = *w_v_buf.get_unchecked(b);
                let w_scale = *w_sc_buf.get_unchecked(b);
                let p0 = a0.get_unchecked(b);
                let d0 = avx2_dot_i8x32(wv, _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i), ones16);
                acc0 += (d0 as f32) * (w_scale * p0.scale);
            }
            *out_ptr.add(r0 * n_total + row) = acc0;
            r0 += 1;
        }
    }
}

#[allow(dead_code)]
fn gemm_q4_q8_row_chunk_scalar(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    let row_bytes = nb * Q4_0_BLOCK_BYTES;
    for row in n_start..n_end {
        let w_row = &w_bytes[row * row_bytes..(row + 1) * row_bytes];
        for r0 in 0..m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let mut acc = 0.0f32;
            for b in 0..nb {
                let (w_scale, wq) = unpack_q4_block_scalar(&w_row[b * Q4_0_BLOCK_BYTES..(b + 1) * Q4_0_BLOCK_BYTES]);
                let d = dot_i8x32_scalar(&wq, &a0[b].qs);
                acc += (d as f32) * (w_scale * a0[b].scale);
            }
            unsafe { *out_ptr.add(r0 * n_total + row) = acc; }
        }
    }
}

#[allow(dead_code)]
fn gemm_q8_q8_row_chunk_scalar(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
) {
    let row_bytes = nb * Q8_0_BLOCK_BYTES;
    for row in n_start..n_end {
        let w_row = &w_bytes[row * row_bytes..(row + 1) * row_bytes];
        for r0 in 0..m {
            let a0 = &act_q8[r0 * nb..(r0 + 1) * nb];
            let mut acc = 0.0f32;
            for b in 0..nb {
                let blk = &w_row[b * Q8_0_BLOCK_BYTES..(b + 1) * Q8_0_BLOCK_BYTES];
                let w_scale = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
                let mut wq = [0i8; 32];
                for j in 0..32 {
                    wq[j] = blk[2 + j] as i8;
                }
                let d = dot_i8x32_scalar(&wq, &a0[b].qs);
                acc += (d as f32) * (w_scale * a0[b].scale);
            }
            unsafe { *out_ptr.add(r0 * n_total + row) = acc; }
        }
    }
}

/// Parallel batched GEMM: `out[m, n] = act_q8[m, k] * w_q4[n, k]^T`.
pub fn gemm_q4_q8(w_bytes: &[u8], act_q8: &[ActQ8Block], out: &mut [f32], m: usize, n: usize, k: usize) {
    let nb = k / GROUP_SIZE;
    debug_assert_eq!(out.len(), m * n);
    debug_assert_eq!(w_bytes.len(), n * nb * Q4_0_BLOCK_BYTES);
    let out_addr = out.as_mut_ptr() as usize;

    #[cfg(target_arch = "aarch64")]
    let has_i8mm = std::arch::is_aarch64_feature_detected!("i8mm");
    #[cfg(target_arch = "aarch64")]
    let has_dotprod = std::arch::is_aarch64_feature_detected!("dotprod");
    #[cfg(target_arch = "aarch64")]
    let act_pairs: Vec<ActI8mmPairBlock> = if has_i8mm && m >= 2 {
        unsafe { pack_activations_i8mm(act_q8, m, nb) }
    } else {
        Vec::new()
    };
    #[cfg(target_arch = "x86_64")]
    let has_avx2 = std::arch::is_x86_feature_detected!("avx2");

    global_pool().parallel_range(n, |n_start, n_end| {
        let out_ptr = out_addr as *mut f32;
        #[cfg(target_arch = "aarch64")]
        unsafe {
            if has_i8mm && m >= 2 {
                gemm_q4_q8_row_chunk_aarch64_i8mm(w_bytes, act_q8, &act_pairs, out_ptr, m, n_start, n_end, n, nb);
            } else if has_dotprod {
                gemm_q4_q8_row_chunk_aarch64_dotprod(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
            } else {
                gemm_q4_q8_row_chunk_aarch64_neon(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
            }
        }
        #[cfg(target_arch = "x86_64")]
        {
            if has_avx2 {
                unsafe {
                    gemm_q4_q8_row_chunk_x86_avx2(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
                }
            } else {
                gemm_q4_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
            }
        }
        #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
        {
            gemm_q4_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
        }
    });
}

/// Parallel batched GEMM: `out[m, n] = act_q8[m, k] * w_q8[n, k]^T` (used for tied `lm_head`).
pub fn gemm_q8_q8(w_bytes: &[u8], act_q8: &[ActQ8Block], out: &mut [f32], m: usize, n: usize, k: usize) {
    let nb = k / GROUP_SIZE;
    debug_assert_eq!(out.len(), m * n);
    debug_assert_eq!(w_bytes.len(), n * nb * Q8_0_BLOCK_BYTES);
    let out_addr = out.as_mut_ptr() as usize;

    #[cfg(target_arch = "aarch64")]
    let has_i8mm = std::arch::is_aarch64_feature_detected!("i8mm");
    #[cfg(target_arch = "aarch64")]
    let has_dotprod = std::arch::is_aarch64_feature_detected!("dotprod");
    #[cfg(target_arch = "aarch64")]
    let act_pairs: Vec<ActI8mmPairBlock> = if has_i8mm && m >= 2 {
        unsafe { pack_activations_i8mm(act_q8, m, nb) }
    } else {
        Vec::new()
    };
    #[cfg(target_arch = "x86_64")]
    let has_avx2 = std::arch::is_x86_feature_detected!("avx2");

    global_pool().parallel_range(n, |n_start, n_end| {
        let out_ptr = out_addr as *mut f32;
        #[cfg(target_arch = "aarch64")]
        unsafe {
            if has_i8mm && m >= 2 {
                gemm_q8_q8_row_chunk_aarch64_i8mm(w_bytes, act_q8, &act_pairs, out_ptr, m, n_start, n_end, n, nb);
            } else if has_dotprod {
                gemm_q8_q8_row_chunk_aarch64_dotprod(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
            } else {
                gemm_q8_q8_row_chunk_aarch64_neon(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
            }
        }
        #[cfg(target_arch = "x86_64")]
        {
            if has_avx2 {
                unsafe {
                    gemm_q8_q8_row_chunk_x86_avx2(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
                }
            } else {
                gemm_q8_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
            }
        }
        #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
        {
            gemm_q8_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n, nb);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_gemm_q4_and_q8_match_scalar_odd_and_even_dims() {
        let m = 11usize; // odd M exercises both 4-pair SIMD tile and odd tail padding
        let n = 13usize; // odd N exercises both 2-row i8mm tile and odd trailing row
        let k = 96usize; // 3 blocks of 32
        let nb = k / GROUP_SIZE;

        let mut act = vec![0.0f32; m * k];
        for (i, v) in act.iter_mut().enumerate() {
            *v = (((i * 37 + 11) % 200) as f32 - 100.0) * 0.03;
        }
        let mut act_q8 = Vec::new();
        quantize_activations_q8(&act, m, k, &mut act_q8);

        // Build deterministic Q4_0 weights
        let mut w_q4 = vec![0u8; n * nb * Q4_0_BLOCK_BYTES];
        for row in 0..n {
            for b in 0..nb {
                let off = (row * nb + b) * Q4_0_BLOCK_BYTES;
                // f16 0.125 = 0x3000, 0.25 = 0x3400
                let sc: u16 = if (row + b) % 2 == 0 { 0x3000 } else { 0x3400 };
                w_q4[off..off + 2].copy_from_slice(&sc.to_le_bytes());
                for j in 0..16 {
                    let lo = ((row * 5 + b * 3 + j) % 15) as u8;
                    let hi = ((row * 7 + b * 11 + j * 3) % 15) as u8;
                    w_q4[off + 2 + j] = lo | (hi << 4);
                }
            }
        }
        let mut out_simd = vec![0.0f32; m * n];
        let mut out_ref = vec![0.0f32; m * n];
        gemm_q4_q8(&w_q4, &act_q8, &mut out_simd, m, n, k);
        gemm_q4_q8_row_chunk_scalar(&w_q4, &act_q8, out_ref.as_mut_ptr(), m, 0, n, n, nb);
        for i in 0..out_simd.len() {
            let diff = (out_simd[i] - out_ref[i]).abs();
            assert!(diff < 1e-3, "q4 mismatch at {i}: simd={} ref={} diff={diff}", out_simd[i], out_ref[i]);
        }

        // Build deterministic Q8_0 weights
        let mut w_q8 = vec![0u8; n * nb * Q8_0_BLOCK_BYTES];
        for row in 0..n {
            for b in 0..nb {
                let off = (row * nb + b) * Q8_0_BLOCK_BYTES;
                let sc: u16 = 0x3000;
                w_q8[off..off + 2].copy_from_slice(&sc.to_le_bytes());
                for j in 0..32 {
                    let v = (((row * 13 + b * 7 + j * 5) % 200) as i32 - 100) as i8;
                    w_q8[off + 2 + j] = v as u8;
                }
            }
        }
        let mut out8_simd = vec![0.0f32; m * n];
        let mut out8_ref = vec![0.0f32; m * n];
        gemm_q8_q8(&w_q8, &act_q8, &mut out8_simd, m, n, k);
        gemm_q8_q8_row_chunk_scalar(&w_q8, &act_q8, out8_ref.as_mut_ptr(), m, 0, n, n, nb);
        for i in 0..out8_simd.len() {
            let diff = (out8_simd[i] - out8_ref[i]).abs();
            assert!(diff < 1e-3, "q8 mismatch at {i}: simd={} ref={} diff={diff}", out8_simd[i], out8_ref[i]);
        }
    }
}
