//! Exact darktable `sigmoid.c` tone-curve solver, CIE 1931 xy primaries transforms,
//! and Fritsch-Carlson PCHIP monotonic cubic spline evaluator.

pub const MIDDLE_GREY: f64 = 0.1845;

const SRGB_R: [f64; 2] = [0.6400, 0.3300];
const SRGB_G: [f64; 2] = [0.3000, 0.6000];
const SRGB_B: [f64; 2] = [0.1500, 0.0600];
const D65_W: [f64; 2] = [0.312713, 0.329016];

fn xy_to_xyz(p: [f64; 2]) -> [f64; 3] {
    [p[0] / p[1], 1.0, (1.0 - p[0] - p[1]) / p[1]]
}

pub fn mul3x3(a: &[f64; 9], b: &[f64; 9]) -> [f64; 9] {
    let mut out = [0.0f64; 9];
    for r in 0..3 {
        for c in 0..3 {
            out[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[c + 3] + a[r * 3 + 2] * b[c + 6];
        }
    }
    out
}

pub fn mul3x3_vec(m: &[f64; 9], v: [f64; 3]) -> [f64; 3] {
    [
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
    ]
}

pub fn invert3x3(m: &[f64; 9]) -> [f64; 9] {
    let c00 = m[4] * m[8] - m[5] * m[7];
    let c01 = -(m[3] * m[8] - m[5] * m[6]);
    let c02 = m[3] * m[7] - m[4] * m[6];
    let det = m[0] * c00 + m[1] * c01 + m[2] * c02;
    let inv = if det.abs() > 1e-12 { 1.0 / det } else { 1.0 };
    [
        c00 * inv,
        -(m[1] * m[8] - m[2] * m[7]) * inv,
        (m[1] * m[5] - m[2] * m[4]) * inv,
        c01 * inv,
        (m[0] * m[8] - m[2] * m[6]) * inv,
        -(m[0] * m[5] - m[2] * m[3]) * inv,
        c02 * inv,
        -(m[0] * m[7] - m[1] * m[6]) * inv,
        (m[0] * m[4] - m[1] * m[3]) * inv,
    ]
}

fn primaries_to_xyz(r: [f64; 2], g: [f64; 2], b: [f64; 2], w: [f64; 2]) -> [f64; 9] {
    let xr = xy_to_xyz(r);
    let xg = xy_to_xyz(g);
    let xb = xy_to_xyz(b);
    let xw = xy_to_xyz(w);
    let m = [xr[0], xg[0], xb[0], xr[1], xg[1], xb[1], xr[2], xg[2], xb[2]];
    let s = mul3x3_vec(&invert3x3(&m), xw);
    [
        m[0] * s[0], m[1] * s[1], m[2] * s[2],
        m[3] * s[0], m[4] * s[1], m[5] * s[2],
        m[6] * s[0], m[7] * s[1], m[8] * s[2],
    ]
}

fn adjust_primary(p: [f64; 2], atten: f64, rot_deg: f64) -> [f64; 2] {
    let vx = p[0] - D65_W[0];
    let vy = p[1] - D65_W[1];
    let s = 1.0 - atten;
    let rad = rot_deg.to_radians();
    let (sn, cs) = rad.sin_cos();
    [D65_W[0] + s * (vx * cs - vy * sn), D65_W[1] + s * (vx * sn + vy * cs)]
}

fn to_col_major_f32(m: &[f64; 9]) -> [f32; 9] {
    [
        m[0] as f32, m[3] as f32, m[6] as f32,
        m[1] as f32, m[4] as f32, m[7] as f32,
        m[2] as f32, m[5] as f32, m[8] as f32,
    ]
}

/// Returns packed 22 floats: [middleGrey, filmFogA, filmPowerP, paperPowerQ, insetColMajor(9), outsetColMajor(9)]
pub fn solve_darktable_sigmoid(
    contrast: f64,
    skew: f64,
    atten_rgb: [f64; 3],
    rot_deg_rgb: [f64; 3],
    purity_recovery: f64,
) -> [f32; 22] {
    let q = 10.0f64.powf(-skew);
    let a = MIDDLE_GREY.powf(-1.0 / q) - 1.0;
    let p = contrast / (q * (1.0 - MIDDLE_GREY.powf(1.0 / q)));

    let srgb_to_xyz = primaries_to_xyz(SRGB_R, SRGB_G, SRGB_B, D65_W);
    let xyz_to_srgb = invert3x3(&srgb_to_xyz);

    let r_in = adjust_primary(SRGB_R, atten_rgb[0], rot_deg_rgb[0]);
    let g_in = adjust_primary(SRGB_G, atten_rgb[1], rot_deg_rgb[1]);
    let b_in = adjust_primary(SRGB_B, atten_rgb[2], rot_deg_rgb[2]);
    let m_in_xyz = primaries_to_xyz(r_in, g_in, b_in, D65_W);
    let m_inset = mul3x3(&xyz_to_srgb, &m_in_xyz);

    let rem = 1.0 - purity_recovery;
    let r_rem = adjust_primary(SRGB_R, atten_rgb[0] * rem, 0.0);
    let g_rem = adjust_primary(SRGB_G, atten_rgb[1] * rem, 0.0);
    let b_rem = adjust_primary(SRGB_B, atten_rgb[2] * rem, 0.0);
    let m_rem_xyz = primaries_to_xyz(r_rem, g_rem, b_rem, D65_W);
    let m_outset = mul3x3(
        &mul3x3(&xyz_to_srgb, &m_rem_xyz),
        &mul3x3(&invert3x3(&m_in_xyz), &srgb_to_xyz),
    );

    let inset_cm = to_col_major_f32(&m_inset);
    let outset_cm = to_col_major_f32(&m_outset);

    let mut out = [0.0f32; 22];
    out[0] = MIDDLE_GREY as f32;
    out[1] = a as f32;
    out[2] = p as f32;
    out[3] = q as f32;
    out[4..13].copy_from_slice(&inset_cm);
    out[13..22].copy_from_slice(&outset_cm);
    out
}

/// Exact Fritsch-Carlson PCHIP monotonic cubic spline evaluator (Adobe DNG / RawTherapee standard).
pub fn eval_pchip_curve(xs: &[f32], ys: &[f32], num_samples: usize) -> Vec<f32> {
    let count = num_samples.max(2);
    let n = xs.len().min(ys.len());
    if n < 2 {
        return (0..count).map(|k| k as f32 / (count - 1) as f32).collect();
    }

    let mut dx = vec![0.0f32; n - 1];
    let mut slope = vec![0.0f32; n - 1];
    for i in 0..(n - 1) {
        dx[i] = (xs[i + 1] - xs[i]).max(1e-6);
        slope[i] = (ys[i + 1] - ys[i]) / dx[i];
    }

    let mut m = vec![0.0f32; n];
    m[0] = slope[0];
    m[n - 1] = slope[n - 2];
    for i in 1..(n - 1) {
        if slope[i - 1] * slope[i] <= 0.0 {
            m[i] = 0.0;
        } else {
            let w1 = 2.0 * dx[i] + dx[i - 1];
            let w2 = dx[i] + 2.0 * dx[i - 1];
            m[i] = (w1 + w2) / (w1 / slope[i - 1] + w2 / slope[i]);
        }
    }

    let mut out = vec![0.0f32; count];
    let mut seg = 0usize;
    for (k, slot) in out.iter_mut().enumerate() {
        let x = k as f32 / (count - 1) as f32;
        while seg < n - 2 && x > xs[seg + 1] {
            seg += 1;
        }
        let h = dx[seg];
        let t = ((x - xs[seg]) / h).clamp(0.0, 1.0);
        let t2 = t * t;
        let t3 = t2 * t;
        let val = (2.0 * t3 - 3.0 * t2 + 1.0) * ys[seg]
            + (t3 - 2.0 * t2 + t) * h * m[seg]
            + (-2.0 * t3 + 3.0 * t2) * ys[seg + 1]
            + (t3 - t2) * h * m[seg + 1];
        *slot = val.clamp(0.0, 1.0);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sigmoid_middle_grey_and_white_invariant() {
        let packed = solve_darktable_sigmoid(1.36, 0.06, [0.14, 0.11, 0.22], [2.2, -0.8, -1.8], 0.76);
        let m = packed[0] as f64;
        let a = packed[1] as f64;
        let p = packed[2] as f64;
        let q = packed[3] as f64;
        let y_mid = (1.0 + a * (m / m).powf(p)).powf(-q);
        assert!((y_mid - MIDDLE_GREY).abs() < 1e-5);

        // White [1,1,1] through inset -> outset must stay [1,1,1]
        for row in 0..3 {
            let sum_in: f32 = (0..3).map(|col| packed[4 + col * 3 + row]).sum();
            let sum_out: f32 = (0..3).map(|col| packed[13 + col * 3 + row]).sum();
            assert!((sum_in - 1.0).abs() < 1e-4);
            assert!((sum_out - 1.0).abs() < 1e-4);
        }
    }

    #[test]
    fn test_pchip_monotonic() {
        let xs = [0.0f32, 0.2, 0.5, 0.8, 1.0];
        let ys = [0.0f32, 0.15, 0.55, 0.88, 1.0];
        let curve = eval_pchip_curve(&xs, &ys, 256);
        assert_eq!(curve.len(), 256);
        for w in curve.windows(2) {
            assert!(w[1] >= w[0] - 1e-5);
        }
    }
}
