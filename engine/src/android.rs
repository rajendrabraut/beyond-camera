//! Entry points for `RustEngine.kt`. Pixels are read straight from Android bitmaps (ARGB_8888 is RGBA in memory).
//!
//! A burst is a handle: `burstNew`, then `burstAdd` a quarter-size bitmap per frame, `burstAlign`, then for each band
//! `burstRows` per frame followed by `burstMerge`, and `burstFree`. Bands keep memory low at full sensor size.

use crate::merge::{Band, Burst, Luma};
use crate::{Params, Rgba, detail, finish};
use std::ffi::c_void;

type Env = *mut c_void;
type Object = *mut c_void;

#[repr(C)]
#[derive(Default)]
struct Info {
    width: u32,
    height: u32,
    stride: u32,
    format: i32,
    flags: u32,
}

#[link(name = "jnigraphics")]
unsafe extern "C" {
    fn AndroidBitmap_getInfo(env: Env, bitmap: Object, info: *mut Info) -> i32;
    fn AndroidBitmap_lockPixels(env: Env, bitmap: Object, pixels: *mut *mut c_void) -> i32;
    fn AndroidBitmap_unlockPixels(env: Env, bitmap: Object) -> i32;
}

const RGBA_8888: i32 = 1;

/// Runs `work` on the bitmap's pixels. False when it isn't a tightly packed ARGB_8888 bitmap.
fn with_pixels(env: Env, bitmap: Object, work: impl FnOnce(usize, usize, &mut [u8]) -> bool) -> bool {
    let mut info = Info::default();
    let mut pixels = std::ptr::null_mut();
    // SAFETY: `env` and `bitmap` come from the JVM for this call. The pixels stay locked while `work` uses them, and
    // the slice covers exactly the bitmap because its rows are checked to have no padding.
    unsafe {
        if AndroidBitmap_getInfo(env, bitmap, &mut info) != 0 || info.format != RGBA_8888 || info.stride != info.width * 4 {
            return false;
        }
        if AndroidBitmap_lockPixels(env, bitmap, &mut pixels) != 0 || pixels.is_null() {
            return false;
        }
        let (w, h) = (info.width as usize, info.height as usize);
        let done = work(w, h, std::slice::from_raw_parts_mut(pixels as *mut u8, w * h * 4));
        AndroidBitmap_unlockPixels(env, bitmap);
        done
    }
}

struct Session {
    burst: Burst,
    /// The current band of each frame, reused from band to band.
    rows: Vec<(usize, Vec<u8>)>,
}

fn session<'a>(handle: i64) -> &'a mut Session {
    // SAFETY: `handle` was made by burstNew, and RustEngine.kt uses it from one thread and never after burstFree.
    unsafe { &mut *(handle as *mut Session) }
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstNew(_: Env, _: Object, w: i32, h: i32, hdr: bool) -> i64 {
    let burst = Burst::new(w as usize, h as usize, hdr);
    Box::into_raw(Box::new(Session { burst, rows: vec![] })) as i64
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstFree(_: Env, _: Object, handle: i64) {
    // SAFETY: see `session`; this is the last use of the handle.
    drop(unsafe { Box::from_raw(handle as *mut Session) });
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstAdd(env: Env, _: Object, handle: i64, quarter: Object) -> bool {
    with_pixels(env, quarter, |w, h, px| {
        let s = session(handle);
        s.burst.add(Luma::of(Rgba { w, h, px }));
        s.rows.push((0, vec![]));
        true
    })
}

/// Returns the reference frame.
#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstAlign(_: Env, _: Object, handle: i64) -> i32 {
    let burst = &mut session(handle).burst;
    burst.align();
    burst.reference as i32
}

/// Rows of the frame needed to merge rows y0..y1, packed as top * 2^32 + bottom.
#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstSpan(_: Env, _: Object, handle: i64, frame: i32, y0: i32, y1: i32) -> i64 {
    let (top, bottom) = session(handle).burst.span(frame as usize, y0 as usize, y1 as usize);
    (top as i64) << 32 | bottom as i64
}

/// Hands over rows of one frame; a null bitmap means the frame has nothing for this band.
#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstRows(env: Env, _: Object, handle: i64, frame: i32, top: i32, rows: Object) -> bool {
    let s = session(handle);
    let slot = &mut s.rows[frame as usize];
    slot.0 = top as usize;
    slot.1.clear();
    rows.is_null()
        || with_pixels(env, rows, |w, _, px| {
            slot.1.extend_from_slice(px);
            w == s.burst.w
        })
}

/// Measures the noise from the rows handed over (the middle of the photo).
#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstMeasure(_: Env, _: Object, handle: i64) {
    let Session { burst, rows } = session(handle);
    burst.measure(&bands(rows));
}

/// Merges the rows handed over into rows y0..y1 of the photo.
#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstMerge(env: Env, _: Object, handle: i64, y0: i32, y1: i32, out: Object) -> bool {
    let Session { burst, rows } = session(handle);
    with_pixels(env, out, |w, h, px| {
        let (y0, y1) = (y0 as usize, y1 as usize);
        let covered = rows.get(burst.reference).is_some_and(|(top, px)| *top == y0 && px.len() >= (y1 - y0) * w * 4);
        if w != burst.w || y1 > h || !covered {
            return false;
        }
        burst.merge(y0, &bands(rows), &mut px[y0 * w * 4..y1 * w * 4]);
        true
    })
}

/// Recovers detail from whole frames of a low-resolution camera into a bitmap twice as wide and high.
/// False when the camera held still, so there is nothing to recover.
#[unsafe(no_mangle)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_burstRecover(env: Env, _: Object, handle: i64, out: Object) -> bool {
    let Session { burst, rows } = session(handle);
    let frames: Vec<&[u8]> = rows.iter().map(|(_, px)| &px[..]).collect();
    if frames.iter().any(|px| px.len() != burst.w * burst.h * 4) {
        return false;
    }
    let size = (burst.w * detail::LARGE, burst.h * detail::LARGE);
    with_pixels(env, out, |w, h, px| (w, h) == size && detail::recover(burst, &frames, px))
}

/// Finishes a photo in place. `handle` is the burst it was merged from, or 0.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
extern "system" fn Java_com_beyond_camera_engine_RustEngine_finish(
    env: Env, _: Object, handle: i64, photo: Object,
    shadows: f32, highlights: f32, chroma: f32, sharpen: f32, saturation: f32, gain: f32, grain: f32, adapt: f32,
) -> bool {
    let limit = if handle == 0 { None } else { session(handle).burst.temporal.as_ref() };
    let p = Params { shadows, highlights, chroma, sharpen, saturation, gain, grain, adapt };
    with_pixels(env, photo, |w, h, px| {
        finish::finish(w, h, px, &p, limit);
        true
    })
}

fn bands(rows: &[(usize, Vec<u8>)]) -> Vec<Band<'_>> {
    rows.iter().map(|(top, px)| Band { top: *top, px }).collect()
}
