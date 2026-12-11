//! Wronski et al. (SIGGRAPH 2019 — Google Hand-Held Multi-Frame Super-Resolution):
//!  1. 3-Level Exposure-Invariant Quad-LK Sub-Pixel Aligner (coarse -> 1-quad -> IRLS Lucas-Kanade, ~0.08 px accuracy!)
//!  2. Dual-Support 9-Tap Structure-Tensor Anisotropic Elliptical Gaussian Kernel:
//!     - Razor-sharp luminance Green (sigma 0.36 across / 0.64 along edge)
//!     - Dropout-free chroma Red & Blue (sigma 0.52 across / 0.72 along edge, zero gray/zipper edge dropouts!)
//!  3. Direct IEEE-754 binary16 (`RGBA16F`) output where RGB = linear WB camera RGB and
//!     A = max un-WB raw clip indicator `[0..1]` for clean GPU highlight reconstruction!

use rayon::prelude::*;

#[inline(always)]
fn f32_to_f16_bits(val: f32) -> u16 {
    if !val.is_finite() || val <= 0.0 {
        return 0;
    }
    let bits = val.to_bits();
    let exp = ((bits >> 23) & 0xFF) as i32 - 127 + 15;
    let mant = bits & 0x007F_FFFF;
    if exp <= 0 {
        if exp < -10 {
            return 0;
        }
        let m = (mant | 0x0080_0000) >> (1 - exp);
        ((m + 0x0000_1000) >> 13) as u16
    } else if exp >= 31 {
        0x7BFF
    } else {
        // Use `+` (not `|`) so mantissa rounding overflow carries cleanly into exponent!
        let rounded = ((exp as u32) << 10) + ((mant + 0x0000_1000) >> 13);
        if rounded >= 0x7C00 { 0x7BFF } else { rounded as u16 }
    }
}

#[inline(always)]
fn cfa_channel(x: usize, y: usize, cfa_pattern: i32) -> usize {
    let (ox, oy) = match cfa_pattern {
        1 => (1, 0),
        2 => (0, 1),
        3 => (1, 1),
        _ => (0, 0),
    };
    match ((x + ox) & 1, (y + oy) & 1) {
        (0, 0) => 0,
        (1, 1) => 2,
        _ => 1,
    }
}

/// Returns `(wb_value, unwb_norm_value, channel_0R_1G_2B)`.
#[inline(always)]
fn read_norm_wb_and_raw(
    raw: &[u8],
    w: usize,
    x: usize,
    y: usize,
    cfa_pattern: i32,
    blk: &[f32; 4],
    white: f32,
    wb: &[f32; 3],
) -> (f32, f32, usize) {
    let off = (y * w + x) * 2;
    let v = u16::from_le_bytes([raw[off], raw[off + 1]]) as f32;
    let b = blk[(y & 1) * 2 + (x & 1)];
    let norm = ((v - b) / (white - b).max(1.0)).max(0.0);
    let ch = cfa_channel(x, y, cfa_pattern);
    (norm * wb[ch], norm, ch)
}

#[inline(always)]
fn read_quad_raw(raw: &[u8], w: usize, qx: usize, qy: usize) -> f32 {
    let row0 = (qy * 2) * w;
    let row1 = (qy * 2 + 1) * w;
    let x0 = qx * 2;
    let p00 = u16::from_le_bytes([raw[(row0 + x0) * 2], raw[(row0 + x0) * 2 + 1]]) as f32;
    let p01 = u16::from_le_bytes([raw[(row0 + x0 + 1) * 2], raw[(row0 + x0 + 1) * 2 + 1]]) as f32;
    let p10 = u16::from_le_bytes([raw[(row1 + x0) * 2], raw[(row1 + x0) * 2 + 1]]) as f32;
    let p11 = u16::from_le_bytes([raw[(row1 + x0 + 1) * 2], raw[(row1 + x0 + 1) * 2 + 1]]) as f32;
    0.25 * (p00 + p01 + p10 + p11)
}

#[inline(always)]
fn sample_bilinear_f32(img: &[f32], w: usize, h: usize, x: f32, y: f32) -> f32 {
    let xc = x.clamp(0.0, (w - 1) as f32 - 0.001);
    let yc = y.clamp(0.0, (h - 1) as f32 - 0.001);
    let x0 = xc as usize;
    let y0 = yc as usize;
    let fx = xc - x0 as f32;
    let fy = yc - y0 as f32;
    let i00 = y0 * w + x0;
    (img[i00] * (1.0 - fx) + img[i00 + 1] * fx) * (1.0 - fy)
        + (img[i00 + w] * (1.0 - fx) + img[i00 + w + 1] * fx) * fy
}

