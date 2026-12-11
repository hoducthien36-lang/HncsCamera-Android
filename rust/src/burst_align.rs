//! 2-Level Exposure-Invariant Bayer Burst Aligner with Texture-Gated Global Consensus:
//!  - Level 1: Global coarse search on mean-normalized 128x96 proxy
//!  - Level 1.5: Exact 1-quad (2 raw px) global shift solved across the top-12 highest-gradient
//!    textured tiles (completely immune to flat walls / curtains / dark regions!)
//!  - Level 2: Per-tile 8x6 local refinement (±3 quads around global), accepted ONLY if the
//!    tile has strong real texture AND beats global L1 error by >= 10%.

use rayon::prelude::*;

pub const PROXY_W: usize = 128;
pub const PROXY_H: usize = 96;
pub const TILE_X: usize = 8;
pub const TILE_Y: usize = 6;

pub struct GrayProxy {
    pub data: Vec<f32>,
    pub quad_step_x: usize,
    pub quad_step_y: usize,
}

#[inline(always)]
fn read_u16_le(bytes: &[u8], off: usize) -> f32 {
    u16::from_le_bytes([bytes[off], bytes[off + 1]]) as f32
}

#[inline(always)]
fn read_quad_mean(bayer: &[u8], stride: usize, qx: usize, qy: usize) -> f32 {
    let row0 = (qy * 2) * stride;
    let row1 = (qy * 2 + 1) * stride;
    let x0 = qx * 2;
    0.25 * (
        read_u16_le(bayer, row0 + x0 * 2)
        + read_u16_le(bayer, row0 + (x0 + 1) * 2)
        + read_u16_le(bayer, row1 + x0 * 2)
        + read_u16_le(bayer, row1 + (x0 + 1) * 2)
    )
}

pub fn extract_normalized_proxy(bayer: &[u8], width: usize, height: usize) -> Option<(GrayProxy, f32)> {
    if width < 8 || height < 8 || bayer.len() < width * height * 2 {
        return None;
    }
    let stride = width * 2;
    let qw = width / 2;
    let qh = height / 2;
    let step_x = (qw / PROXY_W).max(1);
    let step_y = (qh / PROXY_H).max(1);
    let mut data = vec![0.0f32; PROXY_W * PROXY_H];
    let mut sum = 0.0f64;

    for py in 0..PROXY_H {
        let qy = (py * step_y).min(qh - 1);
        let dst = py * PROXY_W;
        for px in 0..PROXY_W {
            let qx = (px * step_x).min(qw - 1);
            let q = read_quad_mean(bayer, stride, qx, qy);
            data[dst + px] = q;
            sum += q as f64;
        }
    }

    let mean = (sum / (PROXY_W * PROXY_H) as f64).max(1.0) as f32;
    let inv_mean = 1.0 / mean;
    for v in &mut data {
        *v *= inv_mean;
    }

    Some((GrayProxy { data, quad_step_x: step_x, quad_step_y: step_y }, inv_mean))
}

struct TilePatch {
    cx: usize,
    cy: usize,
    ref_vals: [f32; 64],
    texture_energy: f32,
}

#[inline]
fn eval_patch_l1(
    patch: &TilePatch,
    alt_bayer: &[u8],
    stride: usize,
    qw: usize,
    qh: usize,
    alt_inv_mean: f32,
    qdx: i32,
    qdy: i32,
) -> f32 {
    let mut err = 0.0f32;
    let mut i = 0;
    for py in 0..8 {
        let aqy = (patch.cy as i32 - 8 + py as i32 * 2 + qdy).clamp(0, qh as i32 - 1) as usize;
        for px in 0..8 {
            let aqx = (patch.cx as i32 - 8 + px as i32 * 2 + qdx).clamp(0, qw as i32 - 1) as usize;
            let av = read_quad_mean(alt_bayer, stride, aqx, aqy) * alt_inv_mean;
            err += (av - patch.ref_vals[i]).abs();
            i += 1;
        }
    }
    err
}

