//! Beyond Camera image engine, shared by the phone and desktop apps.
//!
//! Follows published, openly documented methods (no code copied):
//! - Burst alignment and robust merging after Google's HDR+ paper (Hasinoff et al., 2016) and its open
//!   analysis by Monod, Delon and Veit (IPOL 2021).
//! - HDR merging of bracketed exposures in linear light, weighted by how well exposed each pixel is, after
//!   Mertens, Kautz and Van Reeth, "Exposure Fusion" (2007).
//! - Detail recovery from hand shake after Wronski et al., "Handheld Multi-Frame Super-Resolution" (2019).
//! - Grain removal with a self-guided filter (He, Sun and Tang, 2010).
//!
//! Images are 8-bit RGBA, which is how both Android bitmaps and browser canvases lay out their pixels.

#[cfg(target_os = "android")]
mod android;
pub mod detail;
pub mod finish;
pub mod merge;
pub mod noise;
mod par;
#[cfg(target_family = "wasm")]
mod wasm;

use std::sync::LazyLock;

#[derive(Clone, Copy)]
pub struct Rgba<'a> {
    pub w: usize,
    pub h: usize,
    pub px: &'a [u8],
}

#[derive(Clone, Copy, Debug)]
pub struct Params {
    /// 0..1: how much dark areas are lifted.
    pub shadows: f32,
    /// 0..1: how much bright areas are held back.
    pub highlights: f32,
    /// 0..1: colour-noise reduction.
    pub chroma: f32,
    /// 0..1: sharpening.
    pub sharpen: f32,
    pub saturation: f32,
    /// Overall brightening in linear light.
    pub gain: f32,
    /// 0..1: grain reduction. Follows the measured noise, so clean photos are untouched.
    pub grain: f32,
    /// 0..1: how far the settings above follow the photo itself (backlight, dim or flat light, noise). 0 keeps them.
    pub adapt: f32,
}

/// Merges frames that are all in memory and finishes the result. With `hdr` the first frame must be the
/// normal exposure. Returns the picture and its size, which is larger when detail was recovered.
pub fn process(w: usize, h: usize, frames: &[&[u8]], p: &Params, hdr: bool, recover: bool) -> (usize, usize, Vec<u8>) {
    let mut out = vec![0u8; w * h * 4];
    if frames.len() < 2 || w < merge::TILE * 2 || h < merge::TILE * 2 {
        out.copy_from_slice(frames[0]);
        finish::finish(w, h, &mut out, p, None);
        return (w, h, out);
    }
    let mut burst = merge::Burst::new(w, h, hdr);
    for px in frames {
        burst.add(merge::Luma::quarter(Rgba { w, h, px }));
    }
    burst.align();
    let bands: Vec<merge::Band> = frames.iter().map(|px| merge::Band { top: 0, px }).collect();
    burst.measure(&bands);
    if recover && !hdr {
        let (bw, bh) = (w * detail::LARGE, h * detail::LARGE);
        let mut big = vec![0u8; bw * bh * 4];
        if detail::recover(&burst, frames, &mut big) {
            finish::finish(bw, bh, &mut big, p, None);
            return (bw, bh, big);
        }
    }
    burst.merge(0, &bands, &mut out);
    finish::finish(w, h, &mut out, p, burst.temporal.as_ref());
    (w, h, out)
}

pub(crate) fn luma(p: &[u8]) -> u32 {
    (p[0] as u32 * 77 + p[1] as u32 * 150 + p[2] as u32 * 29) >> 8
}

static TO_LIN: LazyLock<[f32; 256]> = LazyLock::new(|| {
    std::array::from_fn(|v| {
        let c = v as f32 / 255.0;
        if c <= 0.04045 { c / 12.92 } else { ((c + 0.055) / 1.055).powf(2.4) }
    })
});
static FROM_LIN: LazyLock<[u8; 4097]> = LazyLock::new(|| {
    std::array::from_fn(|v| {
        let c = v as f32 / 4096.0;
        let s = if c <= 0.0031308 { c * 12.92 } else { 1.055 * c.powf(1.0 / 2.4) - 0.055 };
        (s * 255.0 + 0.5) as u8
    })
});

pub(crate) fn to_lin(v: u8) -> f32 {
    TO_LIN[v as usize]
}

pub(crate) fn from_lin(v: f32) -> u8 {
    FROM_LIN[((v * 4096.0) as usize).min(4096)]
}
