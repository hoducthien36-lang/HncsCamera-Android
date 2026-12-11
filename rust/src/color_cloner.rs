//! One-Tap Master Style Cloning ("一键偷色"):
//! Exact Pitié & Kokaram (CVMP 2007) 3x3 Linear Monge-Kantorovich (MKL) Optimal Transport
//! in perceptual OKLab space + monotonic PCHIP luminance quantile transfer.

use crate::color_math::{eval_pchip_curve, mul3x3, mul3x3_vec};

pub const CLONE_H: usize = 36;
pub const CLONE_S: usize = 12;
pub const CLONE_V: usize = 8;

const PRO_TO_SRGB: [f64; 9] = [
     2.079334, -0.764345, -0.314989,
    -0.217831,  1.241317, -0.023485,
    -0.010757, -0.128926,  1.139683,
];
const SRGB_TO_PRO: [f64; 9] = [
    0.516653, 0.333676, 0.149670,
    0.090951, 0.866064, 0.042984,
    0.015165, 0.101122, 0.883712,
];

fn sym_pow_3x3(m_in: &[f64; 9], power: f64) -> [f64; 9] {
    let mut a = [0.0f64; 9];
    for r in 0..3 {
        for c in 0..3 {
            a[r * 3 + c] = 0.5 * (m_in[r * 3 + c] + m_in[c * 3 + r]);
        }
    }
    let mut v = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
    let pairs = [(0usize, 1usize), (0, 2), (1, 2)];

    for _ in 0..12 {
        for &(p, q) in &pairs {
            let apq = a[p * 3 + q];
            if apq.abs() < 1e-12 { continue; }
            let tau = (a[q * 3 + q] - a[p * 3 + p]) / (2.0 * apq);
            let t = if tau == 0.0 { 1.0 } else { tau.signum() / (tau.abs() + (1.0 + tau * tau).sqrt()) };
            let c = 1.0 / (1.0 + t * t).sqrt();
            let s = t * c;
            a[p * 3 + p] -= t * apq;
            a[q * 3 + q] += t * apq;
            a[p * 3 + q] = 0.0;
            a[q * 3 + p] = 0.0;
            for r in 0..3 {
                if r != p && r != q {
                    let arp = a[r * 3 + p];
                    let arq = a[r * 3 + q];
                    a[r * 3 + p] = c * arp - s * arq;
                    a[p * 3 + r] = a[r * 3 + p];
                    a[r * 3 + q] = s * arp + c * arq;
                    a[q * 3 + r] = a[r * 3 + q];
                }
            }
            for r in 0..3 {
                let vrp = v[r * 3 + p];
                let vrq = v[r * 3 + q];
                v[r * 3 + p] = c * vrp - s * vrq;
                v[r * 3 + q] = s * vrp + c * vrq;
            }
        }
    }
    let d = [
        a[0].max(1e-6).powf(power),
        a[4].max(1e-6).powf(power),
        a[8].max(1e-6).powf(power),
    ];
    let mut out = [0.0f64; 9];
    for r in 0..3 {
        for c in 0..3 {
            out[r * 3 + c] = v[r * 3] * d[0] * v[c * 3]
                + v[r * 3 + 1] * d[1] * v[c * 3 + 1]
                + v[r * 3 + 2] * d[2] * v[c * 3 + 2];
        }
    }
    out
}

pub fn solve_mkl_3x3(cs: &[f64; 9], ct: &[f64; 9]) -> [f64; 9] {
    let cs_half = sym_pow_3x3(cs, 0.5);
    let cs_inv_half = sym_pow_3x3(cs, -0.5);
    let mid = sym_pow_3x3(&mul3x3(&mul3x3(&cs_half, ct), &cs_half), 0.5);
    mul3x3(&mul3x3(&cs_inv_half, &mid), &cs_inv_half)
}

