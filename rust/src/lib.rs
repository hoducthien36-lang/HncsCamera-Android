#![allow(unused_mut, clippy::too_many_arguments)]
//! `hncs-core` — Pure Rust Native Computational Photography & Color Science Engine.
//! Exposes a concise, panic-safe, zero-copy JNI bridge for `com.hncscam.app.nativecore.HncsNativeCore`.

pub mod burst_align;
pub mod ca_correct;
pub mod color_cloner;
pub mod color_math;
pub mod dcp_parser;
pub mod dct_merge;
pub mod depth3d;
pub mod guided_hdr;
pub mod mfsr_splat;

use jni::objects::{JByteArray, JByteBuffer, JClass, JFloatArray, JIntArray, JObjectArray};
use jni::sys::{jboolean, jfloat, jfloatArray, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

// --- Concise JNI Marshalling Helpers ---

fn return_f32_array(env: &mut JNIEnv, data: &[f32]) -> jfloatArray {
    let Ok(arr) = env.new_float_array(data.len() as i32) else { return std::ptr::null_mut(); };
    if env.set_float_array_region(&arr, 0, data).is_err() { return std::ptr::null_mut(); }
    arr.into_raw()
}

fn direct_buf_raw(env: &JNIEnv, buf: &JByteBuffer) -> Option<(*mut u8, usize)> {
    if buf.as_raw().is_null() { return None; }
    let (Ok(ptr), Ok(cap)) = (env.get_direct_buffer_address(buf), env.get_direct_buffer_capacity(buf)) else {
        return None;
    };
    if ptr.is_null() || cap == 0 { None } else { Some((ptr, cap)) }
}

fn direct_buf_array(env: &mut JNIEnv, arr: &JObjectArray) -> Option<Vec<(*mut u8, usize)>> {
    let n = env.get_array_length(arr).ok()?.max(0) as usize;
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let obj = env.get_object_array_element(arr, i as i32).ok()?;
        let bb = JByteBuffer::from(obj);
        out.push(direct_buf_raw(env, &bb)?);
    }
    Some(out)
}

fn read_f32_vec(env: &JNIEnv, arr: &JFloatArray, len: usize) -> Option<Vec<f32>> {
    let actual = env.get_array_length(arr).ok()?.max(0) as usize;
    if actual < len { return None; }
    let mut v = vec![0.0f32; len];
    if len > 0 { env.get_float_array_region(arr, 0, &mut v).ok()?; }
    Some(v)
}

fn read_i32_vec(env: &JNIEnv, arr: &JIntArray, len: usize) -> Option<Vec<i32>> {
    let actual = env.get_array_length(arr).ok()?.max(0) as usize;
    if actual < len { return None; }
    let mut v = vec![0i32; len];
    if len > 0 { env.get_int_array_region(arr, 0, &mut v).ok()?; }
    Some(v)
}

