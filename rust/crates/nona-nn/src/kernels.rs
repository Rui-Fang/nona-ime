//! Quantized Q4_0 / Q8_0 SIMD kernels (ARM64 NEON + runtime `i8mm`/`dotprod`, x86_64 AVX2, scalar fallback).

#[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
use std::mem::MaybeUninit;
use std::sync::Mutex;
use crate::pool::global_pool;

pub const GROUP_SIZE: usize = 32;
pub const Q4_0_BLOCK_BYTES: usize = 18; // 2B f16 scale + 16B packed nibbles
pub const Q8_0_BLOCK_BYTES: usize = 34; // 2B f16 scale + 32B int8
#[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
const MAX_STACK_NB: usize = 64; // Covers up to k = 2048 (fits Qwen3-0.6B/small models with half the stack frame)

/// Reusable packed activation buffer for ARM64 `i8mm` GEMMs (zero-sized on non-aarch64 targets).
#[derive(Default)]
pub struct ActPackBuf {
    #[cfg(target_arch = "aarch64")]
    pairs: Vec<ActI8mmPairBlock>,
}

/// Quantized activation block (32 weights): f32 scale + 32 aligned int8 values.
///
/// Invariant: elements of `qs` must lie in `[-127, 127]` (produced by `quantize_row_q8`);
/// `-128` is excluded to avoid AVX2 `_mm256_sign_epi8(-128, -1)` saturation wraparound.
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

/// One tied-embedding logit for a predictor with a cached log normalizer.
pub(crate) fn dot_q8_q8(row: &[u8], act: &[ActQ8Block]) -> f32 {
    assert_eq!(row.len(), act.len() * Q8_0_BLOCK_BYTES);
    let mut sum = 0.0;
    for (w, a) in row.chunks_exact(Q8_0_BLOCK_BYTES).zip(act) {
        let scale = f16_to_f32(u16::from_le_bytes([w[0], w[1]]));
        let mut dot = 0i32;
        for j in 0..GROUP_SIZE {
            dot += w[2 + j] as i8 as i32 * a.qs[j] as i32;
        }
        sum += dot as f32 * (scale * a.scale);
    }
    sum
}