#[inline]
fn srgb_to_lin(s: f64) -> f64 {
    if s <= 0.04045 { s / 12.92 } else { ((s + 0.055) / 1.055).max(0.0).powf(2.4) }
}

#[inline]
fn lin_to_srgb(x: f64) -> f64 {
    let c = x.clamp(0.0, 1.0);
    if c <= 0.0031308 { c * 12.92 } else { 1.055 * c.powf(1.0 / 2.4) - 0.055 }
}

#[inline]
fn smoothstep(e0: f64, e1: f64, x: f64) -> f64 {
    let t = ((x - e0) / (e1 - e0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn lin_srgb_to_oklab(r: f64, g: f64, b: f64) -> [f64; 3] {
    let l = (0.41222147 * r + 0.53633254 * g + 0.05144599 * b).max(0.0).cbrt();
    let m = (0.21190350 * r + 0.68069955 * g + 0.10739696 * b).max(0.0).cbrt();
    let s = (0.08830246 * r + 0.28171884 * g + 0.62997870 * b).max(0.0).cbrt();
    [
        0.21045426 * l + 0.79361779 * m - 0.00407205 * s,
        1.97799850 * l - 2.42859221 * m + 0.45059371 * s,
        0.02590404 * l + 0.78277177 * m - 0.80867577 * s,
    ]
}

fn oklab_to_lin_srgb(l_val: f64, a_val: f64, b_val: f64) -> [f64; 3] {
    let l = l_val + 0.39633778 * a_val + 0.21580376 * b_val;
    let m = l_val - 0.10556135 * a_val - 0.06385417 * b_val;
    let s = l_val - 0.08948418 * a_val - 1.29148555 * b_val;
    let (l3, m3, s3) = (l * l * l, m * m * m, s * s * s);
    [
        (4.07674166 * l3 - 3.30771159 * m3 + 0.23096993 * s3).clamp(0.0, 1.0),
        (-1.26843800 * l3 + 2.60975740 * m3 - 0.34131940 * s3).clamp(0.0, 1.0),
        (-0.00419609 * l3 - 0.70341861 * m3 + 1.70761470 * s3).clamp(0.0, 1.0),
    ]
}

fn rgb_to_hsv(r: f64, g: f64, b: f64) -> [f64; 3] {
    let mx = r.max(g.max(b));
    let mn = r.min(g.min(b));
    let d = mx - mn;
    let s = if mx > 1e-7 { d / mx } else { 0.0 };
    let h = if d < 1e-7 {
        0.0
    } else if (mx - r).abs() < 1e-12 {
        (((g - b) / d) % 6.0 + 6.0) % 6.0
    } else if (mx - g).abs() < 1e-12 {
        (b - r) / d + 2.0
    } else {
        (r - g) / d + 4.0
    };
    [h * 60.0, s, mx]
}

fn hsv_to_rgb(h_deg: f64, s: f64, v: f64) -> [f64; 3] {
    let h = ((h_deg % 360.0) + 360.0) % 360.0 / 60.0;
    let c = v * s;
    let x = c * (1.0 - (h % 2.0 - 1.0).abs());
    let m = v - c;
    match (h as i32).rem_euclid(6) {
        0 => [c + m, x + m, m],
        1 => [x + m, c + m, m],
        2 => [m, c + m, x + m],
        3 => [m, x + m, c + m],
        4 => [x + m, m, c + m],
        _ => [c + m, m, x + m],
    }
}

/// Bakes `argb_pixels` into `out_hsv_rgba` (`8 * 36 * 12 * 4` floats) and `out_curve_256` (`256` floats).
pub fn clone_reference_style(
    argb_pixels: &[i32],
    out_hsv_rgba: &mut [f32],
    out_curve_256: &mut [f32],
) -> bool {
    let n = argb_pixels.len();
    if n < 64 || out_hsv_rgba.len() < CLONE_V * CLONE_H * CLONE_S * 4 || out_curve_256.len() < 256 {
        return false;
    }

    let mut ok_l = vec![0.0f64; n];
    let mut ok_a = vec![0.0f64; n];
    let mut ok_b = vec![0.0f64; n];
    let mut srgb_luma = vec![0.0f32; n];
    let (mut mean_l, mut mean_a, mut mean_b) = (0.0, 0.0, 0.0);

    for i in 0..n {
        let px = argb_pixels[i] as u32;
        let sr = ((px >> 16) & 0xFF) as f64 / 255.0;
        let sg = ((px >> 8) & 0xFF) as f64 / 255.0;
        let sb = (px & 0xFF) as f64 / 255.0;
        srgb_luma[i] = (0.2126 * sr + 0.7152 * sg + 0.0722 * sb) as f32;
        let lab = lin_srgb_to_oklab(srgb_to_lin(sr), srgb_to_lin(sg), srgb_to_lin(sb));
        ok_l[i] = lab[0];
        ok_a[i] = lab[1];
        ok_b[i] = lab[2];
        mean_l += lab[0];
        mean_a += lab[1];
        mean_b += lab[2];
    }
    let inv_n = 1.0 / n as f64;
    mean_l *= inv_n;
    mean_a *= inv_n;
    mean_b *= inv_n;

    let mut cov_t = [0.0f64; 9];
    for i in 0..n {
        let (d0, d1, d2) = (ok_l[i] - mean_l, ok_a[i] - mean_a, ok_b[i] - mean_b);
        cov_t[0] += d0 * d0; cov_t[1] += d0 * d1; cov_t[2] += d0 * d2;
        cov_t[4] += d1 * d1; cov_t[5] += d1 * d2; cov_t[8] += d2 * d2;
    }
    cov_t[0] = cov_t[0] * inv_n + 0.0012;
    cov_t[1] *= inv_n; cov_t[3] = cov_t[1];
    cov_t[2] *= inv_n; cov_t[6] = cov_t[2];
    cov_t[4] = cov_t[4] * inv_n + 0.0005;
    cov_t[5] *= inv_n; cov_t[7] = cov_t[5];
    cov_t[8] = cov_t[8] * inv_n + 0.0005;

    let cov_s = [0.046, 0.0, 0.0, 0.0, 0.0048, 0.0, 0.0, 0.0, 0.0048];
    let t_raw = solve_mkl_3x3(&cov_s, &cov_t);
    let mut t_mat = [0.0f64; 9];
    for i in 0..9 {
        let id = if i % 4 == 0 { 1.0 } else { 0.0 };
        t_mat[i] = (0.28 * id + 0.72 * t_raw[i]).clamp(-1.6, 1.8);
    }
    let shift_a = (mean_a * 0.52).clamp(-0.045, 0.045);
    let shift_b = (mean_b * 0.52).clamp(-0.045, 0.045);

    let mut idx = 0usize;
    for vi in 0..CLONE_V {
        let v_val = vi as f64 / (CLONE_V - 1) as f64;
        for hi in 0..CLONE_H {
            let h_deg = hi as f64 * (360.0 / CLONE_H as f64);
            for si in 0..CLONE_S {
                let s_val = si as f64 / (CLONE_S - 1) as f64;
                if si == 0 || vi == 0 {
                    out_hsv_rgba[idx] = 0.0;
                    out_hsv_rgba[idx + 1] = 1.0;
                    out_hsv_rgba[idx + 2] = 1.0;
                    out_hsv_rgba[idx + 3] = 0.0;
                    idx += 4;
                    continue;
                }
                let pro_enc = hsv_to_rgb(h_deg, s_val, v_val);
                let pro_lin = [srgb_to_lin(pro_enc[0]), srgb_to_lin(pro_enc[1]), srgb_to_lin(pro_enc[2])];
                let s_lin = mul3x3_vec(&PRO_TO_SRGB, pro_lin);
                let lab = lin_srgb_to_oklab(s_lin[0].max(0.0), s_lin[1].max(0.0), s_lin[2].max(0.0));

                let (dl, da, db) = (lab[0] - 0.55, lab[1], lab[2]);
                let out_l = (lab[0] + (t_mat[0] - 1.0) * dl * 0.25 + t_mat[1] * da + t_mat[2] * db).clamp(0.02, 0.99);
                let tint_gate = smoothstep(0.08, 0.28, lab[0]) * (1.0 - smoothstep(0.80, 0.98, lab[0]));
                let out_a = t_mat[3] * dl * 0.35 + t_mat[4] * da + t_mat[5] * db + shift_a * tint_gate;
                let out_b = t_mat[6] * dl * 0.35 + t_mat[7] * da + t_mat[8] * db + shift_b * tint_gate;

                let out_pro = mul3x3_vec(&SRGB_TO_PRO, oklab_to_lin_srgb(out_l, out_a, out_b));
                let out_hsv = rgb_to_hsv(lin_to_srgb(out_pro[0]), lin_to_srgb(out_pro[1]), lin_to_srgb(out_pro[2]));

                let mut dh = out_hsv[0] - h_deg;
                while dh > 180.0 { dh -= 360.0; }
                while dh < -180.0 { dh += 360.0; }
                let s_scale = if s_val > 1e-4 { (out_hsv[1] / s_val).clamp(0.35, 1.75) } else { 1.0 };
                let v_scale = if v_val > 1e-4 { (out_hsv[2] / v_val).clamp(0.65, 1.35) } else { 1.0 };
                let ramp = smoothstep(0.0, 0.16, s_val);

                out_hsv_rgba[idx] = (dh * ramp).clamp(-35.0, 35.0) as f32;
                out_hsv_rgba[idx + 1] = (1.0 + (s_scale - 1.0) * ramp) as f32;
                out_hsv_rgba[idx + 2] = (1.0 + (v_scale - 1.0) * ramp) as f32;
                out_hsv_rgba[idx + 3] = 0.0;
                idx += 4;
            }
        }
    }

    // Extract monotonic PCHIP luminance quantile curve in linear space
    srgb_luma.sort_by(|a, b| a.total_cmp(b));
    let knots_x = [0.0f32, 0.06, 0.15, 0.30, 0.50, 0.70, 0.85, 0.94, 1.0];
    let mut knots_y = [0.0f32; 9];
    for (k, &kx) in knots_x.iter().enumerate() {
        let q = ((kx * (n - 1) as f32).round() as usize).min(n - 1);
        knots_y[k] = (0.48 * kx + 0.52 * srgb_luma[q]).clamp(0.0, 1.0);
    }
    knots_y[0] = knots_y[0].clamp(0.0, 0.08);
    knots_y[8] = knots_y[8].clamp(0.92, 1.0);
    for k in 1..9 {
        knots_y[k] = knots_y[k].max(knots_y[k - 1] + 0.015).min(1.0);
    }
    let lin_x: Vec<f32> = knots_x.iter().map(|&v| srgb_to_lin(v as f64) as f32).collect();
    let lin_y: Vec<f32> = knots_y.iter().map(|&v| srgb_to_lin(v as f64) as f32).collect();
    let curve = eval_pchip_curve(&lin_x, &lin_y, 256);
    out_curve_256[..256].copy_from_slice(&curve);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_mkl_exact_covariance_transport() {
        let cs = [0.045, 0.008, -0.004, 0.008, 0.012, 0.003, -0.004, 0.003, 0.014];
        let ct = [0.052, 0.002,  0.006, 0.002, 0.018, -0.005, 0.006, -0.005, 0.009];
        let t = solve_mkl_3x3(&cs, &ct);
        let tt = [t[0], t[3], t[6], t[1], t[4], t[7], t[2], t[5], t[8]];
        let mapped = mul3x3(&mul3x3(&t, &cs), &tt);
        for i in 0..9 {
            assert!((mapped[i] - ct[i]).abs() < 1e-7);
        }
    }
}
