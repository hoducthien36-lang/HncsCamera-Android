//! PS/ACR-Grade Blind Radial Lateral Chromatic Aberration Estimator.
//! Uses L2-normalized 1D radial first-derivative Lucas-Kanade Gauss-Newton alignment on
//! outer-ring edges to solve `(k_r, k_b)` where warping `pos' = center + (pos - center)*(1 + k * r^2)`
//! aligns Red and Blue physically back onto Green.
//!
//! Why normalized first-derivative (`C'/||C'||` vs `G'/||G'||`) instead of demeaned intensity?
//! - Demeaning raw intensity cancels the O(delta) translation signal on monotonic edges.
//! - Un-demeaned raw intensity (`G - C`) leaks affine color tints (`C = a*G + b`) into fake radial CA.
//! - Taking the radial derivative cancels additive offset `b`, L2-normalizing cancels gain `a`,
//!   and the shift signal `delta * G''(t)` is odd (zero-mean), preserving 100% of O(delta)!

#[inline(always)]
fn sample_bilinear(ch: &[f32], w: usize, h: usize, x: f32, y: f32) -> f32 {
    let xc = x.clamp(0.0, (w - 1) as f32 - 0.001);
    let yc = y.clamp(0.0, (h - 1) as f32 - 0.001);
    let x0 = xc as usize;
    let y0 = yc as usize;
    let fx = xc - x0 as f32;
    let fy = yc - y0 as f32;
    let i00 = y0 * w + x0;
    let i10 = i00 + 1;
    let i01 = i00 + w;
    let i11 = i01 + 1;
    (ch[i00] * (1.0 - fx) + ch[i10] * fx) * (1.0 - fy)
        + (ch[i01] * (1.0 - fx) + ch[i11] * fx) * fy
}

struct RadialEdge {
    x: f32,
    y: f32,
    dx: f32,
    dy: f32,
    rx: f32,
    ry: f32,
    r2: f32,
    r_px: f32,
}