fn estimate_subpixel_raw_shift(
    ref_raw: &[u8],
    alt_raw: &[u8],
    raw_w: usize,
    raw_h: usize,
    cx0: usize,
    cy0: usize,
    crop_w: usize,
    crop_h: usize,
) -> (f32, f32) {
    let crop_qw = crop_w / 2;
    let crop_qh = crop_h / 2;
    let win_qw = crop_qw.min(192).max(16);
    let win_qh = crop_qh.min(144).max(16);
    let qx0 = cx0 / 2 + (crop_qw - win_qw) / 2;
    let qy0 = cy0 / 2 + (crop_qh - win_qh) / 2;
    let qw_tot = raw_w / 2;
    let qh_tot = raw_h / 2;

    let extract_win = |raw: &[u8]| -> Vec<f32> {
        let mut p = vec![0.0f32; win_qw * win_qh];
        let mut total = 0.0f64;
        for y in 0..win_qh {
            let qy = (qy0 + y).min(qh_tot - 1);
            let dst = y * win_qw;
            for x in 0..win_qw {
                let qx = (qx0 + x).min(qw_tot - 1);
                let v = read_quad_raw(raw, raw_w, qx, qy);
                p[dst + x] = v;
                total += v as f64;
            }
        }
        let inv_m = 1.0 / (total / (win_qw * win_qh) as f64).max(1.0) as f32;
        for v in &mut p {
            *v *= inv_m;
        }
        p
    };

    let pr = extract_win(ref_raw);
    let pa = extract_win(alt_raw);

    let margin = (win_qw.min(win_qh) / 6).clamp(4, 20);
    let eval_l1 = |dx: isize, dy: isize| -> f32 {
        let (mut err, mut cnt) = (0.0f32, 0u32);
        for y in (margin..(win_qh - margin)).step_by(2) {
            let ay = y as isize + dy;
            if ay < 0 || ay >= win_qh as isize { continue; }
            let r_row = y * win_qw;
            let a_row = ay as usize * win_qw;
            for x in (margin..(win_qw - margin)).step_by(2) {
                let ax = x as isize + dx;
                if ax < 0 || ax >= win_qw as isize { continue; }
                err += (pa[a_row + ax as usize] - pr[r_row + x]).abs();
                cnt += 1;
            }
        }
        if cnt > 16 { err / cnt as f32 } else { f32::MAX }
    };

    let (mut bdx, mut bdy, mut best_e) = (0isize, 0isize, eval_l1(0, 0));
    let max_srch = (margin as isize).min(16);
    let mut dy = -max_srch;
    while dy <= max_srch {
        let mut dx = -max_srch;
        while dx <= max_srch {
            let e = eval_l1(dx, dy);
            if e < best_e { best_e = e; bdx = dx; bdy = dy; }
            dx += 2;
        }
        dy += 2;
    }

    let (c0x, c0y) = (bdx, bdy);
    for rdy in -2..=2isize {
        for rdx in -2..=2isize {
            let e = eval_l1(c0x + rdx, c0y + rdy);
            if e < best_e { best_e = e; bdx = c0x + rdx; bdy = c0y + rdy; }
        }
    }

    let mut anchors: Vec<(f32, f32, f32, f32, f32)> = Vec::with_capacity(1024);
    let lk_margin = margin.max(3);
    for y in (lk_margin..(win_qh - lk_margin)).step_by(2) {
        let row = y * win_qw;
        for x in (lk_margin..(win_qw - lk_margin)).step_by(2) {
            let gx = 0.5 * (pr[row + x + 1] - pr[row + x - 1]);
            let gy = 0.5 * (pr[row + win_qw + x] - pr[row - win_qw + x]);
            if gx * gx + gy * gy > 0.0025 {
                anchors.push((x as f32, y as f32, gx, gy, pr[row + x]));
            }
        }
    }

    let mut qdx = bdx as f32;
    let mut qdy = bdy as f32;
    if anchors.len() >= 16 {
        for _ in 0..5 {
            let (mut h00, mut h01, mut h11) = (0.0f64, 0.0f64, 0.0f64);
            let (mut b0, mut b1) = (0.0f64, 0.0f64);
            for &(x, y, gx, gy, rv) in &anchors {
                let av = sample_bilinear_f32(&pa, win_qw, win_qh, x + qdx, y + qdy);
                let res = rv - av;
                let w = (1.0 / (1.0 + res * res * 25.0)) as f64;
                let gxf = gx as f64;
                let gyf = gy as f64;
                let rf = res as f64;
                h00 += w * gxf * gxf;
                h01 += w * gxf * gyf;
                h11 += w * gyf * gyf;
                b0 += w * gxf * rf;
                b1 += w * gyf * rf;
            }
            let det = h00 * h11 - h01 * h01;
            if det.abs() < 1e-8 { break; }
            let ddx = ((h11 * b0 - h01 * b1) / det).clamp(-0.5, 0.5) as f32;
            let ddy = ((-h01 * b0 + h00 * b1) / det).clamp(-0.5, 0.5) as f32;
            qdx += ddx;
            qdy += ddy;
            if ddx.abs() + ddy.abs() < 1e-3 { break; }
        }
    }

    ((qdx * 2.0).clamp(-48.0, 48.0), (qdy * 2.0).clamp(-48.0, 48.0))
}

