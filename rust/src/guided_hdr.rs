//! Asymmetric Edge-Aware Log-Space Self-Guided Filter HDR Tone Mapping (He, Sun, Tang 2013).
//! - Highlights above median: smoothly compressed so bright monitors/windows/sky never clip.
//! - Shadows below median: preserves 84%+ natural shadow slope & anchors deep blacks at `b05`
//!   so blacks stay rich, deep, and three-dimensional (ZERO milky/foggy haze!).

pub fn box_filter_2d(src: &[f32], w: usize, h: usize, radius: usize) -> Vec<f32> {
    let mut tmp = vec![0.0f32; w * h];
    let mut out = vec![0.0f32; w * h];
    let inv_win = 1.0 / (2 * radius + 1) as f32;
    let r = radius as isize;

    for y in 0..h {
        let row = y * w;
        for x in 0..w {
            let mut sum = 0.0f32;
            for k in -r..=r {
                let sx = (x as isize + k).clamp(0, (w - 1) as isize) as usize;
                sum += src[row + sx];
            }
            tmp[row + x] = sum * inv_win;
        }
    }
    for y in 0..h {
        for x in 0..w {
            let mut sum = 0.0f32;
            for k in -r..=r {
                let sy = (y as isize + k).clamp(0, (h - 1) as isize) as usize;
                sum += tmp[sy * w + x];
            }
            out[y * w + x] = sum * inv_win;
        }
    }
    out
}

pub fn guided_filter_2d(p: &[f32], guide: &[f32], w: usize, h: usize, radius: usize, eps: f32) -> Vec<f32> {
    let n = w * h;
    let mean_i = box_filter_2d(guide, w, h, radius);
    let mean_p = box_filter_2d(p, w, h, radius);
    let ip: Vec<f32> = (0..n).map(|i| guide[i] * p[i]).collect();
    let ii: Vec<f32> = (0..n).map(|i| guide[i] * guide[i]).collect();
    let mean_ip = box_filter_2d(&ip, w, h, radius);
    let mean_ii = box_filter_2d(&ii, w, h, radius);

    let mut a = vec![0.0f32; n];
    let mut b = vec![0.0f32; n];
    for i in 0..n {
        let var_i = (mean_ii[i] - mean_i[i] * mean_i[i]).max(0.0);
        let cov_ip = mean_ip[i] - mean_i[i] * mean_p[i];
        let ak = cov_ip / (var_i + eps);
        a[i] = ak;
        b[i] = mean_p[i] - ak * mean_i[i];
    }
    let mean_a = box_filter_2d(&a, w, h, radius);
    let mean_b = box_filter_2d(&b, w, h, radius);
    (0..n).map(|i| mean_a[i] * guide[i] + mean_b[i]).collect()
}