fn solve_radial_ca_channels(r: &[f32], g: &[f32], b: &[f32], w: usize, h: usize) -> [f32; 2] {
    if w < 32 || h < 32 {
        return [0.0, 0.0];
    }
    let cx = (w - 1) as f32 * 0.5;
    let cy = (h - 1) as f32 * 0.5;
    let inv_diag = 1.0 / (cx * cx + cy * cy).sqrt().max(1.0);

    let mut edges = Vec::with_capacity(512);
    let mut y = 6usize;
    while y < h - 6 {
        let mut x = 6usize;
        while x < w - 6 {
            let dx = x as f32 - cx;
            let dy = y as f32 - cy;
            let r_px = (dx * dx + dy * dy).sqrt();
            let r_norm = r_px * inv_diag;
            if (0.35..=0.92).contains(&r_norm) {
                let rx = dx / r_px;
                let ry = dy / r_px;
                let gp = sample_bilinear(g, w, h, x as f32 + rx, y as f32 + ry);
                let gm = sample_bilinear(g, w, h, x as f32 - rx, y as f32 - ry);
                let grad_r = (gp - gm).abs();
                if grad_r >= 0.12 {
                    let gtp = sample_bilinear(g, w, h, x as f32 - ry, y as f32 + rx);
                    let gtm = sample_bilinear(g, w, h, x as f32 + ry, y as f32 - rx);
                    if (gtp - gtm).abs() <= grad_r * 0.85 {
                        let idx = y * w + x;
                        let sat_diff = (r[idx] - g[idx]).abs().max((b[idx] - g[idx]).abs());
                        if sat_diff <= 0.35 {
                            edges.push(RadialEdge {
                                x: x as f32,
                                y: y as f32,
                                dx,
                                dy,
                                rx,
                                ry,
                                r2: r_norm * r_norm,
                                r_px,
                            });
                        }
                    }
                }
            }
            x += 3;
        }
        y += 3;
    }

    if edges.len() < 12 {
        return [0.0, 0.0];
    }

    let solve_one = |ch: &[f32]| -> f32 {
        let mut k = 0.0f32;
        let offsets = [-3.0f32, -2.0, -1.0, 0.0, 1.0, 2.0, 3.0];
        for _ in 0..6 {
            let mut num = 0.0f64;
            let mut den = 0.0f64;
            for e in &edges {
                let sx = e.x + k * e.r2 * e.dx;
                let sy = e.y + k * e.r2 * e.dy;

                let mut gp = [0.0f32; 7];
                let mut cp = [0.0f32; 7];
                let (mut g_min, mut g_max) = (1.0f32, 0.0f32);
                let (mut c_min, mut c_max) = (1.0f32, 0.0f32);
                for (i, &t) in offsets.iter().enumerate() {
                    let gv = sample_bilinear(g, w, h, e.x + t * e.rx, e.y + t * e.ry);
                    let cv = sample_bilinear(ch, w, h, sx + t * e.rx, sy + t * e.ry);
                    gp[i] = gv;
                    cp[i] = cv;
                    g_min = g_min.min(gv);
                    g_max = g_max.max(gv);
                    c_min = c_min.min(cv);
                    c_max = c_max.max(cv);
                }
                // Skip clipped highlights or crushed blacks (channel clipping shifts apparent edge!)
                if g_max > 0.96 || c_max > 0.96 || g_min < 0.02 || c_min < 0.02 {
                    continue;
                }

                // Central radial first derivatives over inner 5 points t in {-2, -1, 0, +1, +2}
                let mut dg = [0.0f32; 5];
                let mut dc = [0.0f32; 5];
                let mut dot_polarity = 0.0f32;
                let (mut g_sq, mut c_sq) = (0.0f32, 0.0f32);
                for i in 0..5 {
                    let gi = 0.5 * (gp[i + 2] - gp[i]);
                    let ci = 0.5 * (cp[i + 2] - cp[i]);
                    dg[i] = gi;
                    dc[i] = ci;
                    dot_polarity += gi * ci;
                    g_sq += gi * gi;
                    c_sq += ci * ci;
                }
                if dot_polarity <= 0.0 {
                    continue;
                }

                // L2-normalize first derivatives -> invariant to both additive offset b and tint gain a
                let inv_g = 1.0 / ((g_sq * 0.2).sqrt() + 1e-5);
                let inv_c = 1.0 / ((c_sq * 0.2).sqrt() + 1e-5);
                for i in 0..5 {
                    dg[i] *= inv_g;
                    dc[i] *= inv_c;
                }

                let d2c = [
                    dc[1] - dc[0],
                    0.5 * (dc[2] - dc[0]),
                    0.5 * (dc[3] - dc[1]),
                    0.5 * (dc[4] - dc[2]),
                    dc[4] - dc[3],
                ];
                let scale = e.r2 * e.r_px;
                let mut res_sq = 0.0f32;
                let mut dot_jr = 0.0f32;
                let mut dot_jj = 0.0f32;
                for i in 0..5 {
                    let j = scale * d2c[i];
                    let res = dg[i] - dc[i];
                    res_sq += res * res;
                    dot_jr += j * res;
                    dot_jj += j * j;
                }
                let weight = 1.0 / (1.0 + (res_sq * 0.2) * 6.0);
                num += (weight * dot_jr) as f64;
                den += (weight * dot_jj) as f64;
            }
            if den < 1e-6 {
                break;
            }
            let dk = (num / den).clamp(-0.004, 0.004) as f32;
            k = (k + dk).clamp(-0.012, 0.012);
            if dk.abs() < 1e-5 {
                break;
            }
        }
        if k.abs() < 0.0005 { 0.0 } else { k }
    };

    [solve_one(r), solve_one(b)]
}

pub fn estimate_radial_ca_from_rgba(rgba: &[u8], w: usize, h: usize) -> [f32; 2] {
    let n = w * h;
    if n < 64 || rgba.len() < n * 4 {
        return [0.0, 0.0];
    }
    let mut r = vec![0.0f32; n];
    let mut g = vec![0.0f32; n];
    let mut b = vec![0.0f32; n];
    for i in 0..n {
        r[i] = rgba[i * 4] as f32 / 255.0;
        g[i] = rgba[i * 4 + 1] as f32 / 255.0;
        b[i] = rgba[i * 4 + 2] as f32 / 255.0;
    }
    solve_radial_ca_channels(&r, &g, &b, w, h)
}