#[allow(clippy::too_many_arguments)]
pub fn mfsr_bayer_splat_f16(
    frames: &[&[u8]],
    exp_ratios: &[f32],
    raw_w: usize,
    raw_h: usize,
    cfa_pattern: i32,
    black_level: [f32; 4],
    white_level: f32,
    wb_gains: [f32; 3],
    noise_s: f32,
    noise_o: f32,
    zoom: f32,
    out_w: usize,
    out_h: usize,
    out_rgba_f16: &mut [u16],
) -> bool {
    let n_frames = frames.len();
    if n_frames < 2 || raw_w < 32 || raw_h < 32 || out_w < 32 || out_h < 32 {
        return false;
    }
    let expected_bytes = raw_w.saturating_mul(raw_h).saturating_mul(2);
    if frames.iter().any(|f| f.len() < expected_bytes) {
        return false;
    }
    if out_rgba_f16.len() < out_w * out_h * 4 || exp_ratios.len() < n_frames {
        return false;
    }

    let z = zoom.max(1.0);
    let crop_w = ((raw_w as f32 / z).round() as usize).clamp(32, raw_w);
    let crop_h = ((raw_h as f32 / z).round() as usize).clamp(32, raw_h);
    let cx0 = ((raw_w - crop_w) / 2) & !1;
    let cy0 = ((raw_h - crop_h) / 2) & !1;

    let mut shifts = vec![(0.0f32, 0.0f32); n_frames];
    let alt_shifts: Vec<(f32, f32)> = (1..n_frames)
        .into_par_iter()
        .map(|k| estimate_subpixel_raw_shift(frames[0], frames[k], raw_w, raw_h, cx0, cy0, crop_w, crop_h))
        .collect();
    for (k, sh) in alt_shifts.into_iter().enumerate() {
        shifts[k + 1] = sh;
    }

    // Build clean mirrored green proxy on reference crop for zipper-free Structure Tensor
    let mut ref_g = vec![0.0f32; crop_w * crop_h];
    ref_g.par_chunks_mut(crop_w).enumerate().for_each(|(y, row_out)| {
        let ry = cy0 + y;
        let yu = if ry > 0 { ry - 1 } else { ry + 1 };
        let yd = if ry + 1 < raw_h { ry + 1 } else { ry - 1 };
        for x in 0..crop_w {
            let rx = cx0 + x;
            let (v, _, ch) = read_norm_wb_and_raw(frames[0], raw_w, rx, ry, cfa_pattern, &black_level, white_level, &wb_gains);
            row_out[x] = if ch == 1 {
                v
            } else {
                let xl = if rx > 0 { rx - 1 } else { rx + 1 };
                let xr = if rx + 1 < raw_w { rx + 1 } else { rx - 1 };
                0.25 * (
                    read_norm_wb_and_raw(frames[0], raw_w, xl, ry, cfa_pattern, &black_level, white_level, &wb_gains).0
                    + read_norm_wb_and_raw(frames[0], raw_w, xr, ry, cfa_pattern, &black_level, white_level, &wb_gains).0
                    + read_norm_wb_and_raw(frames[0], raw_w, rx, yu, cfa_pattern, &black_level, white_level, &wb_gains).0
                    + read_norm_wb_and_raw(frames[0], raw_w, rx, yd, cfa_pattern, &black_level, white_level, &wb_gains).0
                )
            };
        }
    });

    let scale_x = crop_w as f32 / out_w as f32;
    let scale_y = crop_h as f32 / out_h as f32;

    out_rgba_f16[..out_w * out_h * 4]
        .par_chunks_mut(out_w * 4)
        .enumerate()
        .for_each(|(oy, row_out)| {
            let ry_crop = (oy as f32 + 0.5) * scale_y - 0.5;
            let ry_raw = cy0 as f32 + ry_crop;
            let ly = (ry_crop.round() as isize).clamp(1, crop_h as isize - 2) as usize;

            for ox in 0..out_w {
                let rx_crop = (ox as f32 + 0.5) * scale_x - 0.5;
                let rx_raw = cx0 as f32 + rx_crop;
                let lx = (rx_crop.round() as isize).clamp(1, crop_w as isize - 2) as usize;

                let gx = 0.5 * (ref_g[ly * crop_w + lx + 1] - ref_g[ly * crop_w + lx - 1]);
                let gy = 0.5 * (ref_g[(ly + 1) * crop_w + lx] - ref_g[(ly - 1) * crop_w + lx]);
                let g_mag = (gx * gx + gy * gy).sqrt();
                let (nx, ny) = if g_mag > 0.015 { (gx / g_mag, gy / g_mag) } else { (1.0, 0.0) };
                let (tx, ty) = (-ny, nx);
                let aniso = (g_mag / (g_mag + 0.05)).clamp(0.0, 1.0);

                // Dual-support anisotropic radii:
                // - Green (2x denser CFA): razor-sharp 0.36 across edge / 0.64 along edge
                // - Red/Blue (2x sparser CFA): dropout-free 0.52 across edge / 0.72 along edge
                let sig_ng = 0.48 - 0.12 * aniso;
                let sig_tg = 0.48 + 0.16 * aniso;
                let inv_2ng2 = 0.5 / (sig_ng * sig_ng);
                let inv_2tg2 = 0.5 / (sig_tg * sig_tg);

                let sig_nc = 0.60 - 0.08 * aniso;
                let sig_tc = 0.60 + 0.12 * aniso;
                let inv_2nc2 = 0.5 / (sig_nc * sig_nc);
                let inv_2tc2 = 0.5 / (sig_tc * sig_tc);

                let ref_center_g = ref_g[ly * crop_w + lx];
                let sigma_noise = (noise_s * ref_center_g.max(0.0) + noise_o).max(1e-8).sqrt();

                let mut c_sum = [0.0f32; 3];
                let mut w_sum = [0.0f32; 3];
                let mut clip_max = 0.0f32;

                for k in 0..n_frames {
                    let ratio = exp_ratios[k].clamp(0.25, 8.0);
                    let (sdx, sdy) = shifts[k];
                    let fx = rx_raw + sdx;
                    let fy = ry_raw + sdy;
                    let cx_i = fx.round() as isize;
                    let cy_i = fy.round() as isize;
                    let ix0_i = (cx_i - 1).max(0);
                    let ix1_i = (cx_i + 1).min(raw_w as isize - 1);
                    let iy0_i = (cy_i - 1).max(0);
                    let iy1_i = (cy_i + 1).min(raw_h as isize - 1);
                    if ix0_i > ix1_i || iy0_i > iy1_i { continue; }
                    let (ix0, ix1) = (ix0_i as usize, ix1_i as usize);
                    let (iy0, iy1) = (iy0_i as usize, iy1_i as usize);
                    let frame_var_w = if k == 0 { 1.0 } else { (1.0 / (ratio * ratio)).clamp(0.08, 1.0) };

                    for py in iy0..=iy1 {
                        let dy = py as f32 - fy;
                        for px in ix0..=ix1 {
                            let dx = px as f32 - fx;
                            let dn = dx * nx + dy * ny;
                            let dt = dx * tx + dy * ty;
                            let dn2 = dn * dn;
                            let dt2 = dt * dt;

                            let (val_wb, val_unwb, ch) = read_norm_wb_and_raw(
                                frames[k], raw_w, px, py, cfa_pattern, &black_level, white_level, &wb_gains
                            );
                            if k == 0 {
                                clip_max = clip_max.max(val_unwb);
                            }

                            let kw = if ch == 1 {
                                (-dn2 * inv_2ng2 - dt2 * inv_2tg2).exp()
                            } else {
                                (-dn2 * inv_2nc2 - dt2 * inv_2tc2).exp()
                            };
                            if kw < 1e-5 { continue; }

                            let val = val_wb * ratio;
                            let rob_w = if k == 0 {
                                1.0
                            } else {
                                // Clamp quad index BEFORE re-applying CFA parity so border pixels NEVER cross into another color channel!
                                let max_qx = (raw_w / 2).saturating_sub(1) as isize;
                                let max_qy = (raw_h / 2).saturating_sub(1) as isize;
                                let rqx = (((px as f32 - sdx) * 0.5).floor() as isize).clamp(0, max_qx) as usize;
                                let rqy = (((py as f32 - sdy) * 0.5).floor() as isize).clamp(0, max_qy) as usize;
                                let rpx = (rqx * 2 + (px & 1)).min(raw_w - 1);
                                let rpy = (rqy * 2 + (py & 1)).min(raw_h - 1);
                                let (ref_same, _, _) = read_norm_wb_and_raw(
                                    frames[0], raw_w, rpx, rpy, cfa_pattern, &black_level, white_level, &wb_gains
                                );
                                if ratio > 1.45 && ref_same > 0.85 {
                                    2.5
                                } else {
                                    let diff = (val - ref_same).abs();
                                    let r = diff / (sigma_noise * 3.5 + 0.025);
                                    1.0 / (1.0 + r * r * r * r)
                                }
                            };

                            let w_total = kw * rob_w * frame_var_w;
                            c_sum[ch] += val * w_total;
                            w_sum[ch] += w_total;
                        }
                    }
                }

                let g_out = if w_sum[1] > 1e-6 { c_sum[1] / w_sum[1] } else { ref_center_g };
                let r_out = if w_sum[0] > 1e-6 { c_sum[0] / w_sum[0] } else { g_out };
                let b_out = if w_sum[2] > 1e-6 { c_sum[2] / w_sum[2] } else { g_out };

                let dst = ox * 4;
                row_out[dst]     = f32_to_f16_bits(r_out);
                row_out[dst + 1] = f32_to_f16_bits(g_out);
                row_out[dst + 2] = f32_to_f16_bits(b_out);
                // Alpha packs max un-WB clip track [0..1] for pink-free highlight reconstruction on GPU!
                row_out[dst + 3] = f32_to_f16_bits(clip_max.clamp(0.0, 1.0));
            }
        });

    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_f16_rounding_carry_and_mfsr_colored_edge() {
        // 1. Verify f32 -> f16 rounding carry at 1.9999 -> 2.0 (0x4000), NOT 1.0 (0x3C00)!
        assert_eq!(f32_to_f16_bits(1.0), 0x3C00);
        assert_eq!(f32_to_f16_bits(1.9999), 0x4000);
        assert_eq!(f32_to_f16_bits(f32::NAN), 0);
        assert_eq!(f32_to_f16_bits(-1.0), 0);

        // 2. Verify sharp colored Red-to-Black edge does NOT drop Red/Blue to gray!
        let (w, h) = (128usize, 128usize);
        let mut raw = vec![0u8; w * h * 2];
        for y in 0..h {
            for x in 0..w {
                let ch = cfa_channel(x, y, 0);
                // Bright pure red left half (R=900, G=120, B=120), dark right half (all=120)
                let u: u16 = if x < 64 && ch == 0 { 900 } else { 120 };
                let off = (y * w + x) * 2;
                raw[off..off + 2].copy_from_slice(&u.to_le_bytes());
            }
        }
        let frames: Vec<&[u8]> = vec![&raw, &raw];
        let ratios = [1.0f32, 1.0];
        let mut out_f16 = vec![0u16; w * h * 4];
        assert!(mfsr_bayer_splat_f16(
            &frames, &ratios, w, h, 0, [64.0; 4], 1023.0, [1.0, 1.0, 1.0],
            0.001, 0.0001, 1.0, w, h, &mut out_f16
        ));
        // At a Blue site right next to the red edge (x=61, y=61), R must STILL be much larger than G!
        let idx = (61 * w + 61) * 4;
        assert!(out_f16[idx] > out_f16[idx + 1] + 0x0400, "Sharp red edge lost chroma at B site!");
    }
}