/// Quantize a single f32 row (`row.len() == k`) into `[k/32]` `ActQ8Block`s.
#[inline]
pub fn quantize_row_q8(row: &[f32], out_row: &mut [ActQ8Block]) {
    let nb = out_row.len();
    assert!(
        row.len() >= nb * GROUP_SIZE,
        "quantize_row_q8 row len {} < {}",
        row.len(),
        nb * GROUP_SIZE
    );
    #[cfg(target_arch = "aarch64")]
    unsafe {
        quantize_row_q8_neon(row, out_row);
        return;
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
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

#[cfg(target_arch = "aarch64")]
#[inline]
unsafe fn quantize_row_q8_neon(row: &[f32], out_row: &mut [ActQ8Block]) {
    use std::arch::aarch64::*;
    let nb = out_row.len();
    let v_lo = vdupq_n_f32(-127.0);
    let v_hi = vdupq_n_f32(127.0);
    for b in 0..nb {
        let p = row.as_ptr().add(b * GROUP_SIZE);
        let x0 = vld1q_f32(p);
        let x1 = vld1q_f32(p.add(4));
        let x2 = vld1q_f32(p.add(8));
        let x3 = vld1q_f32(p.add(12));
        let x4 = vld1q_f32(p.add(16));
        let x5 = vld1q_f32(p.add(20));
        let x6 = vld1q_f32(p.add(24));
        let x7 = vld1q_f32(p.add(28));

        let m01 = vmaxq_f32(vabsq_f32(x0), vabsq_f32(x1));
        let m23 = vmaxq_f32(vabsq_f32(x2), vabsq_f32(x3));
        let m45 = vmaxq_f32(vabsq_f32(x4), vabsq_f32(x5));
        let m67 = vmaxq_f32(vabsq_f32(x6), vabsq_f32(x7));
        let max_abs = vmaxvq_f32(vmaxq_f32(vmaxq_f32(m01, m23), vmaxq_f32(m45, m67)));

        if max_abs <= 1e-10 {
            out_row[b] = ActQ8Block::default();
        } else {
            let scale = max_abs / 127.0;
            let v_inv = vdupq_n_f32(127.0 / max_abs);
            let q = |x: float32x4_t| -> int32x4_t {
                vcvtaq_s32_f32(vminq_f32(vmaxq_f32(vmulq_f32(x, v_inv), v_lo), v_hi))
            };
            let s01 = vcombine_s16(vqmovn_s32(q(x0)), vqmovn_s32(q(x1)));
            let s23 = vcombine_s16(vqmovn_s32(q(x2)), vqmovn_s32(q(x3)));
            let s45 = vcombine_s16(vqmovn_s32(q(x4)), vqmovn_s32(q(x5)));
            let s67 = vcombine_s16(vqmovn_s32(q(x6)), vqmovn_s32(q(x7)));
            let b0 = vcombine_s8(vqmovn_s16(s01), vqmovn_s16(s23));
            let b1 = vcombine_s8(vqmovn_s16(s45), vqmovn_s16(s67));
            let mut qs = [0i8; 32];
            vst1q_s8(qs.as_mut_ptr(), b0);
            vst1q_s8(qs.as_mut_ptr().add(16), b1);
            out_row[b] = ActQ8Block { qs, scale };
        }
    }
}

/// Quantize `m` activation rows (`src` is `[m, k]` f32) into `[m, k/32]` `ActQ8Block`s.
pub fn quantize_activations_q8(src: &[f32], m: usize, k: usize, dst: &mut Vec<ActQ8Block>) {
    let nb = k / GROUP_SIZE;
    dst.resize(m * nb, ActQ8Block::default());
    for r in 0..m {
        quantize_row_q8(&src[r * k..(r + 1) * k], &mut dst[r * nb..(r + 1) * nb]);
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
unsafe fn pack_activations_i8mm_into(
    act_q8: &[ActQ8Block],
    m: usize,
    nb: usize,
    pairs: &mut Vec<ActI8mmPairBlock>,
) {
    use std::arch::aarch64::*;
    let num_pairs = (m + 1) / 2;
    let total = num_pairs * nb;
    pairs.clear();
    pairs.reserve(total);
    let zero8 = vdup_n_s8(0);

    for p in 0..num_pairs {
        let r0 = p * 2;
        let r1 = r0 + 1;
        let has_r1 = r1 < m;
        let a0 = act_q8.as_ptr().add(r0 * nb);
        let a1 = if has_r1 { act_q8.as_ptr().add(r1 * nb) } else { a0 };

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
            pairs.push(ActI8mmPairBlock {
                c: [c0, c1, c2, c3],
                sc: vld1q_f32(sc_arr.as_ptr()),
            });
        }
    }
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

    let mut stack_c: [MaybeUninit<[int8x16_t; 4]>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_sc: [MaybeUninit<float32x4_t>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut heap_c: Vec<MaybeUninit<[int8x16_t; 4]>> = Vec::new();
    let mut heap_sc: Vec<MaybeUninit<float32x4_t>> = Vec::new();
    let (w_c, w_sc): (&mut [MaybeUninit<[int8x16_t; 4]>], &mut [MaybeUninit<float32x4_t>]) =
        if nb <= MAX_STACK_NB {
            (&mut stack_c[..nb], &mut stack_sc[..nb])
        } else {
            heap_c.resize_with(nb, MaybeUninit::uninit);
            heap_sc.resize_with(nb, MaybeUninit::uninit);
            (&mut heap_c[..nb], &mut heap_sc[..nb])
        };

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
            w_sc.get_unchecked_mut(b).write(vld1q_f32(sc_arr.as_ptr()));

            let p0 = vld1q_u8(blk0.add(2));
            let w0_lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p0, mask_lo)), bias8);
            let w0_hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p0, 4)), bias8);

            let p1 = vld1q_u8(blk1.add(2));
            let w1_lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p1, mask_lo)), bias8);
            let w1_hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p1, 4)), bias8);

            w_c.get_unchecked_mut(b).write([
                vcombine_s8(vget_low_s8(w0_lo), vget_low_s8(w1_lo)),
                vcombine_s8(vget_high_s8(w0_lo), vget_high_s8(w1_lo)),
                vcombine_s8(vget_low_s8(w0_hi), vget_low_s8(w1_hi)),
                vcombine_s8(vget_high_s8(w0_hi), vget_high_s8(w1_hi)),
            ]);
        }
        let w_c_init = std::slice::from_raw_parts(w_c.as_ptr() as *const [int8x16_t; 4], nb);
        let w_sc_init = std::slice::from_raw_parts(w_sc.as_ptr() as *const float32x4_t, nb);
        i8mm_sweep_2rows(w_c_init, w_sc_init, act_pairs, out_ptr, m, row, n_total, nb);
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

    let mut stack_c: [MaybeUninit<[int8x16_t; 4]>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_sc: [MaybeUninit<float32x4_t>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut heap_c: Vec<MaybeUninit<[int8x16_t; 4]>> = Vec::new();
    let mut heap_sc: Vec<MaybeUninit<float32x4_t>> = Vec::new();
    let (w_c, w_sc): (&mut [MaybeUninit<[int8x16_t; 4]>], &mut [MaybeUninit<float32x4_t>]) =
        if nb <= MAX_STACK_NB {
            (&mut stack_c[..nb], &mut stack_sc[..nb])
        } else {
            heap_c.resize_with(nb, MaybeUninit::uninit);
            heap_sc.resize_with(nb, MaybeUninit::uninit);
            (&mut heap_c[..nb], &mut heap_sc[..nb])
        };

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
            w_sc.get_unchecked_mut(b).write(vld1q_f32(sc_arr.as_ptr()));

            let q0 = blk0.add(2) as *const i8;
            let q1 = blk1.add(2) as *const i8;
            w_c.get_unchecked_mut(b).write([
                vcombine_s8(vld1_s8(q0), vld1_s8(q1)),
                vcombine_s8(vld1_s8(q0.add(8)), vld1_s8(q1.add(8))),
                vcombine_s8(vld1_s8(q0.add(16)), vld1_s8(q1.add(16))),
                vcombine_s8(vld1_s8(q0.add(24)), vld1_s8(q1.add(24))),
            ]);
        }
        let w_c_init = std::slice::from_raw_parts(w_c.as_ptr() as *const [int8x16_t; 4], nb);
        let w_sc_init = std::slice::from_raw_parts(w_sc.as_ptr() as *const float32x4_t, nb);
        i8mm_sweep_2rows(w_c_init, w_sc_init, act_pairs, out_ptr, m, row, n_total, nb);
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
    let mut stack_lo: [MaybeUninit<int8x16_t>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_hi: [MaybeUninit<int8x16_t>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_sc: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut heap_lo: Vec<MaybeUninit<int8x16_t>> = Vec::new();
    let mut heap_hi: Vec<MaybeUninit<int8x16_t>> = Vec::new();
    let mut heap_sc: Vec<MaybeUninit<f32>> = Vec::new();
    let (w_lo_raw, w_hi_raw, w_sc_raw): (
        &mut [MaybeUninit<int8x16_t>],
        &mut [MaybeUninit<int8x16_t>],
        &mut [MaybeUninit<f32>],
    ) = if nb <= MAX_STACK_NB {
        (&mut stack_lo[..nb], &mut stack_hi[..nb], &mut stack_sc[..nb])
    } else {
        heap_lo.resize_with(nb, MaybeUninit::uninit);
        heap_hi.resize_with(nb, MaybeUninit::uninit);
        heap_sc.resize_with(nb, MaybeUninit::uninit);
        (&mut heap_lo[..nb], &mut heap_hi[..nb], &mut heap_sc[..nb])
    };

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q4_0_BLOCK_BYTES);
            w_sc_raw.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)])));
            let packed = vld1q_u8(blk.add(2));
            w_lo_raw.get_unchecked_mut(b).write(
                vsubq_s8(vreinterpretq_s8_u8(vandq_u8(packed, mask_lo)), bias8),
            );
            w_hi_raw.get_unchecked_mut(b).write(
                vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(packed, 4)), bias8),
            );
        }
        let w_lo_buf = std::slice::from_raw_parts(w_lo_raw.as_ptr() as *const int8x16_t, nb);
        let w_hi_buf = std::slice::from_raw_parts(w_hi_raw.as_ptr() as *const int8x16_t, nb);
        let w_sc_buf = std::slice::from_raw_parts(w_sc_raw.as_ptr() as *const f32, nb);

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

    let mut stack_lo: [MaybeUninit<int8x16_t>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_hi: [MaybeUninit<int8x16_t>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_sc: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut heap_lo: Vec<MaybeUninit<int8x16_t>> = Vec::new();
    let mut heap_hi: Vec<MaybeUninit<int8x16_t>> = Vec::new();
    let mut heap_sc: Vec<MaybeUninit<f32>> = Vec::new();
    let (w_lo_raw, w_hi_raw, w_sc_raw): (
        &mut [MaybeUninit<int8x16_t>],
        &mut [MaybeUninit<int8x16_t>],
        &mut [MaybeUninit<f32>],
    ) = if nb <= MAX_STACK_NB {
        (&mut stack_lo[..nb], &mut stack_hi[..nb], &mut stack_sc[..nb])
    } else {
        heap_lo.resize_with(nb, MaybeUninit::uninit);
        heap_hi.resize_with(nb, MaybeUninit::uninit);
        heap_sc.resize_with(nb, MaybeUninit::uninit);
        (&mut heap_lo[..nb], &mut heap_hi[..nb], &mut heap_sc[..nb])
    };

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q8_0_BLOCK_BYTES);
            w_sc_raw.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)])));
            w_lo_raw.get_unchecked_mut(b).write(vld1q_s8(blk.add(2) as *const i8));
            w_hi_raw.get_unchecked_mut(b).write(vld1q_s8(blk.add(18) as *const i8));
        }
        let w_lo_buf = std::slice::from_raw_parts(w_lo_raw.as_ptr() as *const int8x16_t, nb);
        let w_hi_buf = std::slice::from_raw_parts(w_hi_raw.as_ptr() as *const int8x16_t, nb);
        let w_sc_buf = std::slice::from_raw_parts(w_sc_raw.as_ptr() as *const f32, nb);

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
#[inline]
unsafe fn avx2_dot_vec8(
    w_abs: std::arch::x86_64::__m256i,
    w_raw: std::arch::x86_64::__m256i,
    a: std::arch::x86_64::__m256i,
    ones16: std::arch::x86_64::__m256i,
) -> std::arch::x86_64::__m256i {
    use std::arch::x86_64::*;
    let sa = _mm256_sign_epi8(a, w_raw);
    let p16 = _mm256_maddubs_epi16(w_abs, sa);
    _mm256_madd_epi16(p16, ones16)
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
#[inline]
unsafe fn avx2_hsum4(
    p0: std::arch::x86_64::__m256i,
    p1: std::arch::x86_64::__m256i,
    p2: std::arch::x86_64::__m256i,
    p3: std::arch::x86_64::__m256i,
) -> std::arch::x86_64::__m128i {
    use std::arch::x86_64::*;
    let h01 = _mm256_hadd_epi32(p0, p1);
    let h23 = _mm256_hadd_epi32(p2, p3);
    let h0123 = _mm256_hadd_epi32(h01, h23);
    _mm_add_epi32(_mm256_castsi256_si128(h0123), _mm256_extracti128_si256(h0123, 1))
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
#[inline]
unsafe fn avx2_hsum1(p32: std::arch::x86_64::__m256i) -> i32 {
    use std::arch::x86_64::*;
    let lo = _mm256_castsi256_si128(p32);
    let hi = _mm256_extracti128_si256(p32, 1);
    let sum4 = _mm_add_epi32(lo, hi);
    let sum2 = _mm_add_epi32(sum4, _mm_srli_si128(sum4, 8));
    let sum1 = _mm_add_epi32(sum2, _mm_srli_si128(sum2, 4));
    _mm_cvtsi128_si32(sum1)
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
#[inline]
unsafe fn avx2_sweep_row(
    w_v_buf: &[std::arch::x86_64::__m256i],
    w_abs_buf: &[std::arch::x86_64::__m256i],
    w_sc_buf: &[f32],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    row: usize,
    n_total: usize,
    nb: usize,
    ones16: std::arch::x86_64::__m256i,
) {
    use std::arch::x86_64::*;
    let mut r0 = 0usize;
    while r0 + 4 <= m {
        let a0 = act_q8.as_ptr().add(r0 * nb);
        let a1 = act_q8.as_ptr().add((r0 + 1) * nb);
        let a2 = act_q8.as_ptr().add((r0 + 2) * nb);
        let a3 = act_q8.as_ptr().add((r0 + 3) * nb);
        let mut acc_v = _mm_setzero_ps();
        for b in 0..nb {
            let wv = *w_v_buf.get_unchecked(b);
            let wa = *w_abs_buf.get_unchecked(b);
            let w_scale = *w_sc_buf.get_unchecked(b);

            let p0 = &*a0.add(b);
            let p1 = &*a1.add(b);
            let p2 = &*a2.add(b);
            let p3 = &*a3.add(b);

            let v0 = avx2_dot_vec8(wa, wv, _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i), ones16);
            let v1 = avx2_dot_vec8(wa, wv, _mm256_loadu_si256(p1.qs.as_ptr() as *const __m256i), ones16);
            let v2 = avx2_dot_vec8(wa, wv, _mm256_loadu_si256(p2.qs.as_ptr() as *const __m256i), ones16);
            let v3 = avx2_dot_vec8(wa, wv, _mm256_loadu_si256(p3.qs.as_ptr() as *const __m256i), ones16);

            let sums_f32 = _mm_cvtepi32_ps(avx2_hsum4(v0, v1, v2, v3));
            let sc_v = _mm_mul_ps(_mm_set_ps(p3.scale, p2.scale, p1.scale, p0.scale), _mm_set1_ps(w_scale));
            acc_v = _mm_add_ps(acc_v, _mm_mul_ps(sums_f32, sc_v));
        }
        let mut tmp = [0.0f32; 4];
        _mm_storeu_ps(tmp.as_mut_ptr(), acc_v);
        *out_ptr.add(r0 * n_total + row) = tmp[0];
        *out_ptr.add((r0 + 1) * n_total + row) = tmp[1];
        *out_ptr.add((r0 + 2) * n_total + row) = tmp[2];
        *out_ptr.add((r0 + 3) * n_total + row) = tmp[3];
        r0 += 4;
    }
    while r0 < m {
        let a0 = act_q8.as_ptr().add(r0 * nb);
        let mut acc0 = 0.0f32;
        for b in 0..nb {
            let wv = *w_v_buf.get_unchecked(b);
            let wa = *w_abs_buf.get_unchecked(b);
            let w_scale = *w_sc_buf.get_unchecked(b);
            let p0 = &*a0.add(b);
            let v0 = avx2_dot_vec8(wa, wv, _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i), ones16);
            acc0 += (avx2_hsum1(v0) as f32) * (w_scale * p0.scale);
        }
        *out_ptr.add(r0 * n_total + row) = acc0;
        r0 += 1;
    }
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

    let mut stack_v: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_abs: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_sc: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut heap_v: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut heap_abs: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut heap_sc: Vec<MaybeUninit<f32>> = Vec::new();
    let (w_v_raw, w_abs_raw, w_sc_raw): (
        &mut [MaybeUninit<__m256i>],
        &mut [MaybeUninit<__m256i>],
        &mut [MaybeUninit<f32>],
    ) = if nb <= MAX_STACK_NB {
        (&mut stack_v[..nb], &mut stack_abs[..nb], &mut stack_sc[..nb])
    } else {
        heap_v.resize_with(nb, MaybeUninit::uninit);
        heap_abs.resize_with(nb, MaybeUninit::uninit);
        heap_sc.resize_with(nb, MaybeUninit::uninit);
        (&mut heap_v[..nb], &mut heap_abs[..nb], &mut heap_sc[..nb])
    };

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q4_0_BLOCK_BYTES);
            w_sc_raw.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)])));
            let packed = _mm_loadu_si128(blk.add(2) as *const __m128i);
            let lo = _mm_and_si128(packed, mask_lo);
            let hi = _mm_and_si128(_mm_srli_epi16(packed, 4), mask_lo);
            let wv = _mm256_sub_epi8(_mm256_set_m128i(hi, lo), bias8);
            w_v_raw.get_unchecked_mut(b).write(wv);
            w_abs_raw.get_unchecked_mut(b).write(_mm256_abs_epi8(wv));
        }
        let w_v_buf = std::slice::from_raw_parts(w_v_raw.as_ptr() as *const __m256i, nb);
        let w_abs_buf = std::slice::from_raw_parts(w_abs_raw.as_ptr() as *const __m256i, nb);
        let w_sc_buf = std::slice::from_raw_parts(w_sc_raw.as_ptr() as *const f32, nb);
        avx2_sweep_row(w_v_buf, w_abs_buf, w_sc_buf, act_q8, out_ptr, m, row, n_total, nb, ones16);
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

    let mut stack_v: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_abs: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut stack_sc: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut heap_v: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut heap_abs: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut heap_sc: Vec<MaybeUninit<f32>> = Vec::new();
    let (w_v_raw, w_abs_raw, w_sc_raw): (
        &mut [MaybeUninit<__m256i>],
        &mut [MaybeUninit<__m256i>],
        &mut [MaybeUninit<f32>],
    ) = if nb <= MAX_STACK_NB {
        (&mut stack_v[..nb], &mut stack_abs[..nb], &mut stack_sc[..nb])
    } else {
        heap_v.resize_with(nb, MaybeUninit::uninit);
        heap_abs.resize_with(nb, MaybeUninit::uninit);
        heap_sc.resize_with(nb, MaybeUninit::uninit);
        (&mut heap_v[..nb], &mut heap_abs[..nb], &mut heap_sc[..nb])
    };

    for row in n_start..n_end {
        let w_row = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk = w_row.add(b * Q8_0_BLOCK_BYTES);
            w_sc_raw.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk, *blk.add(1)])));
            let wv = _mm256_loadu_si256(blk.add(2) as *const __m256i);
            w_v_raw.get_unchecked_mut(b).write(wv);
            w_abs_raw.get_unchecked_mut(b).write(_mm256_abs_epi8(wv));
        }
        let w_v_buf = std::slice::from_raw_parts(w_v_raw.as_ptr() as *const __m256i, nb);
        let w_abs_buf = std::slice::from_raw_parts(w_abs_raw.as_ptr() as *const __m256i, nb);
        let w_sc_buf = std::slice::from_raw_parts(w_sc_raw.as_ptr() as *const f32, nb);
        avx2_sweep_row(w_v_buf, w_abs_buf, w_sc_buf, act_q8, out_ptr, m, row, n_total, nb, ones16);
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2,fma")]
#[inline]
unsafe fn avx2_fma_sweep_2rows(
    w0_v: &[std::arch::x86_64::__m256i],
    w0_abs: &[std::arch::x86_64::__m256i],
    w0_sc: &[f32],
    w1_v: &[std::arch::x86_64::__m256i],
    w1_abs: &[std::arch::x86_64::__m256i],
    w1_sc: &[f32],
    act_q8: &[ActQ8Block],
    out_ptr: *mut f32,
    m: usize,
    row: usize,
    n_total: usize,
    nb: usize,
    ones16: std::arch::x86_64::__m256i,
) {
    use std::arch::x86_64::*;
    let mut r0 = 0usize;
    while r0 + 4 <= m {
        let a0 = act_q8.as_ptr().add(r0 * nb);
        let a1 = act_q8.as_ptr().add((r0 + 1) * nb);
        let a2 = act_q8.as_ptr().add((r0 + 2) * nb);
        let a3 = act_q8.as_ptr().add((r0 + 3) * nb);
        let mut acc0 = _mm_setzero_ps();
        let mut acc1 = _mm_setzero_ps();
        for b in 0..nb {
            let p0 = &*a0.add(b);
            let p1 = &*a1.add(b);
            let p2 = &*a2.add(b);
            let p3 = &*a3.add(b);

            let av0 = _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i);
            let av1 = _mm256_loadu_si256(p1.qs.as_ptr() as *const __m256i);
            let av2 = _mm256_loadu_si256(p2.qs.as_ptr() as *const __m256i);
            let av3 = _mm256_loadu_si256(p3.qs.as_ptr() as *const __m256i);
            let act_sc = _mm_set_ps(p3.scale, p2.scale, p1.scale, p0.scale);

            let wv0 = *w0_v.get_unchecked(b);
            let wa0 = *w0_abs.get_unchecked(b);
            let ws0 = *w0_sc.get_unchecked(b);
            let u0 = avx2_dot_vec8(wa0, wv0, av0, ones16);
            let u1 = avx2_dot_vec8(wa0, wv0, av1, ones16);
            let u2 = avx2_dot_vec8(wa0, wv0, av2, ones16);
            let u3 = avx2_dot_vec8(wa0, wv0, av3, ones16);
            let sf0 = _mm_cvtepi32_ps(avx2_hsum4(u0, u1, u2, u3));
            acc0 = _mm_fmadd_ps(sf0, _mm_mul_ps(act_sc, _mm_set1_ps(ws0)), acc0);

            let wv1 = *w1_v.get_unchecked(b);
            let wa1 = *w1_abs.get_unchecked(b);
            let ws1 = *w1_sc.get_unchecked(b);
            let v0 = avx2_dot_vec8(wa1, wv1, av0, ones16);
            let v1 = avx2_dot_vec8(wa1, wv1, av1, ones16);
            let v2 = avx2_dot_vec8(wa1, wv1, av2, ones16);
            let v3 = avx2_dot_vec8(wa1, wv1, av3, ones16);
            let sf1 = _mm_cvtepi32_ps(avx2_hsum4(v0, v1, v2, v3));
            acc1 = _mm_fmadd_ps(sf1, _mm_mul_ps(act_sc, _mm_set1_ps(ws1)), acc1);
        }
        let mut t0 = [0.0f32; 4];
        let mut t1 = [0.0f32; 4];
        _mm_storeu_ps(t0.as_mut_ptr(), acc0);
        _mm_storeu_ps(t1.as_mut_ptr(), acc1);
        for k in 0..4 {
            let p = out_ptr.add((r0 + k) * n_total + row);
            *p = t0[k];
            *p.add(1) = t1[k];
        }
        r0 += 4;
    }
    while r0 < m {
        let a0 = act_q8.as_ptr().add(r0 * nb);
        let mut acc0 = 0.0f32;
        let mut acc1 = 0.0f32;
        for b in 0..nb {
            let p0 = &*a0.add(b);
            let av0 = _mm256_loadu_si256(p0.qs.as_ptr() as *const __m256i);
            let d0 = avx2_hsum1(avx2_dot_vec8(*w0_abs.get_unchecked(b), *w0_v.get_unchecked(b), av0, ones16));
            let d1 = avx2_hsum1(avx2_dot_vec8(*w1_abs.get_unchecked(b), *w1_v.get_unchecked(b), av0, ones16));
            acc0 += (d0 as f32) * (*w0_sc.get_unchecked(b) * p0.scale);
            acc1 += (d1 as f32) * (*w1_sc.get_unchecked(b) * p0.scale);
        }
        let p = out_ptr.add(r0 * n_total + row);
        *p = acc0;
        *p.add(1) = acc1;
        r0 += 1;
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2,fma")]
unsafe fn gemm_q4_q8_row_chunk_x86_avx2_fma(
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

    let mut s0_v: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s0_a: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s0_s: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s1_v: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s1_a: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s1_s: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut h0_v: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h0_a: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h0_s: Vec<MaybeUninit<f32>> = Vec::new();
    let mut h1_v: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h1_a: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h1_s: Vec<MaybeUninit<f32>> = Vec::new();
    let (w0_v, w0_a, w0_s, w1_v, w1_a, w1_s) = if nb <= MAX_STACK_NB {
        (&mut s0_v[..nb], &mut s0_a[..nb], &mut s0_s[..nb], &mut s1_v[..nb], &mut s1_a[..nb], &mut s1_s[..nb])
    } else {
        h0_v.resize_with(nb, MaybeUninit::uninit);
        h0_a.resize_with(nb, MaybeUninit::uninit);
        h0_s.resize_with(nb, MaybeUninit::uninit);
        h1_v.resize_with(nb, MaybeUninit::uninit);
        h1_a.resize_with(nb, MaybeUninit::uninit);
        h1_s.resize_with(nb, MaybeUninit::uninit);
        (&mut h0_v[..nb], &mut h0_a[..nb], &mut h0_s[..nb], &mut h1_v[..nb], &mut h1_a[..nb], &mut h1_s[..nb])
    };

    let mut row = n_start;
    while row + 2 <= n_end {
        let wr0 = w_bytes.as_ptr().add(row * row_bytes);
        let wr1 = w_bytes.as_ptr().add((row + 1) * row_bytes);
        for b in 0..nb {
            let blk0 = wr0.add(b * Q4_0_BLOCK_BYTES);
            w0_s.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk0, *blk0.add(1)])));
            let p0 = _mm_loadu_si128(blk0.add(2) as *const __m128i);
            let v0 = _mm256_sub_epi8(
                _mm256_set_m128i(_mm_and_si128(_mm_srli_epi16(p0, 4), mask_lo), _mm_and_si128(p0, mask_lo)),
                bias8,
            );
            w0_v.get_unchecked_mut(b).write(v0);
            w0_a.get_unchecked_mut(b).write(_mm256_abs_epi8(v0));

            let blk1 = wr1.add(b * Q4_0_BLOCK_BYTES);
            w1_s.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk1, *blk1.add(1)])));
            let p1 = _mm_loadu_si128(blk1.add(2) as *const __m128i);
            let v1 = _mm256_sub_epi8(
                _mm256_set_m128i(_mm_and_si128(_mm_srli_epi16(p1, 4), mask_lo), _mm_and_si128(p1, mask_lo)),
                bias8,
            );
            w1_v.get_unchecked_mut(b).write(v1);
            w1_a.get_unchecked_mut(b).write(_mm256_abs_epi8(v1));
        }
        avx2_fma_sweep_2rows(
            std::slice::from_raw_parts(w0_v.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_a.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_s.as_ptr() as *const f32, nb),
            std::slice::from_raw_parts(w1_v.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w1_a.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w1_s.as_ptr() as *const f32, nb),
            act_q8, out_ptr, m, row, n_total, nb, ones16,
        );
        row += 2;
    }
    if row < n_end {
        let wr0 = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk0 = wr0.add(b * Q4_0_BLOCK_BYTES);
            w0_s.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk0, *blk0.add(1)])));
            let p0 = _mm_loadu_si128(blk0.add(2) as *const __m128i);
            let v0 = _mm256_sub_epi8(
                _mm256_set_m128i(_mm_and_si128(_mm_srli_epi16(p0, 4), mask_lo), _mm_and_si128(p0, mask_lo)),
                bias8,
            );
            w0_v.get_unchecked_mut(b).write(v0);
            w0_a.get_unchecked_mut(b).write(_mm256_abs_epi8(v0));
        }
        avx2_sweep_row(
            std::slice::from_raw_parts(w0_v.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_a.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_s.as_ptr() as *const f32, nb),
            act_q8, out_ptr, m, row, n_total, nb, ones16,
        );
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2,fma")]
unsafe fn gemm_q8_q8_row_chunk_x86_avx2_fma(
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

    let mut s0_v: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s0_a: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s0_s: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s1_v: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s1_a: [MaybeUninit<__m256i>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut s1_s: [MaybeUninit<f32>; MAX_STACK_NB] = [MaybeUninit::uninit(); MAX_STACK_NB];
    let mut h0_v: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h0_a: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h0_s: Vec<MaybeUninit<f32>> = Vec::new();
    let mut h1_v: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h1_a: Vec<MaybeUninit<__m256i>> = Vec::new();
    let mut h1_s: Vec<MaybeUninit<f32>> = Vec::new();
    let (w0_v, w0_a, w0_s, w1_v, w1_a, w1_s) = if nb <= MAX_STACK_NB {
        (&mut s0_v[..nb], &mut s0_a[..nb], &mut s0_s[..nb], &mut s1_v[..nb], &mut s1_a[..nb], &mut s1_s[..nb])
    } else {
        h0_v.resize_with(nb, MaybeUninit::uninit);
        h0_a.resize_with(nb, MaybeUninit::uninit);
        h0_s.resize_with(nb, MaybeUninit::uninit);
        h1_v.resize_with(nb, MaybeUninit::uninit);
        h1_a.resize_with(nb, MaybeUninit::uninit);
        h1_s.resize_with(nb, MaybeUninit::uninit);
        (&mut h0_v[..nb], &mut h0_a[..nb], &mut h0_s[..nb], &mut h1_v[..nb], &mut h1_a[..nb], &mut h1_s[..nb])
    };

    let mut row = n_start;
    while row + 2 <= n_end {
        let wr0 = w_bytes.as_ptr().add(row * row_bytes);
        let wr1 = w_bytes.as_ptr().add((row + 1) * row_bytes);
        for b in 0..nb {
            let blk0 = wr0.add(b * Q8_0_BLOCK_BYTES);
            w0_s.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk0, *blk0.add(1)])));
            let v0 = _mm256_loadu_si256(blk0.add(2) as *const __m256i);
            w0_v.get_unchecked_mut(b).write(v0);
            w0_a.get_unchecked_mut(b).write(_mm256_abs_epi8(v0));

            let blk1 = wr1.add(b * Q8_0_BLOCK_BYTES);
            w1_s.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk1, *blk1.add(1)])));
            let v1 = _mm256_loadu_si256(blk1.add(2) as *const __m256i);
            w1_v.get_unchecked_mut(b).write(v1);
            w1_a.get_unchecked_mut(b).write(_mm256_abs_epi8(v1));
        }
        avx2_fma_sweep_2rows(
            std::slice::from_raw_parts(w0_v.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_a.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_s.as_ptr() as *const f32, nb),
            std::slice::from_raw_parts(w1_v.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w1_a.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w1_s.as_ptr() as *const f32, nb),
            act_q8, out_ptr, m, row, n_total, nb, ones16,
        );
        row += 2;
    }
    if row < n_end {
        let wr0 = w_bytes.as_ptr().add(row * row_bytes);
        for b in 0..nb {
            let blk0 = wr0.add(b * Q8_0_BLOCK_BYTES);
            w0_s.get_unchecked_mut(b).write(f16_to_f32(u16::from_le_bytes([*blk0, *blk0.add(1)])));
            let v0 = _mm256_loadu_si256(blk0.add(2) as *const __m256i);
            w0_v.get_unchecked_mut(b).write(v0);
            w0_a.get_unchecked_mut(b).write(_mm256_abs_epi8(v0));
        }
        avx2_sweep_row(
            std::slice::from_raw_parts(w0_v.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_a.as_ptr() as *const __m256i, nb),
            std::slice::from_raw_parts(w0_s.as_ptr() as *const f32, nb),
            act_q8, out_ptr, m, row, n_total, nb, ones16,
        );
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

#[inline]
fn run_q4_chunk(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    #[allow(unused_variables)] pack: &ActPackBuf,
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
    #[allow(unused_variables)] flags: u8,
) {
    #[cfg(target_arch = "aarch64")]
    unsafe {
        if (flags & 1) != 0 && m >= 2 {
            gemm_q4_q8_row_chunk_aarch64_i8mm(w_bytes, act_q8, &pack.pairs, out_ptr, m, n_start, n_end, n_total, nb);
        } else if (flags & 2) != 0 {
            gemm_q4_q8_row_chunk_aarch64_dotprod(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
        } else {
            gemm_q4_q8_row_chunk_aarch64_neon(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
        }
    }
    #[cfg(target_arch = "x86_64")]
    {
        if (flags & 2) != 0 {
            unsafe {
                gemm_q4_q8_row_chunk_x86_avx2_fma(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
            }
        } else if (flags & 1) != 0 {
            unsafe {
                gemm_q4_q8_row_chunk_x86_avx2(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
            }
        } else {
            gemm_q4_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
        }
    }
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    {
        gemm_q4_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
    }
}

#[inline]
fn run_q8_chunk(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    #[allow(unused_variables)] pack: &ActPackBuf,
    out_ptr: *mut f32,
    m: usize,
    n_start: usize,
    n_end: usize,
    n_total: usize,
    nb: usize,
    #[allow(unused_variables)] flags: u8,
) {
    #[cfg(target_arch = "aarch64")]
    unsafe {
        if (flags & 1) != 0 && m >= 2 {
            gemm_q8_q8_row_chunk_aarch64_i8mm(w_bytes, act_q8, &pack.pairs, out_ptr, m, n_start, n_end, n_total, nb);
        } else if (flags & 2) != 0 {
            gemm_q8_q8_row_chunk_aarch64_dotprod(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
        } else {
            gemm_q8_q8_row_chunk_aarch64_neon(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
        }
    }
    #[cfg(target_arch = "x86_64")]
    {
        if (flags & 2) != 0 {
            unsafe {
                gemm_q8_q8_row_chunk_x86_avx2_fma(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
            }
        } else if (flags & 1) != 0 {
            unsafe {
                gemm_q8_q8_row_chunk_x86_avx2(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
            }
        } else {
            gemm_q8_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
        }
    }
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    {
        gemm_q8_q8_row_chunk_scalar(w_bytes, act_q8, out_ptr, m, n_start, n_end, n_total, nb);
    }
}

#[inline]
fn prepare_pack(act_q8: &[ActQ8Block], m: usize, nb: usize, pack: &mut ActPackBuf) -> u8 {
    #[cfg(target_arch = "aarch64")]
    {
        let has_dotprod = std::arch::is_aarch64_feature_detected!("dotprod");
        // `i8mm` kernels also carry `#[target_feature(enable = "i8mm,dotprod")]` and invoke dotprod on odd rows
        let has_i8mm = has_dotprod && std::arch::is_aarch64_feature_detected!("i8mm");
        if has_i8mm && m >= 2 && nb > 0 {
            unsafe { pack_activations_i8mm_into(act_q8, m, nb, &mut pack.pairs) };
        }
        (if has_i8mm { 1 } else { 0 }) | (if has_dotprod { 2 } else { 0 })
    }
    #[cfg(target_arch = "x86_64")]
    {
        let _ = (act_q8, m, nb, pack);
        let avx2 = std::arch::is_x86_feature_detected!("avx2");
        let fma = avx2 && std::arch::is_x86_feature_detected!("fma");
        (if avx2 { 1 } else { 0 }) | (if fma { 2 } else { 0 })
    }
    #[cfg(not(any(target_arch = "aarch64", target_arch = "x86_64")))]
    {
        let _ = (act_q8, m, nb, pack);
        0
    }
}

#[inline]
fn check_gemm_dims(m: usize, n: usize, k: usize, block_bytes: usize, w_len: usize, act_len: usize, out_len: usize) -> usize {
    assert!(k % GROUP_SIZE == 0, "k ({k}) must be a multiple of {GROUP_SIZE}");
    let nb = k / GROUP_SIZE;
    let need_act = m.checked_mul(nb).expect("act_q8 size overflow");
    let need_out = m.checked_mul(n).expect("output size overflow");
    let need_w = n
        .checked_mul(nb)
        .and_then(|v| v.checked_mul(block_bytes))
        .expect("weight size overflow");
    assert!(act_len >= need_act, "act_q8 len {act_len} < {need_act}");
    assert!(w_len >= need_w, "weight bytes {w_len} < {need_w}");
    assert!(out_len >= need_out, "output len {out_len} < {need_out}");
    nb
}

/// Parallel batched GEMM: `out[m, n] = act_q8[m, k] * w_q4[n, k]^T`.
pub fn gemm_q4_q8(w_bytes: &[u8], act_q8: &[ActQ8Block], out: &mut [f32], m: usize, n: usize, k: usize) {
    let mut pack = ActPackBuf::default();
    gemm_q4_q8_with_pack(w_bytes, act_q8, out, m, n, k, &mut pack);
}

pub fn gemm_q4_q8_with_pack(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out: &mut [f32],
    m: usize,
    n: usize,
    k: usize,
    pack: &mut ActPackBuf,
) {
    let nb = check_gemm_dims(m, n, k, Q4_0_BLOCK_BYTES, w_bytes.len(), act_q8.len(), out.len());
    if m == 0 || n == 0 {
        return;
    }
    if nb == 0 {
        out[..m * n].fill(0.0);
        return;
    }
    let out_addr = out.as_mut_ptr() as usize;
    let flags = prepare_pack(act_q8, m, nb, pack);
    #[allow(unused_variables)]
    let pack_ref: &ActPackBuf = pack;

    global_pool().parallel_range(n, |n_start, n_end| {
        run_q4_chunk(w_bytes, act_q8, pack_ref, out_addr as *mut f32, m, n_start, n_end, n, nb, flags);
    });
}

/// Fused Q/K/V parallel projection sharing one activation pack and one thread barrier.
#[allow(clippy::too_many_arguments)]
pub fn gemm_q4_q8_qkv(
    q_w: &[u8],
    k_w: &[u8],
    v_w: &[u8],
    act_q8: &[ActQ8Block],
    q_out: &mut [f32],
    k_out: &mut [f32],
    v_out: &mut [f32],
    m: usize,
    q_dim: usize,
    kv_dim: usize,
    k: usize,
    pack: &mut ActPackBuf,
) {
    let nb = check_gemm_dims(m, q_dim, k, Q4_0_BLOCK_BYTES, q_w.len(), act_q8.len(), q_out.len());
    let _ = check_gemm_dims(m, kv_dim, k, Q4_0_BLOCK_BYTES, k_w.len(), act_q8.len(), k_out.len());
    let _ = check_gemm_dims(m, kv_dim, k, Q4_0_BLOCK_BYTES, v_w.len(), act_q8.len(), v_out.len());
    let qk_end = q_dim.checked_add(kv_dim).expect("q_dim + kv_dim overflow");
    let total_rows = qk_end.checked_add(kv_dim).expect("total_rows overflow");
    if m == 0 || total_rows == 0 {
        return;
    }
    if nb == 0 {
        q_out[..m * q_dim].fill(0.0);
        k_out[..m * kv_dim].fill(0.0);
        v_out[..m * kv_dim].fill(0.0);
        return;
    }
    let q_addr = q_out.as_mut_ptr() as usize;
    let k_addr = k_out.as_mut_ptr() as usize;
    let v_addr = v_out.as_mut_ptr() as usize;
    let flags = prepare_pack(act_q8, m, nb, pack);
    #[allow(unused_variables)]
    let pack_ref: &ActPackBuf = pack;

    global_pool().parallel_range(total_rows, |r_start, r_end| {
        if r_start < q_dim {
            let s = r_start;
            let e = r_end.min(q_dim);
            run_q4_chunk(q_w, act_q8, pack_ref, q_addr as *mut f32, m, s, e, q_dim, nb, flags);
        }
        if r_end > q_dim && r_start < qk_end {
            let s = r_start.saturating_sub(q_dim);
            let e = r_end.min(qk_end) - q_dim;
            run_q4_chunk(k_w, act_q8, pack_ref, k_addr as *mut f32, m, s, e, kv_dim, nb, flags);
        }
        if r_end > qk_end {
            let s = r_start.saturating_sub(qk_end);
            let e = r_end - qk_end;
            run_q4_chunk(v_w, act_q8, pack_ref, v_addr as *mut f32, m, s, e, kv_dim, nb, flags);
        }
    });
}

/// Fused L1-tiled SwiGLU (`gate_out = SiLU(act * gate_w^T) * (act * up_w^T)`) with zero `up` DRAM buffer.
#[allow(clippy::too_many_arguments)]
pub fn gemm_q4_q8_swiglu(
    gate_w: &[u8],
    up_w: &[u8],
    act_q8: &[ActQ8Block],
    gate_out: &mut [f32],
    m: usize,
    inter: usize,
    k: usize,
    pack: &mut ActPackBuf,
) {
    let nb = check_gemm_dims(m, inter, k, Q4_0_BLOCK_BYTES, gate_w.len(), act_q8.len(), gate_out.len());
    let _ = check_gemm_dims(m, inter, k, Q4_0_BLOCK_BYTES, up_w.len(), act_q8.len(), gate_out.len());
    if m == 0 || inter == 0 {
        return;
    }
    if nb == 0 {
        gate_out[..m * inter].fill(0.0);
        return;
    }
    let row_bytes = nb * Q4_0_BLOCK_BYTES;
    let g_addr = gate_out.as_mut_ptr() as usize;
    let flags = prepare_pack(act_q8, m, nb, pack);
    #[allow(unused_variables)]
    let pack_ref: &ActPackBuf = pack;

    global_pool().parallel_range(inter, |n_start, n_end| {
        const TILE_N: usize = 128;
        let g_ptr = g_addr as *mut f32;
        let mut stack_up: [std::mem::MaybeUninit<f32>; 32 * TILE_N] =
            [std::mem::MaybeUninit::uninit(); 32 * TILE_N];
        let mut heap_up: Vec<std::mem::MaybeUninit<f32>> = Vec::new();
        let u_ptr: *mut f32 = if m <= 32 {
            stack_up.as_mut_ptr() as *mut f32
        } else {
            heap_up.resize_with(m * TILE_N, std::mem::MaybeUninit::uninit);
            heap_up.as_mut_ptr() as *mut f32
        };

        let mut t_start = n_start;
        while t_start < n_end {
            let t_end = (t_start + TILE_N).min(n_end);
            let tw = t_end - t_start;
            run_q4_chunk(gate_w, act_q8, pack_ref, g_ptr, m, t_start, t_end, inter, nb, flags);
            run_q4_chunk(
                &up_w[t_start * row_bytes..t_end * row_bytes],
                act_q8,
                pack_ref,
                u_ptr,
                m,
                0,
                tw,
                tw,
                nb,
                flags,
            );
            for t in 0..m {
                let g_base = t * inter + t_start;
                let u_base = t * tw;
                for r in 0..tw {
                    unsafe {
                        let gp = g_ptr.add(g_base + r);
                        let g = *gp;
                        let u = *u_ptr.add(u_base + r);
                        *gp = (g / (1.0 + (-g).exp())) * u;
                    }
                }
            }
            t_start = t_end;
        }
    });
}

/// Parallel batched GEMM: `out[m, n] = act_q8[m, k] * w_q8[n, k]^T`.
pub fn gemm_q8_q8(w_bytes: &[u8], act_q8: &[ActQ8Block], out: &mut [f32], m: usize, n: usize, k: usize) {
    let mut pack = ActPackBuf::default();
    gemm_q8_q8_with_pack(w_bytes, act_q8, out, m, n, k, &mut pack);
}

pub fn gemm_q8_q8_with_pack(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    out: &mut [f32],
    m: usize,
    n: usize,
    k: usize,
    pack: &mut ActPackBuf,
) {
    let nb = check_gemm_dims(m, n, k, Q8_0_BLOCK_BYTES, w_bytes.len(), act_q8.len(), out.len());
    if m == 0 || n == 0 {
        return;
    }
    if nb == 0 {
        out[..m * n].fill(0.0);
        return;
    }
    let out_addr = out.as_mut_ptr() as usize;
    #[allow(unused_variables)]
    let flags = prepare_pack(act_q8, m, nb, pack);
    #[allow(unused_variables)]
    let pack_ref: &ActPackBuf = pack;

    global_pool().parallel_range(n, |n_start, n_end| {
        run_q8_chunk(w_bytes, act_q8, pack_ref, out_addr as *mut f32, m, n_start, n_end, n, nb, flags);
    });
}

/// Parallel L1-tiled `lm_head` GEMM fused with exact online log-sum-exp and sparse target-logit capture.
///
/// Eliminates the dense `[mp, vocab_size]` logits allocation and second DRAM pass.
/// `sorted_targets` entries are `(vocab_tid, pred_idx, out_slot)` sorted by ascending `vocab_tid`.
#[allow(clippy::too_many_arguments)]
pub fn gemm_q8_q8_lm_head_lse(
    w_bytes: &[u8],
    act_q8: &[ActQ8Block],
    mp: usize,
    vocab_size: usize,
    k: usize,
    pack: &mut ActPackBuf,
    sorted_targets: &[(usize, usize, usize)],
    out_lse: &mut [f32],
    out_target_logits: &mut [f32],
) {
    assert!(k % GROUP_SIZE == 0, "k ({k}) must be a multiple of {GROUP_SIZE}");
    let nb = k / GROUP_SIZE;
    let need_act = mp.checked_mul(nb).expect("act_q8 size overflow");
    let need_w = vocab_size
        .checked_mul(nb)
        .and_then(|v| v.checked_mul(Q8_0_BLOCK_BYTES))
        .expect("lm_head weight size overflow");
    assert!(act_q8.len() >= need_act, "act_q8 len {} < {need_act}", act_q8.len());
    assert!(w_bytes.len() >= need_w, "lm_head bytes {} < {need_w}", w_bytes.len());
    assert_eq!(out_lse.len(), mp);
    assert_eq!(out_target_logits.len(), sorted_targets.len());
    for &(tid, pi, slot) in sorted_targets {
        assert!(tid < vocab_size && pi < mp && slot < out_target_logits.len());
    }
    if mp == 0 || vocab_size == 0 {
        return;
    }
    if nb == 0 {
        out_lse.fill((vocab_size as f32).ln());
        out_target_logits.fill(0.0);
        return;
    }

    let row_bytes = nb * Q8_0_BLOCK_BYTES;
    #[allow(unused_variables)]
    let flags = prepare_pack(act_q8, mp, nb, pack);
    #[allow(unused_variables)]
    let pack_ref: &ActPackBuf = pack;
    let partials: Mutex<Vec<(Vec<f32>, Vec<f32>, Vec<(usize, f32)>)>> =
        Mutex::new(Vec::with_capacity(global_pool().num_threads()));

    global_pool().parallel_range(vocab_size, |n_start, n_end| {
        const TILE_V: usize = 256;
        let mut stack_tile: [std::mem::MaybeUninit<f32>; 32 * TILE_V] =
            [std::mem::MaybeUninit::uninit(); 32 * TILE_V];
        let mut heap_tile: Vec<std::mem::MaybeUninit<f32>> = Vec::new();
        let tile_ptr: *mut f32 = if mp <= 32 {
            stack_tile.as_mut_ptr() as *mut f32
        } else {
            heap_tile.resize_with(mp * TILE_V, std::mem::MaybeUninit::uninit);
            heap_tile.as_mut_ptr() as *mut f32
        };

        let mut local_max = vec![f32::NEG_INFINITY; mp];
        let mut local_sum = vec![0.0f32; mp];
        let mut local_hits: Vec<(usize, f32)> = Vec::new();
        let mut t_cur = sorted_targets.partition_point(|&(tid, _, _)| tid < n_start);

        let mut v0 = n_start;
        while v0 < n_end {
            let v1 = (v0 + TILE_V).min(n_end);
            let tw = v1 - v0;
            run_q8_chunk(
                &w_bytes[v0 * row_bytes..v1 * row_bytes],
                act_q8,
                pack_ref,
                tile_ptr,
                mp,
                0,
                tw,
                tw,
                nb,
                flags,
            );
            // SAFETY: `run_q8_chunk` initializes every element in `0..mp * tw`.
            let tile_buf = unsafe { std::slice::from_raw_parts(tile_ptr as *const f32, mp * tw) };

            for pi in 0..mp {
                let row = &tile_buf[pi * tw..(pi + 1) * tw];
                let mut t_max = f32::NEG_INFINITY;
                for &v in row {
                    if v > t_max {
                        t_max = v;
                    }
                }
                let mut t_sum = 0.0f32;
                for &v in row {
                    t_sum += (v - t_max).exp();
                }
                let prev = local_max[pi];
                if prev == f32::NEG_INFINITY {
                    local_max[pi] = t_max;
                    local_sum[pi] = t_sum;
                } else if t_max > prev {
                    local_sum[pi] = local_sum[pi] * (prev - t_max).exp() + t_sum;
                    local_max[pi] = t_max;
                } else {
                    local_sum[pi] += t_sum * (t_max - prev).exp();
                }
            }

            while t_cur < sorted_targets.len() && sorted_targets[t_cur].0 < v1 {
                let (tid, pi, out_slot) = sorted_targets[t_cur];
                local_hits.push((out_slot, tile_buf[pi * tw + (tid - v0)]));
                t_cur += 1;
            }
            v0 = v1;
        }

        partials
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push((local_max, local_sum, local_hits));
    });

    let parts = partials.into_inner().unwrap_or_else(|e| e.into_inner());
    for pi in 0..mp {
        let mut g_max = f32::NEG_INFINITY;
        for (p_max, _, _) in &parts {
            if p_max[pi] > g_max {
                g_max = p_max[pi];
            }
        }
        let mut g_sum = 0.0f32;
        for (p_max, p_sum, _) in &parts {
            if p_max[pi] > f32::NEG_INFINITY {
                g_sum += p_sum[pi] * (p_max[pi] - g_max).exp();
            }
        }
        out_lse[pi] = g_max + g_sum.ln();
    }
    for (_, _, hits) in parts {
        for (slot, val) in hits {
            out_target_logits[slot] = val;
        }
    }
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

    #[test]
    fn test_fused_qkv_and_swiglu_match_separate_gemms() {
        let m = 9usize; // odd M exercises 4-token tiles + scalar tail
        let k = 96usize;
        let nb = k / GROUP_SIZE;
        let q_dim = 66usize; // exercises 2-row + even/odd
        let kv_dim = 33usize;
        let inter = 135usize; // > TILE_N (64) and odd to exercise multiple L1 tiles + tail row

        let make_q4 = |rows: usize, seed: usize| -> Vec<u8> {
            let mut w = vec![0u8; rows * nb * Q4_0_BLOCK_BYTES];
            for row in 0..rows {
                for b in 0..nb {
                    let off = (row * nb + b) * Q4_0_BLOCK_BYTES;
                    let sc: u16 = if (row + b + seed) % 2 == 0 { 0x3000 } else { 0x3200 };
                    w[off..off + 2].copy_from_slice(&sc.to_le_bytes());
                    for j in 0..16 {
                        let lo = ((row * 5 + b * 3 + j + seed) % 15) as u8;
                        let hi = ((row * 7 + b * 11 + j * 3 + seed) % 15) as u8;
                        w[off + 2 + j] = lo | (hi << 4);
                    }
                }
            }
            w
        };

        let mut act = vec![0.0f32; m * k];
        for (i, v) in act.iter_mut().enumerate() {
            *v = (((i * 29 + 7) % 180) as f32 - 90.0) * 0.025;
        }
        let mut act_q8 = Vec::new();
        quantize_activations_q8(&act, m, k, &mut act_q8);

        // 1. Fused QKV vs 3 separate GEMMs
        let wq = make_q4(q_dim, 1);
        let wk = make_q4(kv_dim, 2);
        let wv = make_q4(kv_dim, 3);
        let mut q_f = vec![0.0f32; m * q_dim];
        let mut k_f = vec![0.0f32; m * kv_dim];
        let mut v_f = vec![0.0f32; m * kv_dim];
        let mut pack = ActPackBuf::default();
        gemm_q4_q8_qkv(&wq, &wk, &wv, &act_q8, &mut q_f, &mut k_f, &mut v_f, m, q_dim, kv_dim, k, &mut pack);

        let mut q_r = vec![0.0f32; m * q_dim];
        let mut k_r = vec![0.0f32; m * kv_dim];
        let mut v_r = vec![0.0f32; m * kv_dim];
        gemm_q4_q8(&wq, &act_q8, &mut q_r, m, q_dim, k);
        gemm_q4_q8(&wk, &act_q8, &mut k_r, m, kv_dim, k);
        gemm_q4_q8(&wv, &act_q8, &mut v_r, m, kv_dim, k);

        for i in 0..q_f.len() {
            assert!((q_f[i] - q_r[i]).abs() < 1e-4, "Q mismatch at {i}: {} vs {}", q_f[i], q_r[i]);
        }
        for i in 0..k_f.len() {
            assert!((k_f[i] - k_r[i]).abs() < 1e-4, "K mismatch at {i}: {} vs {}", k_f[i], k_r[i]);
        }
        for i in 0..v_f.len() {
            assert!((v_f[i] - v_r[i]).abs() < 1e-4, "V mismatch at {i}: {} vs {}", v_f[i], v_r[i]);
        }

        // 2. Fused L1-tiled SwiGLU vs separate gate + up + SiLU(gate)*up
        let wg = make_q4(inter, 4);
        let wu = make_q4(inter, 5);
        let mut g_f = vec![0.0f32; m * inter];
        gemm_q4_q8_swiglu(&wg, &wu, &act_q8, &mut g_f, m, inter, k, &mut pack);

        let mut g_r = vec![0.0f32; m * inter];
        let mut u_r = vec![0.0f32; m * inter];
        gemm_q4_q8(&wg, &act_q8, &mut g_r, m, inter, k);
        gemm_q4_q8(&wu, &act_q8, &mut u_r, m, inter, k);
        for i in 0..g_r.len() {
            let ref_val = (g_r[i] / (1.0 + (-g_r[i]).exp())) * u_r[i];
            assert!((g_f[i] - ref_val).abs() < 1e-4, "SwiGLU mismatch at {i}: {} vs {}", g_f[i], ref_val);
        }

        // 3. Fused tiled `gemm_q8_q8_lm_head_lse` vs dense `gemm_q8_q8` + full row_lse
        let vocab = 197usize; // > TILE_V (64) and odd
        let mut w_q8 = vec![0u8; vocab * nb * Q8_0_BLOCK_BYTES];
        for row in 0..vocab {
            for b in 0..nb {
                let off = (row * nb + b) * Q8_0_BLOCK_BYTES;
                w_q8[off..off + 2].copy_from_slice(&0x3000u16.to_le_bytes());
                for j in 0..32 {
                    let v = (((row * 19 + b * 7 + j * 11) % 200) as i32 - 100) as i8;
                    w_q8[off + 2 + j] = v as u8;
                }
            }
        }
        let mut dense = vec![0.0f32; m * vocab];
        gemm_q8_q8(&w_q8, &act_q8, &mut dense, m, vocab, k);
        let mut ref_lse = vec![0.0f32; m];
        for pi in 0..m {
            let row = &dense[pi * vocab..(pi + 1) * vocab];
            let mx = row.iter().copied().fold(f32::NEG_INFINITY, f32::max);
            let sum: f32 = row.iter().map(|&v| (v - mx).exp()).sum();
            ref_lse[pi] = mx + sum.ln();
        }
        let mut targets = vec![(0, 0, 0), (63, 1, 1), (64, 2, 2), (129, 8, 3), (196, 4, 4), (64, 5, 5)];
        targets.sort_unstable_by_key(|t| t.0);
        let mut got_lse = vec![0.0f32; m];
        let mut got_logits = vec![0.0f32; targets.len()];
        gemm_q8_q8_lm_head_lse(&w_q8, &act_q8, m, vocab, k, &mut pack, &targets, &mut got_lse, &mut got_logits);
        for pi in 0..m {
            assert!((got_lse[pi] - ref_lse[pi]).abs() < 1e-4, "lse mismatch at {pi}: {} vs {}", got_lse[pi], ref_lse[pi]);
        }
        for &(tid, pi, slot) in &targets {
            let expected = dense[pi * vocab + tid];
            assert!((got_logits[slot] - expected).abs() < 1e-4, "target logit mismatch at slot {slot}");
        }

        // 4. Reusing `ActPackBuf` across >2x K growth (`nb = 3` -> `nb = 10`, mimicking hidden -> inter down_proj)
        let k_big = 320usize;
        let nb_big = k_big / GROUP_SIZE;
        let n_out = 16usize;
        let mut act_big = vec![0.0f32; m * k_big];
        for (i, v) in act_big.iter_mut().enumerate() {
            *v = (((i * 17 + 3) % 160) as f32 - 80.0) * 0.02;
        }
        let mut act_big_q8 = Vec::new();
        quantize_activations_q8(&act_big, m, k_big, &mut act_big_q8);
        let mut w_big = vec![0u8; n_out * nb_big * Q4_0_BLOCK_BYTES];
        for row in 0..n_out {
            for b in 0..nb_big {
                let off = (row * nb_big + b) * Q4_0_BLOCK_BYTES;
                w_big[off..off + 2].copy_from_slice(&0x3000u16.to_le_bytes());
                for j in 0..16 {
                    w_big[off + 2 + j] = (((row + b + j) % 15) as u8) | ((((row * 3 + b + j) % 15) as u8) << 4);
                }
            }
        }
        let mut out_big = vec![0.0f32; m * n_out];
        let mut ref_big = vec![0.0f32; m * n_out];
        gemm_q4_q8_with_pack(&w_big, &act_big_q8, &mut out_big, m, n_out, k_big, &mut pack);
        gemm_q4_q8_row_chunk_scalar(&w_big, &act_big_q8, ref_big.as_mut_ptr(), m, 0, n_out, n_out, nb_big);
        for i in 0..out_big.len() {
            assert!((out_big[i] - ref_big[i]).abs() < 1e-3, "ActPackBuf growth mismatch at {i}");
        }
    }
}
