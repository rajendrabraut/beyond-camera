//! Entry points for `desktop/renderer/engine.js`. JavaScript asks for memory, copies the frames in one after the
//! other, calls `run` and copies the picture out.

use crate::{Params, process};

#[unsafe(no_mangle)]
extern "C" fn reserve(bytes: usize) -> *mut u8 {
    Box::leak(vec![0u8; bytes].into_boxed_slice()).as_mut_ptr()
}

/// # Safety
/// `at` and `bytes` must come from one `reserve` or from `run`'s result, released once.
#[unsafe(no_mangle)]
unsafe extern "C" fn release(at: *mut u8, bytes: usize) {
    drop(unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(at, bytes)) });
}

/// Returns three numbers: the picture's address, width and height.
/// # Safety
/// `at` must hold `count` frames of w x h RGBA pixels.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
unsafe extern "C" fn run(
    at: *const u8, w: usize, h: usize, count: usize, hdr: bool, recover: bool,
    shadows: f32, highlights: f32, chroma: f32, sharpen: f32, saturation: f32, gain: f32, grain: f32,
) -> *const [usize; 3] {
    let all = unsafe { std::slice::from_raw_parts(at, w * h * 4 * count) };
    let frames: Vec<&[u8]> = all.chunks_exact(w * h * 4).collect();
    let p = Params { shadows, highlights, chroma, sharpen, saturation, gain, grain, adapt: 0.0 };
    let (w, h, px) = process(w, h, &frames, &p, hdr, recover);
    static mut RESULT: [usize; 3] = [0; 3];
    let picture = Box::leak(px.into_boxed_slice()).as_mut_ptr() as usize;
    // SAFETY: WebAssembly runs this on one thread, and JavaScript reads the result before the next call.
    unsafe {
        RESULT = [picture, w, h];
        &raw const RESULT
    }
}
