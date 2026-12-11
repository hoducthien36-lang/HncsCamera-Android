//! PS/ACR-Grade Blind Radial Lateral Chromatic Aberration Estimator.
//! Uses normalized 1D radial Lucas-Kanade Gauss-Newton alignment on outer-ring high-contrast
//! edges to solve exact `(k_r, k_b)` where warping `pos' = center + (pos - center)*(1 + k * r^2)`
//! pulls Red and Blue physically back onto Green — restoring corner sharpness with zero false shifts.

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
        let offsets = [-2.0f32, -1.0, 0.0, 1.0, 2.0];
        for _ in 0..6 {
            let mut num = 0.0f64;
            let mut den = 0.0f64;
            for e in &edges {
                let sx = e.x + k * e.r2 * e.dx;
                let sy = e.y + k * e.r2 * e.dy;

                let mut gp = [0.0f32; 5];
                let mut cp = [0.0f32; 5];
                // Keep the raw samples: the mean-subtracted copies below are used to build the
                // normalized derivative template, but the residual must be measured on raw values.
                // A pure radial shift shows up almost entirely as a window-mean difference, so
                // subtracting the mean would cancel the first-order signal and leave only O(dk^2).
                let mut gp_raw = [0.0f32; 5];
                let mut cp_raw = [0.0f32; 5];
                let (mut g_mean, mut c_mean) = (0.0f32, 0.0f32);
                for (i, &t) in offsets.iter().enumerate() {
                    gp[i] = sample_bilinear(g, w, h, e.x + t * e.rx, e.y + t * e.ry);
                    cp[i] = sample_bilinear(ch, w, h, sx + t * e.rx, sy + t * e.ry);
                    gp_raw[i] = gp[i];
                    cp_raw[i] = cp[i];
                    g_mean += gp[i];
                    c_mean += cp[i];
                }
                g_mean *= 0.2;
                c_mean *= 0.2;

                let (mut g_var, mut c_var) = (0.0f32, 0.0f32);
                for i in 0..5 {
                    gp[i] -= g_mean;
                    cp[i] -= c_mean;
                    g_var += gp[i] * gp[i];
                    c_var += cp[i] * cp[i];
                }
                let inv_g = 1.0 / ((g_var * 0.2).sqrt() + 1e-5);
                let inv_c = 1.0 / ((c_var * 0.2).sqrt() + 1e-5);
                // Scale factor back from normalized units to raw intensity units, so the
                // Jacobian built from the normalized template matches the raw residual.
                let c_scale_raw = (c_var * 0.2).sqrt() + 1e-5;
                for i in 0..5 {
                    gp[i] *= inv_g;
                    cp[i] *= inv_c;
                }

                let dc = [
                    cp[1] - cp[0],
                    0.5 * (cp[2] - cp[0]),
                    0.5 * (cp[3] - cp[1]),
                    0.5 * (cp[4] - cp[2]),
                    cp[4] - cp[3],
                ];
                let scale = e.r2 * e.r_px;
                let mut res_sq = 0.0f32;
                let mut dot_jr = 0.0f32;
                let mut dot_jj = 0.0f32;
                for i in 0..5 {
                    let j = scale * dc[i] * c_scale_raw;
                    let res = gp_raw[i] - cp_raw[i];
                    res_sq += res * res;
                    dot_jr += j * res;
                    dot_jj += j * j;
                }
                let weight = 1.0 / (1.0 + (res_sq * 0.2) * 8.0);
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

        // Concentric crisp neutral rings -> pure radial edges at every azimuth!
        let mut clean = vec![0.0f32; w * h];
        for y in 0..h {
            for x in 0..w {
                let rad = ((x as f32 - cx).hypot(y as f32 - cy)) * 0.28;
                clean[y * w + x] = 0.5 + 0.42 * rad.sin().tanh();
            }
        }

        // 1. Clean image -> must report ~0.0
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
        assert!(est[0] > 0.003 && est[0] < 0.008, "Expected kR ~ +0.006, got {}", est[0]);
        assert!(est[1] < -0.0025 && est[1] > -0.007, "Expected kB ~ -0.005, got {}", est[1]);
    }
}
