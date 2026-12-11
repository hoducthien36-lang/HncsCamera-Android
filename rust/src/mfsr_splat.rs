//! Wronski et al. (SIGGRAPH 2019 — Google Super Res Zoom):
//! Multi-Frame Sub-Pixel Bayer Anisotropic Kernel Splatting!
//! Bypasses single-frame demosaicing on zoomed shots (>= 1.8x, e.g. IMX882 3x Periscope -> 6x-9x)
//! by splatting every raw R/G/B measurement from all burst frames directly onto the zoomed high-res
//! RGB grid using Structure-Tensor Anisotropic Elliptical Gaussian Kernels!

use rayon::prelude::*;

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

#[inline(always)]
fn read_norm_wb(
    raw: &[u8],
    w: usize,
    x: usize,
    y: usize,
    cfa_pattern: i32,
    blk: &[f32; 4],
    white: f32,
    wb: &[f32; 3],
) -> (f32, usize) {
    let off = (y * w + x) * 2;
    let v = u16::from_le_bytes([raw[off], raw[off + 1]]) as f32;
    let b = blk[(y & 1) * 2 + (x & 1)];
    let norm = ((v - b) / (white - b).max(1.0)).max(0.0);
    let ch = cfa_channel(x, y, cfa_pattern);
    (norm * wb[ch], ch)
}

fn estimate_crop_subpixel_shift(
    ref_raw: &[u8],
    alt_raw: &[u8],
    w: usize,
    h: usize,
    cx0: usize,
    cy0: usize,
    cw: usize,
    ch: usize,
) -> (f32, f32) {
    let pw = 96usize.min(cw / 2).max(16);
    let ph = 72usize.min(ch / 2).max(16);
    let sx = ((cw / 2) / pw).max(1);
    let sy = ((ch / 2) / ph).max(1);

    let extract = |raw: &[u8]| -> Vec<f32> {
        let mut p = vec![0.0f32; pw * ph];
        let mut total = 0.0f64;
        for py in 0..ph {
            let y0 = (cy0 + py * sy * 2).min(h - 2);
            for px in 0..pw {
                let x0 = (cx0 + px * sx * 2).min(w - 2);
                let mut sum = 0.0f32;
                for dy in 0..2 {
                    for dx in 0..2 {
                        let off = ((y0 + dy) * w + (x0 + dx)) * 2;
                        sum += u16::from_le_bytes([raw[off], raw[off + 1]]) as f32;
                    }
                }
                let q = sum * 0.25;
                p[py * pw + px] = q;
                total += q as f64;
            }
        }
        let inv_mean = 1.0 / (total / (pw * ph) as f64).max(1.0) as f32;
        for v in &mut p { *v *= inv_mean; }
        p
    };

    let pr = extract(ref_raw);
    let pa = extract(alt_raw);

    let l2 = |dx: isize, dy: isize| -> f32 {
        let mut err = 0.0f32;
        let mut cnt = 0u32;
        for y in 6..(ph - 6) {
            let ay = y as isize + dy;
            if ay < 0 || ay >= ph as isize { continue; }
            for x in 6..(pw - 6) {
                let ax = x as isize + dx;
                if ax < 0 || ax >= pw as isize { continue; }
                let d = pa[ay as usize * pw + ax as usize] - pr[y * pw + x];
                err += d * d;
                cnt += 1;
            }
        }
        if cnt > 16 { err / cnt as f32 } else { f32::MAX }
    };

    let (mut bx, mut by, mut e0) = (0isize, 0isize, f32::MAX);
    for dy in -4..=4isize {
        for dx in -4..=4isize {
            let e = l2(dx, dy);
            if e < e0 { e0 = e; bx = dx; by = dy; }
        }
    }
    let ex_m = l2(bx - 1, by);
    let ex_p = l2(bx + 1, by);
    let ey_m = l2(bx, by - 1);
    let ey_p = l2(bx, by + 1);
    let den_x = ex_m - 2.0 * e0 + ex_p;
    let den_y = ey_m - 2.0 * e0 + ey_p;
    let fx = if den_x > 1e-4 { (0.5 * (ex_m - ex_p) / den_x).clamp(-0.5, 0.5) } else { 0.0 };
    let fy = if den_y > 1e-4 { (0.5 * (ey_m - ey_p) / den_y).clamp(-0.5, 0.5) } else { 0.0 };

    let raw_dx = ((bx as f32 + fx) * (sx * 2) as f32).clamp(-40.0, 40.0);
    let raw_dy = ((by as f32 + fy) * (sy * 2) as f32).clamp(-40.0, 40.0);
    (raw_dx, raw_dy)
}

