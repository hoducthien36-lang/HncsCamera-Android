//! Wronski et al. (SIGGRAPH 2019) Exposure-Invariant Coarse-to-Fine 8x6 Tile Alignment
//! with L2 Sub-Pixel Parabola Fit. Normalizes each proxy by its mean so -2.0 EV highlight
//! bracket frames align just as accurately as normal-exposure frames!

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

pub fn extract_normalized_proxy(bayer: &[u8], width: usize, height: usize) -> Option<GrayProxy> {
    if width < 4 || height < 4 || bayer.len() < width * height * 2 {
        return None;
    }
    let stride = width * 2;
    let step_x = ((width / 2) / PROXY_W).max(1);
    let step_y = ((height / 2) / PROXY_H).max(1);
    let mut data = vec![0.0f32; PROXY_W * PROXY_H];
    let mut sum = 0.0f64;

    for py in 0..PROXY_H {
        let y0 = (py * step_y * 2).min(height - 2);
        let (row0, row1) = (y0 * stride, (y0 + 1) * stride);
        let dst = py * PROXY_W;
        for px in 0..PROXY_W {
            let x0 = (px * step_x * 2).min(width - 2);
            let q = 0.25 * (
                read_u16_le(bayer, row0 + x0 * 2)
                + read_u16_le(bayer, row0 + (x0 + 1) * 2)
                + read_u16_le(bayer, row1 + x0 * 2)
                + read_u16_le(bayer, row1 + (x0 + 1) * 2)
            );
            data[dst + px] = q;
            sum += q as f64;
        }
    }

    // Normalize by mean so -2.0 EV bracket frames match normal-exposure brightness scale!
    let mean = (sum / (PROXY_W * PROXY_H) as f64).max(1.0) as f32;
    let inv_mean = 1.0 / mean;
    for v in &mut data {
        *v *= inv_mean;
    }

    Some(GrayProxy { data, quad_step_x: step_x, quad_step_y: step_y })
}

pub fn compute_motion_field_rgba(
    ref_bayer: &[u8],
    alt_bayer: &[u8],
    width: usize,
    height: usize,
    out_rgba: &mut [u8],
) -> bool {
    if out_rgba.len() < TILE_X * TILE_Y * 4 {
        return false;
    }
    let (Some(ref_p), Some(alt_p)) = (
        extract_normalized_proxy(ref_bayer, width, height),
        extract_normalized_proxy(alt_bayer, width, height),
    ) else {
        return false;
    };

    let tile_l2 = |x0: usize, x1: usize, y0: usize, y1: usize, dx: i32, dy: i32| -> f32 {
        let (mut err, mut cnt) = (0.0f32, 0u32);
        for y in (y0..y1).step_by(2) {
            let ay = y as i32 + dy;
            if !(0..PROXY_H as i32).contains(&ay) { continue; }
            let (r_row, a_row) = (y * PROXY_W, ay as usize * PROXY_W);
            for x in (x0..x1).step_by(2) {
                let ax = x as i32 + dx;
                if !(0..PROXY_W as i32).contains(&ax) { continue; }
                let d = alt_p.data[a_row + ax as usize] - ref_p.data[r_row + x];
                err += d * d;
                cnt += 1;
            }
        }
        if cnt > 4 { err / cnt as f32 } else { f32::MAX }
    };

    // 1. Global coarse L2 search over central 75% (±4 proxy pixels)
    let (mut best_gx, mut best_gy, mut best_err) = (0i32, 0i32, f32::MAX);
    for dy in -4..=4 {
        for dx in -4..=4 {
            let e = tile_l2(16, PROXY_W - 16, 12, PROXY_H - 12, dx, dy);
            if e < best_err { best_err = e; best_gx = dx; best_gy = dy; }
        }
    }

    // 2. Local 8x6 tile refinement + quadratic sub-pixel parabola fit
    let (tw, th) = (PROXY_W / TILE_X, PROXY_H / TILE_Y);
    let mut dst = 0;
    for ty in 0..TILE_Y {
        let (y0, y1) = (ty * th, (ty + 1) * th);
        for tx in 0..TILE_X {
            let (x0, x1) = (tx * tw, (tx + 1) * tw);
            let (mut lx, mut ly, mut e0) = (best_gx, best_gy, f32::MAX);
            for dy in (best_gy - 2)..=(best_gy + 2) {
                for dx in (best_gx - 2)..=(best_gx + 2) {
                    let e = tile_l2(x0, x1, y0, y1, dx, dy);
                    if e < e0 { e0 = e; lx = dx; ly = dy; }
                }
            }

            let (ex_m, ex_p) = (tile_l2(x0, x1, y0, y1, lx - 1, ly), tile_l2(x0, x1, y0, y1, lx + 1, ly));
            let (ey_m, ey_p) = (tile_l2(x0, x1, y0, y1, lx, ly - 1), tile_l2(x0, x1, y0, y1, lx, ly + 1));
            let (den_x, den_y) = (ex_m - 2.0 * e0 + ex_p, ey_m - 2.0 * e0 + ey_p);
            let fx = if den_x > 1e-6 { (0.5 * (ex_m - ex_p) / den_x).clamp(-0.5, 0.5) } else { 0.0 };
            let fy = if den_y > 1e-6 { (0.5 * (ey_m - ey_p) / den_y).clamp(-0.5, 0.5) } else { 0.0 };

            let quad_dx = ((lx as f32 + fx) * ref_p.quad_step_x as f32).clamp(-31.0, 31.0);
            let quad_dy = ((ly as f32 + fy) * ref_p.quad_step_y as f32).clamp(-31.0, 31.0);

            out_rgba[dst]     = (((quad_dx + 32.0) / 64.0).clamp(0.0, 1.0) * 255.0) as u8;
            out_rgba[dst + 1] = (((quad_dy + 32.0) / 64.0).clamp(0.0, 1.0) * 255.0) as u8;
            out_rgba[dst + 2] = 0;
            out_rgba[dst + 3] = 255;
            dst += 4;
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_exposure_invariant_alignment_on_minus_2ev_bracket() {
        let (w, h) = (256usize, 192usize);
        let (mut f0, mut f_under) = (vec![0u8; w * h * 2], vec![0u8; w * h * 2]);
        for y in 0..h {
            for x in 0..w {
                let v = (200 + ((x * 7 + y * 13) % 700)) as u16;
                let idx = (y * w + x) * 2;
                f0[idx..idx + 2].copy_from_slice(&v.to_le_bytes());
                f_under[idx..idx + 2].copy_from_slice(&(v / 4).to_le_bytes()); // -2.0 EV!
            }
        }
        let mut out = vec![0u8; TILE_X * TILE_Y * 4];
        assert!(compute_motion_field_rgba(&f0, &f_under, w, h, &mut out));
        for i in 0..(TILE_X * TILE_Y) {
            assert!((out[i * 4] as i32 - 127).abs() <= 2);
            assert!((out[i * 4 + 1] as i32 - 127).abs() <= 2);
        }
    }
}
