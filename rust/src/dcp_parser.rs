//! Memory-safe pure Rust binary parser for Adobe DNG Camera Profiles (.dcp) and .cube 3D LUTs.

use crate::color_math::eval_pchip_curve;

/// Parses an Adobe/DaVinci `.cube` 3D LUT. Returns `[lut_size_as_f32, r, g, b, 1.0, ...]`.
pub fn parse_cube_lut(bytes: &[u8]) -> Option<Vec<f32>> {
    let text = std::str::from_utf8(bytes).ok()?.trim_start_matches('\u{feff}');
    let mut lut_size = 0usize;
    let mut out = Vec::with_capacity(1 + 33 * 33 * 33 * 4);
    out.push(0.0);

    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some(rest) = line.strip_prefix("LUT_3D_SIZE") {
            lut_size = rest.trim().split_whitespace().next()?.parse().ok()?;
            continue;
        }
        let first = line.as_bytes()[0];
        if first.is_ascii_digit() || first == b'-' || first == b'.' {
            let mut it = line.split_whitespace();
            if let (Some(a), Some(b), Some(c)) = (it.next(), it.next(), it.next()) {
                if let (Ok(r), Ok(g), Ok(bl)) = (a.parse::<f32>(), b.parse::<f32>(), c.parse::<f32>()) {
                    out.push(r.clamp(0.0, 1.0));
                    out.push(g.clamp(0.0, 1.0));
                    out.push(bl.clamp(0.0, 1.0));
                    out.push(1.0);
                }
            }
        }
    }

    if (2..=65).contains(&lut_size) && out.len() == 1 + lut_size * lut_size * lut_size * 4 {
        out[0] = lut_size as f32;
        Some(out)
    } else {
        None
    }
}

pub struct ParsedDcp {
    pub hue_divs: i32,
    pub sat_divs: i32,
    pub val_divs: i32,
    pub srgb_encoded: bool,
    pub has_tone_curve: bool,
    pub baseline_exp_ev: f32,
    pub hsv_rgba: Vec<f32>,
    pub curve_256: Vec<f32>,
}

fn rd_u16(b: &[u8], off: usize, le: bool) -> Option<u16> {
    let s: [u8; 2] = b.get(off..off + 2)?.try_into().ok()?;
    Some(if le { u16::from_le_bytes(s) } else { u16::from_be_bytes(s) })
}

fn rd_u32(b: &[u8], off: usize, le: bool) -> Option<u32> {
    let s: [u8; 4] = b.get(off..off + 4)?.try_into().ok()?;
    Some(if le { u32::from_le_bytes(s) } else { u32::from_be_bytes(s) })
}

fn rd_f32(b: &[u8], off: usize, le: bool) -> Option<f32> {
    let s: [u8; 4] = b.get(off..off + 4)?.try_into().ok()?;
    Some(if le { f32::from_le_bytes(s) } else { f32::from_be_bytes(s) })
}

fn rd_f64(b: &[u8], off: usize, le: bool) -> Option<f64> {
    let s: [u8; 8] = b.get(off..off + 8)?.try_into().ok()?;
    Some(if le { f64::from_le_bytes(s) } else { f64::from_be_bytes(s) })
}

fn type_size(t: u16) -> usize {
    match t {
        1 | 2 | 6 | 7 => 1,
        3 | 8 => 2,
        4 | 9 | 11 => 4,
        5 | 10 | 12 => 8,
        _ => 1,
    }
}

fn data_pos(bytes: &[u8], ty: u16, count: usize, val_off_field: usize, le: bool) -> Option<usize> {
    if count.checked_mul(type_size(ty))? <= 4 {
        Some(val_off_field)
    } else {
        Some(rd_u32(bytes, val_off_field, le)? as usize)
    }
}

fn read_ints(bytes: &[u8], ty: u16, count: usize, val_off: usize, le: bool) -> Option<Vec<i32>> {
    let pos = data_pos(bytes, ty, count, val_off, le)?;
    let tb = type_size(ty);
    if count == 0 || pos.checked_add(count.checked_mul(tb)?)? > bytes.len() {
        return None;
    }
    let mut out = Vec::with_capacity(count);
    for i in 0..count {
        let v = match ty {
            3 => rd_u16(bytes, pos + i * 2, le)? as i32,
            4 | 9 => rd_u32(bytes, pos + i * 4, le)? as i32,
            _ => bytes[pos + i] as i32,
        };
        out.push(v);
    }
    Some(out)
}

fn read_floats(bytes: &[u8], ty: u16, count: usize, val_off: usize, le: bool) -> Option<Vec<f32>> {
    let pos = data_pos(bytes, ty, count, val_off, le)?;
    let tb = type_size(ty);
    if count == 0 || pos.checked_add(count.checked_mul(tb)?)? > bytes.len() {
        return None;
    }
    let mut out = Vec::with_capacity(count);
    for i in 0..count {
        let v = match ty {
            11 => rd_f32(bytes, pos + i * 4, le)?,
            12 => rd_f64(bytes, pos + i * 8, le)? as f32,
            5 => {
                let num = rd_u32(bytes, pos + i * 8, le)? as f32;
                let den = rd_u32(bytes, pos + i * 8 + 4, le)? as f32;
                if den != 0.0 { num / den } else { 0.0 }
            }
            10 => {
                let num = rd_u32(bytes, pos + i * 8, le)? as i32 as f32;
                let den = rd_u32(bytes, pos + i * 8 + 4, le)? as i32 as f32;
                if den != 0.0 { num / den } else { 0.0 }
            }
            _ => 0.0,
        };
        out.push(v);
    }
    Some(out)
}