#[allow(clippy::too_many_arguments)]
pub fn mfsr_bayer_splat_zoom(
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
    out_rgba_f32: &mut [f32],
) -> bool {
    let n_frames = frames.len();
    if n_frames < 2 || raw_w < 32 || raw_h < 32 || out_w < 32 || out_h < 32 {
        return false;
    }
    let expected_bytes = raw_w.saturating_mul(raw_h).saturating_mul(2);
    if frames.iter().any(|f| f.len() < expected_bytes) {
        return false;
    }
    if out_rgba_f32.len() < out_w * out_h * 4 || exp_ratios.len() < n_frames {
        return false;
    }

    let z = zoom.max(1.0);
    let crop_w = ((raw_w as f32 / z).round() as usize).clamp(32, raw_w);
    let crop_h = ((raw_h as f32 / z).round() as usize).clamp(32, raw_h);
    let cx0 = ((raw_w - crop_w) / 2) & !1;
    let cy0 = ((raw_h - crop_h) / 2) & !1;

    let mut shifts = vec![(0.0f32, 0.0f32); n_frames];
    for k in 1..n_frames {
        shifts[k] = estimate_crop_subpixel_shift(frames[0], frames[k], raw_w, raw_h, cx0, cy0, crop_w, crop_h);
    }

    let mut ref_luma = vec![0.0f32; crop_w * crop_h];
    for y in 0..crop_h {
        let row = y * crop_w;
        for x in 0..crop_w {
            let (v, _) = read_norm_wb(frames[0], raw_w, cx0 + x, cy0 + y, cfa_pattern, &black_level, white_level, &wb_gains);
            ref_luma[row + x] = v;
        }
    }

    let scale_x = crop_w as f32 / out_w as f32;
    let scale_y = crop_h as f32 / out_h as f32;

    out_rgba_f32[..out_w * out_h * 4]
        .par_chunks_mut(out_w * 4)
        .enumerate()
        .for_each(|(oy, row_out)| {
            let ry_crop = (oy as f32 + 0.5) * scale_y;
            let ry_raw = cy0 as f32 + ry_crop;
            let ly = (ry_crop as usize).clamp(1, crop_h - 2);

            for ox in 0..out_w {
                let rx_crop = (ox as f32 + 0.5) * scale_x;
                let rx_raw = cx0 as f32 + rx_crop;
                let lx = (rx_crop as usize).clamp(1, crop_w - 2);

                let gx = 0.5 * (ref_luma[ly * crop_w + lx + 1] - ref_luma[ly * crop_w + lx - 1]);
                let gy = 0.5 * (ref_luma[(ly + 1) * crop_w + lx] - ref_luma[(ly - 1) * crop_w + lx]);
                let g_mag = (gx * gx + gy * gy).sqrt();
                let (nx, ny) = if g_mag > 0.015 { (gx / g_mag, gy / g_mag) } else { (1.0, 0.0) };
                let (tx, ty) = (-ny, nx);
                let aniso = (g_mag / (g_mag + 0.06)).clamp(0.0, 1.0);
                let inv_2sig_n2 = 0.5 / (0.82 - 0.30 * aniso).powi(2);
                let inv_2sig_t2 = 0.5 / (0.82 + 0.28 * aniso).powi(2);

                let ref_center = ref_luma[ly * crop_w + lx];
                let sigma_noise = (noise_s * ref_center.max(0.0) + noise_o).max(1e-8).sqrt();

                let mut c_sum = [0.0f32; 3];
                let mut w_sum = [0.0f32; 3];

                for k in 0..n_frames {
                    let ratio = exp_ratios[k].clamp(0.25, 8.0);
                    let (sdx, sdy) = shifts[k];
                    let fx = rx_raw + sdx;
                    let fy = ry_raw + sdy;
                    let ix0_i = (fx.floor() as isize - 1).max(0);
                    let ix1_i = (fx.floor() as isize + 2).min(raw_w as isize - 1);
                    let iy0_i = (fy.floor() as isize - 1).max(0);
                    let iy1_i = (fy.floor() as isize + 2).min(raw_h as isize - 1);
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
                            let kw = (-dn * dn * inv_2sig_n2 - dt * dt * inv_2sig_t2).exp();
                            if kw < 0.02 { continue; }

                            let (val_raw, ch) = read_norm_wb(frames[k], raw_w, px, py, cfa_pattern, &black_level, white_level, &wb_gains);
                            let val = val_raw * ratio;

                            let rob_w = if k == 0 {
                                1.0
                            } else {
                                let rpx = (((px as f32 - sdx).round() as isize & !1) | (px as isize & 1)).clamp(0, raw_w as isize - 1) as usize;
                                let rpy = (((py as f32 - sdy).round() as isize & !1) | (py as isize & 1)).clamp(0, raw_h as isize - 1) as usize;
                                let (ref_same, _) = read_norm_wb(frames[0], raw_w, rpx, rpy, cfa_pattern, &black_level, white_level, &wb_gains);
                                if ratio > 1.45 && ref_same > 0.85 {
                                    2.5
                                } else {
                                    let diff = (val - ref_same).abs();
                                    let r = diff / (sigma_noise * 4.5 + 0.04);
                                    1.0 / (1.0 + r * r * r * r)
                                }
                            };

                            let w_total = kw * rob_w * frame_var_w;
                            c_sum[ch] += val * w_total;
                            w_sum[ch] += w_total;
                        }
                    }
                }

                let dst = ox * 4;
                let g_out = if w_sum[1] > 1e-5 { c_sum[1] / w_sum[1] } else { ref_center };
                row_out[dst]     = if w_sum[0] > 1e-5 { c_sum[0] / w_sum[0] } else { g_out };
                row_out[dst + 1] = g_out;
                row_out[dst + 2] = if w_sum[2] > 1e-5 { c_sum[2] / w_sum[2] } else { g_out };
                row_out[dst + 3] = 1.0;
            }
        });

    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_mfsr_bayer_splat_produces_clean_rgb() {
        let (w, h) = (64usize, 64usize);
        let mut raw = vec![0u8; w * h * 2];
        for y in 0..h {
            for x in 0..w {
                let u = 500u16.to_le_bytes();
                let off = (y * w + x) * 2;
                raw[off] = u[0];
                raw[off + 1] = u[1];
            }
        }
        let frames: Vec<&[u8]> = vec![&raw, &raw, &raw];
        let ratios = [1.0f32, 1.0, 1.0];
        let mut out = vec![0.0f32; 64 * 64 * 4];
        assert!(mfsr_bayer_splat_zoom(
            &frames, &ratios, w, h, 0, [64.0; 4], 1023.0, [1.0, 1.0, 1.0],
            0.001, 0.0001, 2.0, 64, 64, &mut out
        ));
        let r = out[32 * 64 * 4 + 32 * 4];
        let g = out[32 * 64 * 4 + 32 * 4 + 1];
        let b = out[32 * 64 * 4 + 32 * 4 + 2];
        assert!((r - g).abs() < 1e-3 && (b - g).abs() < 1e-3 && g > 0.4);
    }
}