pub fn compute_guided_hdr(
    meter_rgba: &[u8],
    w: usize,
    h: usize,
    user_ev: f32,
    noise_s: f32,
    noise_o: f32,
    frame_count: usize,
    out_gain_rgba: &mut [u8],
) -> [f32; 2] {
    let n = w * h;
    if n == 0 || meter_rgba.len() < n * 4 || out_gain_rgba.len() < n * 4 {
        return [1.0, 0.015];
    }

    let mut log_luma = vec![0.0f32; n];
    let mut lin_luma = vec![0.0f32; n];
    for i in 0..n {
        let hi = meter_rgba[i * 4] as u32;
        let lo = meter_rgba[i * 4 + 1] as u32;
        let lv = ((hi * 256 + lo) as f32 / 65535.0) * 16.0 - 12.0;
        log_luma[i] = lv;
        lin_luma[i] = 2.0f32.powf(lv);
    }

    let mut sorted = lin_luma;
    sorted.sort_by(|a, b| a.total_cmp(b));
    let p50 = sorted[((n as f32 * 0.50) as usize).min(n - 1)];
    let p99 = sorted[((n as f32 * 0.99) as usize).min(n - 1)];

    let target_mid = (0.205 * 2.0f32.powf(user_ev)).clamp(0.055, 0.58);
    let needed = target_mid / p50.max(0.004);
    let max_safe = (2.4 / p99.max(0.25)).max(1.0);
    let global_gain = needed.clamp(0.75, (max_safe * 1.45).min(4.5));

    let log_gain_ev = global_gain.log2();
    let shifted: Vec<f32> = log_luma.iter().map(|&v| v + log_gain_ev).collect();
    let base_log = guided_filter_2d(&shifted, &shifted, w, h, 6, 0.35);

    let mut b_sorted = base_log.clone();
    b_sorted.sort_by(|a, b| a.total_cmp(b));
    let b05 = b_sorted[((n as f32 * 0.05) as usize).min(n - 1)];
    let b50 = b_sorted[((n as f32 * 0.50) as usize).min(n - 1)];
    let b98 = b_sorted[((n as f32 * 0.98) as usize).min(n - 1)];

    let hi_span = (b98 - b50).max(0.5);
    let hi_comp = (2.20 / hi_span).clamp(0.50, 1.0);
    let mid_deficit = (target_mid.log2() - b50).clamp(-0.30, 1.85);
    let max_base_log = 1.90f32.log2();

    // Asymmetric shadow protection: preserve crisp black point & shadow contrast!
    let shadow_comp = if mid_deficit > 0.40 { 0.84f32 } else { 0.96f32 };
    let shadow_span = (b50 - b05).max(1.0);

    for i in 0..n {
        let rel = base_log[i] - b50;
        let mut new_base = if rel >= 0.0 {
            (b50 + mid_deficit) + rel * hi_comp
        } else {
            let t = ((base_log[i] - b05) / shadow_span).clamp(0.0, 1.0);
            let smooth_t = t * t * (3.0 - 2.0 * t);
            // Fade shadow lift gently toward deep blacks so black microphones/shadows stay rich & deep!
            let eff_deficit = if mid_deficit > 0.0 {
                mid_deficit * (0.60 + 0.40 * smooth_t)
            } else {
                mid_deficit
            };
            (b50 + eff_deficit) + rel * shadow_comp
        };

        let over = (new_base - max_base_log).max(0.0);
        new_base -= over * 0.65;
        let delta_ev = (new_base - base_log[i]).clamp(-3.0, 3.8);
        let packed = (((delta_ev + 3.0) / 7.0).clamp(0.0, 1.0) * 255.0) as u8;
        let o = i * 4;
        out_gain_rgba[o] = packed;
        out_gain_rgba[o + 1] = packed;
        out_gain_rgba[o + 2] = packed;
        out_gain_rgba[o + 3] = 255;
    }

    let base_sigma = (noise_s * 0.25 + noise_o * 2.5).max(1e-8).sqrt();
    let burst_factor = 1.0 / (frame_count.max(1) as f32).sqrt();
    let lift_boost = 1.0 + (log_gain_ev + mid_deficit).max(0.0) * 0.16;
    let sigma_anscombe = (base_sigma * burst_factor * lift_boost).clamp(0.004, 0.038);

    [global_gain, sigma_anscombe]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_dark_room_with_bright_monitor_preserves_black_point() {
        let (w, h) = (96usize, 72usize);
        let mut meter = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                let luma: f32 = if x > 68 && y > 15 && y < 55 {
                    0.75
                } else if x < 20 && y < 20 {
                    0.0015 // deep black object
                } else {
                    0.015 // dark room midtone
                };
                let norm = ((luma.log2() + 12.0) / 16.0).clamp(0.0, 1.0);
                let sc = (norm * 65535.0) as u32;
                let idx = (y * w + x) * 4;
                meter[idx] = (sc / 256) as u8;
                meter[idx + 1] = (sc % 256) as u8;
                meter[idx + 3] = 255;
            }
        }
        let mut out = vec![0u8; w * h * 4];
        let [gain, sigma] = compute_guided_hdr(&meter, w, h, 0.0, 0.0005, 0.00002, 4, &mut out);
        assert!(gain > 2.5);
        assert!(sigma >= 0.004 && sigma <= 0.038);
        // Deep black corner should receive LESS local lift than midtone room (prevents milky blacks!)
        let black_delta = out[(5 * w + 5) * 4];
        let mid_delta = out[(36 * w + 40) * 4];
        assert!(black_delta <= mid_delta, "Black lift ({black_delta}) should not exceed midtone lift ({mid_delta})");
    }
}