pub fn compute_motion_field_rgba(
    ref_bayer: &[u8],
    alt_bayer: &[u8],
    width: usize,
    height: usize,
    out_rgba: &mut [u8],
) -> bool {
    if out_rgba.len() < TILE_X * TILE_Y * 4 || width < 64 || height < 64 {
        return false;
    }
    let (Some((ref_p, ref_inv_mean)), Some((alt_p, alt_inv_mean))) = (
        extract_normalized_proxy(ref_bayer, width, height),
        extract_normalized_proxy(alt_bayer, width, height),
    ) else {
        return false;
    };

    // --- Level 1: Coarse Global L2 Search on 128x96 Proxy ---
    let proxy_l2 = |dx: i32, dy: i32| -> f32 {
        let (mut err, mut cnt) = (0.0f32, 0u32);
        for y in (12..(PROXY_H - 12)).step_by(2) {
            let ay = y as i32 + dy;
            if !(0..PROXY_H as i32).contains(&ay) { continue; }
            let (r_row, a_row) = (y * PROXY_W, ay as usize * PROXY_W);
            for x in (16..(PROXY_W - 16)).step_by(2) {
                let ax = x as i32 + dx;
                if !(0..PROXY_W as i32).contains(&ax) { continue; }
                let d = alt_p.data[a_row + ax as usize] - ref_p.data[r_row + x];
                err += d * d;
                cnt += 1;
            }
        }
        if cnt > 16 { err / cnt as f32 } else { f32::MAX }
    };

    let (mut best_px, mut best_py, mut best_err) = (0i32, 0i32, f32::MAX);
    for dy in -4..=4 {
        for dx in -4..=4 {
            let e = proxy_l2(dx, dy);
            if e < best_err { best_err = e; best_px = dx; best_py = dy; }
        }
    }
    let init_qx = (best_px * ref_p.quad_step_x as i32).clamp(-24, 24);
    let init_qy = (best_py * ref_p.quad_step_y as i32).clamp(-24, 24);

    // Pre-extract 48 tile patches + measure each tile's real edge gradient energy
    let stride = width * 2;
    let qw = width / 2;
    let qh = height / 2;
    let tile_qw = (qw / TILE_X).max(16);
    let tile_qh = (qh / TILE_Y).max(16);

    let patches: Vec<TilePatch> = (0..(TILE_X * TILE_Y))
        .map(|tid| {
            let tx = tid % TILE_X;
            let ty = tid / TILE_X;
            let cx = (tx * tile_qw + tile_qw / 2).clamp(12, qw.saturating_sub(13));
            let cy = (ty * tile_qh + tile_qh / 2).clamp(12, qh.saturating_sub(13));
            let mut ref_vals = [0.0f32; 64];
            let mut idx = 0;
            for py in 0..8 {
                let qy = cy - 8 + py * 2;
                for px in 0..8 {
                    let qx = cx - 8 + px * 2;
                    ref_vals[idx] = read_quad_mean(ref_bayer, stride, qx, qy) * ref_inv_mean;
                    idx += 1;
                }
            }
            let mut grad_sum = 0.0f32;
            for py in 0..7 {
                for px in 0..7 {
                    let c = ref_vals[py * 8 + px];
                    grad_sum += (ref_vals[py * 8 + px + 1] - c).abs() + (ref_vals[(py + 1) * 8 + px] - c).abs();
                }
            }
            TilePatch { cx, cy, ref_vals, texture_energy: grad_sum / 98.0 }
        })
        .collect();

    // --- Level 1.5: Rock-Solid Exact 1-Quad Global Shift on Top-12 Most-Textured Tiles ---
    let mut ranked: Vec<usize> = (0..patches.len()).collect();
    ranked.sort_by(|&a, &b| patches[b].texture_energy.total_cmp(&patches[a].texture_energy));
    let anchors = &ranked[..ranked.len().min(12)];

    let global_l1 = |qdx: i32, qdy: i32| -> f32 {
        let mut total = 0.0f32;
        for &tid in anchors {
            total += eval_patch_l1(&patches[tid], alt_bayer, stride, qw, qh, alt_inv_mean, qdx, qdy);
        }
        total
    };

    let (mut gqx, mut gqy, mut ge) = (init_qx, init_qy, global_l1(init_qx, init_qy));
    let e0 = global_l1(0, 0);
    if e0 < ge { ge = e0; gqx = 0; gqy = 0; }
    let (s0x, s0y) = (gqx, gqy);
    for dy in (-10..=10).step_by(2) {
        for dx in (-10..=10).step_by(2) {
            let qx = (s0x + dx).clamp(-31, 31);
            let qy = (s0y + dy).clamp(-31, 31);
            let e = global_l1(qx, qy);
            if e < ge { ge = e; gqx = qx; gqy = qy; }
        }
    }
    let (f0x, f0y) = (gqx, gqy);
    for dy in -2..=2 {
        for dx in -2..=2 {
            let qx = (f0x + dx).clamp(-31, 31);
            let qy = (f0y + dy).clamp(-31, 31);
            let e = global_l1(qx, qy);
            if e < ge { ge = e; gqx = qx; gqy = qy; }
        }
    }

    // --- Level 2: Texture-Gated Local 8x6 Tile Refinement (±3 quads around global!) ---
    let tile_results: Vec<(u8, u8)> = patches
        .par_iter()
        .map(|patch| {
            let (mut bx, mut by) = (gqx, gqy);
            // Low-texture flat tiles (walls/curtains) snap cleanly to rock-solid global shift!
            if patch.texture_energy >= 0.035 {
                let base_e = eval_patch_l1(patch, alt_bayer, stride, qw, qh, alt_inv_mean, gqx, gqy);
                let mut best_local = base_e;
                for dy in -3..=3 {
                    for dx in -3..=3 {
                        if dx == 0 && dy == 0 { continue; }
                        let qx = (gqx + dx).clamp(-31, 31);
                        let qy = (gqy + dy).clamp(-31, 31);
                        let e = eval_patch_l1(patch, alt_bayer, stride, qw, qh, alt_inv_mean, qx, qy);
                        if e < best_local {
                            best_local = e;
                            bx = qx;
                            by = qy;
                        }
                    }
                }
                // Require at least 10% real error reduction to deviate from global shift
                if best_local > base_e * 0.90 {
                    bx = gqx;
                    by = gqy;
                }
            }

            let enc_x = (((bx as f32 + 32.0) / 64.0).clamp(0.0, 1.0) * 255.0).round() as u8;
            let enc_y = (((by as f32 + 32.0) / 64.0).clamp(0.0, 1.0) * 255.0).round() as u8;
            (enc_x, enc_y)
        })
        .collect();

    for (i, (ex, ey)) in tile_results.into_iter().enumerate() {
        let o = i * 4;
        out_rgba[o] = ex;
        out_rgba[o + 1] = ey;
        out_rgba[o + 2] = 0;
        out_rgba[o + 3] = 255;
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_exact_fine_quad_shift_and_minus_2ev_bracket() {
        let (w, h) = (1024usize, 768usize);
        let (mut f0, mut f1) = (vec![0u8; w * h * 2], vec![0u8; w * h * 2]);
        let pat = |x: usize, y: usize| -> u16 {
            let fx = (x as f32 * 0.13).sin();
            let fy = (y as f32 * 0.17).cos();
            let fxy = ((x + y) as f32 * 0.09).sin();
            (500.0 + 250.0 * (fx * fy + 0.5 * fxy)).clamp(80.0, 960.0) as u16
        };
        for y in 0..h {
            for x in 0..w {
                let idx = (y * w + x) * 2;
                f0[idx..idx + 2].copy_from_slice(&pat(x, y).to_le_bytes());
                let sx = (x as isize - 6).clamp(0, w as isize - 1) as usize;
                let sy = (y as isize + 4).clamp(0, h as isize - 1) as usize;
                f1[idx..idx + 2].copy_from_slice(&(pat(sx, sy) / 4).to_le_bytes());
            }
        }
        let mut out = vec![0u8; TILE_X * TILE_Y * 4];
        assert!(compute_motion_field_rgba(&f0, &f1, w, h, &mut out));
        let center_i = (3 * TILE_X + 4) * 4;
        let rec_x = ((out[center_i] as f32 / 255.0) * 64.0 - 32.0).round() as i32;
        let rec_y = ((out[center_i + 1] as f32 / 255.0) * 64.0 - 32.0).round() as i32;
        assert_eq!((rec_x, rec_y), (3, -2), "Expected exact 1-quad shift (+3, -2), got ({rec_x}, {rec_y})");
    }
}
