//! Hybrid Continuous 3D Depth Estimator in native Rust.
//! Fuses optional neural portrait mask + 3-pass color-barrier chamfer geodesic distance +
//! optical Laplacian sharpness + perspective prior + luminance-guided edge refinement.

use crate::guided_hdr::{box_filter_2d, guided_filter_2d};

#[inline(always)]
fn edge_cost(r: &[f32], g: &[f32], b: &[f32], i: usize, j: usize, spatial: f32) -> f32 {
    let dr = r[i] - r[j];
    let dg = g[i] - g[j];
    let db = b[i] - b[j];
    spatial + (dr * dr + dg * dg + db * db).sqrt() * 1.85
}

/// Estimates continuous 3D depth `[0.0 = near .. 1.0 = far]` from a scaled ARGB8888 image.
/// Writes `out_depth_rgba` (`w*h*4`) and `out_depth_floats` (`w*h`), and returns `focus_depth`.
#[allow(clippy::too_many_arguments)]
pub fn estimate_depth_3d(
    argb_pixels: &[i32],
    w: usize,
    h: usize,
    mask_rgba: Option<&[u8]>,
    mask_w: usize,
    mask_h: usize,
    has_portrait: bool,
    focus_x: f32,
    focus_y: f32,
    out_depth_rgba: &mut [u8],
    out_depth_floats: &mut [f32],
) -> f32 {
    let n = w * h;
    if n == 0 || argb_pixels.len() < n || out_depth_rgba.len() < n * 4 || out_depth_floats.len() < n {
        return 0.3;
    }

    let mut r = vec![0.0f32; n];
    let mut g = vec![0.0f32; n];
    let mut b = vec![0.0f32; n];
    let mut luma = vec![0.0f32; n];
    for i in 0..n {
        let px = argb_pixels[i] as u32;
        r[i] = ((px >> 16) & 0xFF) as f32 / 255.0;
        g[i] = ((px >> 8) & 0xFF) as f32 / 255.0;
        b[i] = (px & 0xFF) as f32 / 255.0;
        luma[i] = 0.2126 * r[i] + 0.7152 * g[i] + 0.0722 * b[i];
    }

    // 1. Optical Laplacian sharpness cue (Depth-from-Defocus)
    let mut sharp = vec![0.0f32; n];
    for y in 1..(h - 1) {
        let row = y * w;
        for x in 1..(w - 1) {
            let idx = row + x;
            sharp[idx] = (4.0 * luma[idx] - luma[idx - 1] - luma[idx + 1] - luma[idx - w] - luma[idx + w]).abs();
        }
    }
    let smooth_sharp = box_filter_2d(&sharp, w, h, 3);

    // 2. 3-Pass focus-point color-barrier geodesic sweep
    let fx = ((focus_x.clamp(0.05, 0.95)) * (w - 1) as f32) as usize;
    let fy = ((focus_y.clamp(0.05, 0.95)) * (h - 1) as f32) as usize;
    let mut geo = vec![10.0f32; n];
    for dy in -2isize..=2 {
        for dx in -2isize..=2 {
            let sx = (fx as isize + dx).clamp(0, (w - 1) as isize) as usize;
            let sy = (fy as isize + dy).clamp(0, (h - 1) as isize) as usize;
            geo[sy * w + sx] = 0.0;
        }
    }
    let spatial = 0.45 / w.max(h) as f32;
    for _ in 0..3 {
        for y in 0..h {
            let row = y * w;
            for x in 0..w {
                let i = row + x;
                let mut best = geo[i];
                if x > 0 { best = best.min(geo[i - 1] + edge_cost(&r, &g, &b, i, i - 1, spatial)); }
                if y > 0 { best = best.min(geo[i - w] + edge_cost(&r, &g, &b, i, i - w, spatial)); }
                geo[i] = best;
            }
        }
        for y in (0..h).rev() {
            let row = y * w;
            for x in (0..w).rev() {
                let i = row + x;
                let mut best = geo[i];
                if x + 1 < w { best = best.min(geo[i + 1] + edge_cost(&r, &g, &b, i, i + 1, spatial)); }
                if y + 1 < h { best = best.min(geo[i + w] + edge_cost(&r, &g, &b, i, i + w, spatial)); }
                geo[i] = best;
            }
        }
    }

    // 3. Fuse cues into continuous 3D depth map
    let mut depth = vec![0.0f32; n];
    let valid_mask = has_portrait && mask_w > 0 && mask_h > 0 && mask_rgba.map_or(false, |m| m.len() >= mask_w * mask_h * 4);
    for y in 0..h {
        let v = y as f32 / (h - 1).max(1) as f32;
        let persp_bg = (1.0 - v) * 0.55 + 0.25;
        let row = y * w;
        for x in 0..w {
            let i = row + x;
            let geo_norm = (1.0 - (-geo[i] * 2.1).exp()).clamp(0.0, 1.0);
            let sharp_cue = 1.0 - (smooth_sharp[i] * 10.0).clamp(0.0, 0.5);

            depth[i] = if let (true, Some(mb)) = (valid_mask, mask_rgba) {
                let mx = (x * mask_w / w).min(mask_w - 1);
                let my = (y * mask_h / h).min(mask_h - 1);
                let fg = mb[(my * mask_w + mx) * 4] as f32 / 255.0;
                let subj = 0.20 + (1.0 - fg) * 0.14 + (1.0 - v) * 0.08;
                let bg = (0.56 + 0.34 * persp_bg + 0.12 * geo_norm).clamp(0.45, 0.99);
                bg * (1.0 - fg) + subj * fg
            } else {
                let aff = 1.0 - geo_norm;
                let raw_d = 0.22 + 0.52 * geo_norm + 0.22 * persp_bg + 0.06 * sharp_cue;
                (raw_d * (1.0 - 0.55 * aff) + 0.26 * (0.55 * aff)).clamp(0.05, 0.98)
            };
        }
    }

    // 4. Luminance-guided edge refinement
    let refined = guided_filter_2d(&depth, &luma, w, h, 3, 0.012);
    for i in 0..n {
        let d = refined[i].clamp(0.0, 1.0);
        out_depth_floats[i] = d;
        let b_val = (d * 255.0) as u8;
        let o = i * 4;
        out_depth_rgba[o] = b_val;
        out_depth_rgba[o + 1] = b_val;
        out_depth_rgba[o + 2] = b_val;
        out_depth_rgba[o + 3] = 255;
    }

    out_depth_floats[fy * w + fx].clamp(0.10, 0.90)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_universal_depth_object_separation() {
        let (w, h) = (64usize, 64usize);
        let mut px = vec![0xFF203040u32 as i32; w * h];
        // Bright foreground object in center
        for y in 20..44 {
            for x in 20..44 {
                px[y * w + x] = 0xFFE8D0B0u32 as i32;
            }
        }
        let mut rgba = vec![0u8; w * h * 4];
        let mut floats = vec![0.0f32; w * h];
        let f_depth = estimate_depth_3d(&px, w, h, None, 0, 0, false, 0.5, 0.5, &mut rgba, &mut floats);
        let corner_depth = floats[2 * w + 2];
        assert!(f_depth < corner_depth, "Focused object ({f_depth}) should be nearer than corner ({corner_depth})");
    }
}