// --- JNI Exports (1-to-1 with HncsNativeCore.kt) ---

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeEngineVersion(
    _env: JNIEnv,
    _cls: JClass,
) -> jint {
    1120
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeSolveSigmoid<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    contrast: f64, skew: f64,
    atten_r: f64, atten_g: f64, atten_b: f64,
    rot_r: f64, rot_g: f64, rot_b: f64,
    purity_recovery: f64,
) -> jfloatArray {
    match catch_unwind(|| color_math::solve_darktable_sigmoid(
        contrast, skew, [atten_r, atten_g, atten_b], [rot_r, rot_g, rot_b], purity_recovery,
    )) {
        Ok(packed) => return_f32_array(&mut env, &packed),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeEvalPchip<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    xs_arr: JFloatArray<'local>, ys_arr: JFloatArray<'local>, num_samples: jint,
) -> jfloatArray {
    let (Ok(nx), Ok(ny)) = (env.get_array_length(&xs_arr), env.get_array_length(&ys_arr)) else { return std::ptr::null_mut(); };
    let n = nx.min(ny).max(0) as usize;
    let (Some(xs), Some(ys)) = (read_f32_vec(&env, &xs_arr, n), read_f32_vec(&env, &ys_arr, n)) else { return std::ptr::null_mut(); };
    match catch_unwind(|| color_math::eval_pchip_curve(&xs, &ys, num_samples.max(2) as usize)) {
        Ok(out) => return_f32_array(&mut env, &out),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeAlignRawFrame<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    ref_buf: JByteBuffer<'local>, alt_buf: JByteBuffer<'local>,
    width: jint, height: jint, out_motion_buf: JByteBuffer<'local>,
) -> jboolean {
    let (Some((rp, rc)), Some((ap, ac)), Some((op, oc))) = (
        direct_buf_raw(&env, &ref_buf), direct_buf_raw(&env, &alt_buf), direct_buf_raw(&env, &out_motion_buf),
    ) else { return JNI_FALSE; };
    if width <= 0 || height <= 0 { return JNI_FALSE; }
    let ok = catch_unwind(AssertUnwindSafe(|| unsafe {
        burst_align::compute_motion_field_rgba(
            std::slice::from_raw_parts(rp, rc), std::slice::from_raw_parts(ap, ac),
            width as usize, height as usize, std::slice::from_raw_parts_mut(op, oc),
        )
    })).unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeComputeGuidedHdr<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    meter_buf: JByteBuffer<'local>, width: jint, height: jint,
    user_ev: jfloat, noise_s: jfloat, noise_o: jfloat, frame_count: jint,
    out_gain_buf: JByteBuffer<'local>,
) -> jfloatArray {
    let (Some((mp, mc)), Some((op, oc))) = (direct_buf_raw(&env, &meter_buf), direct_buf_raw(&env, &out_gain_buf)) else {
        return std::ptr::null_mut();
    };
    if width <= 0 || height <= 0 { return std::ptr::null_mut(); }
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        guided_hdr::compute_guided_hdr(
            std::slice::from_raw_parts(mp, mc), width as usize, height as usize,
            user_ev, noise_s, noise_o, frame_count.max(1) as usize,
            std::slice::from_raw_parts_mut(op, oc),
        )
    })) {
        Ok(stats) => return_f32_array(&mut env, &stats),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeEstimateDepth3d<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    argb_arr: JIntArray<'local>, width: jint, height: jint,
    mask_buf: JByteBuffer<'local>, mask_w: jint, mask_h: jint, has_portrait: jboolean,
    focus_x: jfloat, focus_y: jfloat,
    out_rgba_buf: JByteBuffer<'local>, out_floats_arr: JFloatArray<'local>,
) -> jfloat {
    if width <= 0 || height <= 0 { return 0.3; }
    let n = (width as usize) * (height as usize);
    let (Some(pixels), Some((op, oc))) = (read_i32_vec(&env, &argb_arr, n), direct_buf_raw(&env, &out_rgba_buf)) else { return 0.3; };
    let mask_raw = if has_portrait == JNI_TRUE { direct_buf_raw(&env, &mask_buf) } else { None };
    let mut floats = vec![0.0f32; n];
    let focus = catch_unwind(AssertUnwindSafe(|| unsafe {
        depth3d::estimate_depth_3d(
            &pixels, width as usize, height as usize,
            mask_raw.map(|(p, c)| std::slice::from_raw_parts(p, c)),
            mask_w.max(0) as usize, mask_h.max(0) as usize, has_portrait == JNI_TRUE,
            focus_x, focus_y, std::slice::from_raw_parts_mut(op, oc), &mut floats,
        )
    })).unwrap_or(0.3);
    let _ = env.set_float_array_region(&out_floats_arr, 0, &floats);
    focus
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeCloneReferenceStyle<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    argb_arr: JIntArray<'local>, out_hsv_arr: JFloatArray<'local>, out_curve_arr: JFloatArray<'local>,
) -> jboolean {
    let Ok(n) = env.get_array_length(&argb_arr) else { return JNI_FALSE; };
    let Some(pixels) = read_i32_vec(&env, &argb_arr, n.max(0) as usize) else { return JNI_FALSE; };
    let mut hsv = vec![0.0f32; color_cloner::CLONE_V * color_cloner::CLONE_H * color_cloner::CLONE_S * 4];
    let mut curve = vec![0.0f32; 256];
    let ok = catch_unwind(AssertUnwindSafe(|| color_cloner::clone_reference_style(&pixels, &mut hsv, &mut curve))).unwrap_or(false);
    if !ok || env.set_float_array_region(&out_hsv_arr, 0, &hsv).is_err() || env.set_float_array_region(&out_curve_arr, 0, &curve).is_err() {
        return JNI_FALSE;
    }
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeParseCubeLut<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>, bytes_arr: JByteArray<'local>,
) -> jfloatArray {
    let Ok(bytes) = env.convert_byte_array(&bytes_arr) else { return std::ptr::null_mut(); };
    match catch_unwind(|| dcp_parser::parse_cube_lut(&bytes)) {
        Ok(Some(packed)) => return_f32_array(&mut env, &packed),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeParseDcpProfile<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    bytes_arr: JByteArray<'local>, out_meta_int: JIntArray<'local>, out_meta_float: JFloatArray<'local>,
) -> jfloatArray {
    let Ok(bytes) = env.convert_byte_array(&bytes_arr) else { return std::ptr::null_mut(); };
    let Ok(Some(dcp)) = catch_unwind(|| dcp_parser::parse_dcp_profile(&bytes)) else { return std::ptr::null_mut(); };
    let meta_i = [dcp.hue_divs, dcp.sat_divs, dcp.val_divs, dcp.srgb_encoded as i32, dcp.has_tone_curve as i32];
    if env.set_int_array_region(&out_meta_int, 0, &meta_i).is_err()
        || env.set_float_array_region(&out_meta_float, 0, &[dcp.baseline_exp_ev]).is_err()
    {
        return std::ptr::null_mut();
    }
    let mut packed = dcp.hsv_rgba;
    if dcp.has_tone_curve { packed.extend_from_slice(&dcp.curve_256); }
    return_f32_array(&mut env, &packed)
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeEstimateRadialCaRgba<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>, rgba_buf: JByteBuffer<'local>, width: jint, height: jint,
) -> jfloatArray {
    let Some((ptr, cap)) = direct_buf_raw(&env, &rgba_buf) else { return std::ptr::null_mut(); };
    if width <= 0 || height <= 0 { return std::ptr::null_mut(); }
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        ca_correct::estimate_radial_ca_from_rgba(std::slice::from_raw_parts(ptr, cap), width as usize, height as usize)
    })) {
        Ok(kb) => return_f32_array(&mut env, &kb),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeEstimateRadialCaArgb<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>, argb_arr: JIntArray<'local>, width: jint, height: jint,
) -> jfloatArray {
    if width <= 0 || height <= 0 { return std::ptr::null_mut(); }
    let Some(pixels) = read_i32_vec(&env, &argb_arr, (width as usize) * (height as usize)) else { return std::ptr::null_mut(); };
    match catch_unwind(AssertUnwindSafe(|| ca_correct::estimate_radial_ca_from_argb(&pixels, width as usize, height as usize))) {
        Ok(kb) => return_f32_array(&mut env, &kb),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeMergeBracketedDct<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    frame_bufs: JObjectArray<'local>, motion_bufs: JObjectArray<'local>, ratios_arr: JFloatArray<'local>,
    width: jint, height: jint, black_arr: JFloatArray<'local>, white_level: jfloat,
    noise_s: jfloat, noise_o: jfloat, out_hdr_f32_buf: JByteBuffer<'local>,
) -> jboolean {
    if width <= 0 || height <= 0 { return JNI_FALSE; }
    let (Some(f_ptrs), Some(m_ptrs), Some((op, oc))) = (
        direct_buf_array(&mut env, &frame_bufs), direct_buf_array(&mut env, &motion_bufs), direct_buf_raw(&env, &out_hdr_f32_buf),
    ) else { return JNI_FALSE; };
    if f_ptrs.is_empty() || oc < (width as usize) * (height as usize) * 4 { return JNI_FALSE; }
    let (Some(ratios), Some(blk_v)) = (read_f32_vec(&env, &ratios_arr, f_ptrs.len()), read_f32_vec(&env, &black_arr, 4)) else { return JNI_FALSE; };
    let black = [blk_v[0], blk_v[1], blk_v[2], blk_v[3]];

    let ok = catch_unwind(AssertUnwindSafe(|| unsafe {
        let f_slices: Vec<&[u8]> = f_ptrs.iter().map(|&(p, c)| std::slice::from_raw_parts(p, c)).collect();
        let m_slices: Vec<&[u8]> = m_ptrs.iter().map(|&(p, c)| std::slice::from_raw_parts(p, c)).collect();
        dct_merge::merge_bracketed_dct_bayer(
            &f_slices, &m_slices, &ratios, width as usize, height as usize,
            black, white_level, noise_s, noise_o, std::slice::from_raw_parts_mut(op as *mut f32, oc / 4),
        )
    })).unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_hncscam_app_nativecore_HncsNativeCore_nativeMfsrBayerSplat<'local>(
    mut env: JNIEnv<'local>, _cls: JClass<'local>,
    frame_bufs: JObjectArray<'local>, ratios_arr: JFloatArray<'local>,
    raw_w: jint, raw_h: jint, cfa_pattern: jint, black_arr: JFloatArray<'local>, white_level: jfloat,
    wb_arr: JFloatArray<'local>, noise_s: jfloat, noise_o: jfloat,
    zoom: jfloat, out_w: jint, out_h: jint, out_rgba_f32_buf: JByteBuffer<'local>,
) -> jboolean {
    if raw_w <= 0 || raw_h <= 0 || out_w <= 0 || out_h <= 0 { return JNI_FALSE; }
    let (Some(f_ptrs), Some((op, oc))) = (direct_buf_array(&mut env, &frame_bufs), direct_buf_raw(&env, &out_rgba_f32_buf)) else { return JNI_FALSE; };
    if f_ptrs.len() < 2 || oc < (out_w as usize) * (out_h as usize) * 16 { return JNI_FALSE; }
    let (Some(ratios), Some(blk_v), Some(wb_v)) = (
        read_f32_vec(&env, &ratios_arr, f_ptrs.len()), read_f32_vec(&env, &black_arr, 4), read_f32_vec(&env, &wb_arr, 3),
    ) else { return JNI_FALSE; };

    let ok = catch_unwind(AssertUnwindSafe(|| unsafe {
        let f_slices: Vec<&[u8]> = f_ptrs.iter().map(|&(p, c)| std::slice::from_raw_parts(p, c)).collect();
        mfsr_splat::mfsr_bayer_splat_zoom(
            &f_slices, &ratios, raw_w as usize, raw_h as usize, cfa_pattern,
            [blk_v[0], blk_v[1], blk_v[2], blk_v[3]], white_level, [wb_v[0], wb_v[1], wb_v[2]],
            noise_s, noise_o, zoom, out_w as usize, out_h as usize,
            std::slice::from_raw_parts_mut(op as *mut f32, oc / 4),
        )
    })).unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}