pub fn parse_dcp_profile(bytes: &[u8]) -> Option<ParsedDcp> {
    if bytes.len() < 12 { return None; }
    let le = match (bytes[0], bytes[1]) {
        (b'I', b'I') => true,
        (b'M', b'M') => false,
        _ => return None,
    };
    let magic = rd_u16(bytes, 2, le)?;
    if magic != 0x4352 && magic != 0x002A { return None; }

    let ifd_off = rd_u32(bytes, 4, le)? as usize;
    let entry_count = rd_u16(bytes, ifd_off, le)? as usize;

    let mut hsm_dims: Option<Vec<i32>> = None;
    let mut hsm_1: Option<Vec<f32>> = None;
    let mut hsm_2: Option<Vec<f32>> = None;
    let mut hsm_enc = 0i32;
    let mut look_dims: Option<Vec<i32>> = None;
    let mut look_data: Option<Vec<f32>> = None;
    let mut look_enc = 0i32;
    let mut curve_pairs: Option<Vec<f32>> = None;
    let mut baseline_ev = 0.0f32;

    for i in 0..entry_count {
        let Some(off) = ifd_off.checked_add(2).and_then(|b| b.checked_add(i.saturating_mul(12))) else { break; };
        if off + 12 > bytes.len() { break; }
        let tag = rd_u16(bytes, off, le)?;
        let ty = rd_u16(bytes, off + 2, le)?;
        let cnt = rd_u32(bytes, off + 4, le)? as usize;
        let val_off = off + 8;

        match tag {
            50937 => hsm_dims = read_ints(bytes, ty, cnt, val_off, le),
            50938 => hsm_1 = read_floats(bytes, ty, cnt, val_off, le),
            50939 => hsm_2 = read_floats(bytes, ty, cnt, val_off, le),
            51107 => hsm_enc = read_ints(bytes, ty, cnt, val_off, le).and_then(|v| v.first().copied()).unwrap_or(0),
            50981 => look_dims = read_ints(bytes, ty, cnt, val_off, le),
            50982 => look_data = read_floats(bytes, ty, cnt, val_off, le),
            51108 => look_enc = read_ints(bytes, ty, cnt, val_off, le).and_then(|v| v.first().copied()).unwrap_or(0),
            50940 => curve_pairs = read_floats(bytes, ty, cnt, val_off, le),
            51109 => baseline_ev = read_floats(bytes, ty, cnt, val_off, le).and_then(|v| v.first().copied()).unwrap_or(0.0),
            _ => {}
        }
    }

    let valid_dims = |d: &[i32], dat: &[f32]| -> bool {
        if d.len() < 3 || d[0] < 1 || d[1] < 1 || d[2] < 1 { return false; }
        let req = (d[0] as usize)
            .checked_mul(d[1] as usize)
            .and_then(|v| v.checked_mul(d[2] as usize))
            .and_then(|v| v.checked_mul(3));
        matches!(req, Some(r) if r <= dat.len())
    };
    let (hd, sd, vd, srgb_enc, triplets): (i32, i32, i32, bool, Vec<f32>) =
        if let (Some(d), Some(dat)) = (&look_dims, &look_data) {
            if valid_dims(d, dat) { (d[0], d[1], d[2], look_enc != 0, dat.clone()) }
            else { (1, 1, 1, true, vec![0.0, 1.0, 1.0]) }
        } else if let (Some(d), Some(dat)) = (&hsm_dims, hsm_2.as_ref().or(hsm_1.as_ref())) {
            if valid_dims(d, dat) { (d[0], d[1], d[2], hsm_enc != 0, dat.clone()) }
            else { (1, 1, 1, true, vec![0.0, 1.0, 1.0]) }
        } else {
            (1, 1, 1, true, vec![0.0, 1.0, 1.0])
        };

    let count = (hd * sd * vd) as usize;
    let mut hsv_rgba = Vec::with_capacity(count * 4);
    for i in 0..count {
        hsv_rgba.push(triplets[i * 3]);
        hsv_rgba.push(triplets[i * 3 + 1]);
        hsv_rgba.push(triplets[i * 3 + 2]);
        hsv_rgba.push(0.0);
    }

    let (has_curve, curve_256) = if let Some(pairs) = curve_pairs {
        if pairs.len() >= 4 && pairs.len() % 2 == 0 {
            let m = pairs.len() / 2;
            let xs: Vec<f32> = (0..m).map(|i| pairs[i * 2]).collect();
            let ys: Vec<f32> = (0..m).map(|i| pairs[i * 2 + 1]).collect();
            (true, eval_pchip_curve(&xs, &ys, 256))
        } else {
            (false, Vec::new())
        }
    } else {
        (false, Vec::new())
    };

    Some(ParsedDcp {
        hue_divs: hd,
        sat_divs: sd,
        val_divs: vd,
        srgb_encoded: srgb_enc,
        has_tone_curve: has_curve,
        baseline_exp_ev: baseline_ev.clamp(-2.0, 2.0),
        hsv_rgba,
        curve_256,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_tiny_cube_lut() {
        let mut s = String::from("TITLE \"UnitTest\"\nLUT_3D_SIZE 2\n");
        for b in 0..2 {
            for g in 0..2 {
                for r in 0..2 {
                    s.push_str(&format!("{r}.0 {g}.0 {b}.0\n"));
                }
            }
        }
        let parsed = parse_cube_lut(s.as_bytes()).expect("valid 2^3 cube");
        assert_eq!(parsed[0], 2.0);
        assert_eq!(parsed.len(), 1 + 8 * 4);
    }
}