pub fn estimate_radial_ca_from_argb(argb: &[i32], w: usize, h: usize) -> [f32; 2] {
    let n = w * h;
    if n < 64 || argb.len() < n {
        return [0.0, 0.0];
    }
    let mut r = vec![0.0f32; n];
    let mut g = vec![0.0f32; n];
    let mut b = vec![0.0f32; n];
    for i in 0..n {
        let px = argb[i] as u32;
        r[i] = ((px >> 16) & 0xFF) as f32 / 255.0;
        g[i] = ((px >> 8) & 0xFF) as f32 / 255.0;
        b[i] = (px & 0xFF) as f32 / 255.0;
    }
    solve_radial_ca_channels(&r, &g, &b, w, h)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_blind_radial_ca_recovery_and_zero_false_positive() {
        let (w, h) = (160usize, 160usize);
        let cx = (w - 1) as f32 * 0.5;
        let cy = (h - 1) as f32 * 0.5;
        let inv_diag = 1.0 / (cx * cx + cy * cy).sqrt();

        let mut clean = vec![0.0f32; w * h];
        for y in 0..h {
            for x in 0..w {
                let rad = (x as f32 - cx).hypot(y as f32 - cy) * 0.28;
                clean[y * w + x] = 0.5 + 0.42 * rad.sin().tanh();
            }
        }

        // 1. Clean neutral image -> exact 0.0
        let clean_k = solve_radial_ca_channels(&clean, &clean, &clean, w, h);
        assert!(clean_k[0].abs() < 1e-3 && clean_k[1].abs() < 1e-3);

        // 2. Inject synthetic radial CA: R shifted by -0.006, B shifted by +0.005
        let mut r_ab = vec![0.0f32; w * h];
        let mut b_ab = vec![0.0f32; w * h];
        for y in 0..h {
            for x in 0..w {
                let dx = x as f32 - cx;
                let dy = y as f32 - cy;
                let r2 = (dx.hypot(dy) * inv_diag).powi(2);
                r_ab[y * w + x] = sample_bilinear(&clean, w, h, x as f32 - 0.006 * r2 * dx, y as f32 - 0.006 * r2 * dy);
                b_ab[y * w + x] = sample_bilinear(&clean, w, h, x as f32 + 0.005 * r2 * dx, y as f32 + 0.005 * r2 * dy);
            }
        }
        let est = solve_radial_ca_channels(&r_ab, &clean, &b_ab, w, h);
        assert!((est[0] - 0.006).abs() < 0.0005, "Expected kR ~ +0.006, got {}", est[0]);
        assert!((est[1] + 0.005).abs() < 0.0005, "Expected kB ~ -0.005, got {}", est[1]);
    }

    #[test]
    fn test_affine_color_tint_produces_zero_false_ca() {
        let (w, h) = (160usize, 160usize);
        let cx = (w - 1) as f32 * 0.5;
        let cy = (h - 1) as f32 * 0.5;

        let mut g_ch = vec![0.0f32; w * h];
        let mut r_ch = vec![0.0f32; w * h];
        let mut b_ch = vec![0.0f32; w * h];
        for y in 0..h {
            for x in 0..w {
                let d = (x as f32 - cx).hypot(y as f32 - cy);
                let g = 0.45 - 0.30 * ((d - 52.0) * 0.8).tanh();
                g_ch[y * w + x] = g;
                r_ch[y * w + x] = g * 1.18 + 0.04; // warm affine tint, ZERO geometric CA!
                b_ch[y * w + x] = g * 0.82 - 0.02;
            }
        }
        let k = solve_radial_ca_channels(&r_ch, &g_ch, &b_ch, w, h);
        assert!(k[0].abs() < 1e-4 && k[1].abs() < 1e-4, "Warm tint must not trigger fake CA: {:?}", k);
    }
}
