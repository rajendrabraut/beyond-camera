//! What the camera apps rely on. Sizes are small so the whole file runs in seconds.

use beyond_engine::{Params, Rgba, finish, noise, process};

const W: usize = 320;
const H: usize = 210; // not a multiple of the strips and tiles
const PLAIN: Params = Params { shadows: 0.0, highlights: 0.0, chroma: 0.45, sharpen: 0.0, saturation: 1.0, gain: 1.0, grain: 0.6, adapt: 0.0 };
const NIGHT: Params = Params { shadows: 0.4, highlights: 0.45, chroma: 0.85, sharpen: 0.3, saturation: 1.08, gain: 1.3, grain: 0.85, adapt: 0.0 };

fn paint(seed: u64, noise: f32, scene: impl Fn(f32, f32) -> f32) -> Vec<u8> {
    let mut s = seed;
    let mut next = || {
        s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        (s >> 40) as f32 / (1u64 << 24) as f32
    };
    (0..W * H)
        .flat_map(|k| {
            let gauss = (-2.0 * (next() + 1e-9).ln()).sqrt() * (6.2831853 * next()).cos();
            let v = (scene((k % W) as f32, (k / W) as f32) + gauss * noise).round() as u8;
            [v, v, v, 255]
        })
        .collect()
}

fn merge(frames: &[Vec<u8>], p: &Params, hdr: bool, recover: bool) -> (usize, usize, Vec<u8>) {
    let frames: Vec<&[u8]> = frames.iter().map(|f| &f[..]).collect();
    process(W, H, &frames, p, hdr, recover)
}

/// Mean and spread of green in a box.
fn stats(w: usize, px: &[u8], (x0, y0, x1, y1): (usize, usize, usize, usize)) -> (f32, f32) {
    let v: Vec<f32> = (y0..y1).flat_map(|y| (x0..x1).map(move |x| px[(y * w + x) * 4 + 1] as f32)).collect();
    let mean = v.iter().sum::<f32>() / v.len() as f32;
    (mean, (v.iter().map(|a| (a - mean).powi(2)).sum::<f32>() / v.len() as f32).sqrt())
}

fn wall(x: f32, _: f32) -> f32 {
    if x < 160.0 { 40.0 } else { 170.0 }
}

#[test]
fn measures_noise_per_brightness_and_is_not_fooled_by_a_slope() {
    let noisy = noise::measure(Rgba { w: W, h: H, px: &paint(1, 8.0, wall) }, None);
    assert!((noisy[40] - 8.0).abs() < 2.0, "{}", noisy[40]);
    let slope = noise::measure(Rgba { w: W, h: H, px: &paint(1, 0.0, |x, _| 20.0 + x * 0.6) }, None);
    assert!(slope.iter().all(|&n| n < 1.2));
}

#[test]
fn removes_grain_everywhere_and_keeps_the_edge() {
    let source = paint(2, 8.0, |x, _| if x < 160.0 { 60.0 } else { 160.0 });
    let mut px = source.clone();
    let n = noise::measure(Rgba { w: W, h: H, px: &px }, None);
    finish::remove_grain(W, H, &mut px, 1.0, &n);
    for y in (0..H - 16).step_by(16) {
        let at = (0, y, 150, y + 16); // every band, so the seams between strips are covered
        assert!(stats(W, &px, at).1 < 0.4 * stats(W, &source, at).1, "row {y}");
    }
    let edge = stats(W, &px, (160, 0, 161, H)).0 - stats(W, &px, (159, 0, 160, H)).0;
    assert!(edge > 90.0, "{edge}");
}

#[test]
fn leaves_a_clean_photo_alone() {
    let source = paint(1, 0.0, |x, _| 40.0 + x / 2.0);
    let mut px = source.clone();
    let n = noise::measure(Rgba { w: W, h: H, px: &px }, None);
    finish::remove_grain(W, H, &mut px, 0.85, &n);
    assert!(px == source);
}

#[test]
fn night_burst_loses_grain_and_gets_brighter() {
    let burst: Vec<_> = (1..7).map(|s| paint(s, 8.0, wall)).collect();
    let (_, _, out) = merge(&burst, &NIGHT, false, false);
    let (mean, spread) = stats(W, &out, (16, 16, 140, 190));
    assert!(mean > 45.0 && spread / mean < 0.08, "{mean} {spread}");
}

#[test]
fn follows_hand_movement_without_losing_detail() {
    let scene = |x: f32, y: f32| 110.0 + 50.0 * (x / 5.0).sin() * (y / 7.0).cos() + 30.0 * ((x + y) / 11.0).sin();
    let burst: Vec<_> = [0.0, 3.0, -6.0].map(|d| paint(3, 4.0, move |x, y| scene(x + d, y - d))).into();
    let area = (32, 32, 288, 180);
    let (got, want) = (stats(W, &merge(&burst, &PLAIN, false, false).2, area).1, stats(W, &paint(1, 0.0, scene), area).1);
    assert!(got > want * 0.9, "{got} of {want}");
}

#[test]
fn something_that_moved_leaves_no_ghost() {
    let square = |at: f32| paint(4, 3.0, move |x, y| if x >= at && x < at + 40.0 && (100.0..140.0).contains(&y) { 220.0 } else { 60.0 });
    let burst = [40.0, 140.0, 240.0].map(square);
    for (hdr, recover) in [(false, false), (true, false), (false, true)] {
        let (w, _, out) = merge(&burst, &PLAIN, hdr, recover);
        let s = w / W;
        let spots = [40, 140, 240].map(|x| stats(w, &out, ((x + 8) * s, 108 * s, (x + 32) * s, 132 * s)).0);
        assert_eq!((spots.iter().filter(|&&m| m > 190.0).count(), spots.iter().filter(|&&m| m < 80.0).count()), (1, 2), "{spots:?}");
    }
}

#[test]
fn texture_that_fills_the_picture_is_not_smoothed_away() {
    let weave = |x: f32, y: f32| 100.0 + 6.0 * (x * 1.3).sin() * (y * 1.1).sin();
    let burst: Vec<_> = (0..3).map(|_| paint(1, 0.0, weave)).collect();
    let with = merge(&burst, &NIGHT, false, false).2;
    assert!(with == merge(&burst, &Params { grain: 0.0, ..NIGHT }, false, false).2);
}

/// Scene light for the HDR tests: stripes in deep shadow on the left, stripes in glaring light on the right.
fn window(x: f32, _: f32) -> f32 {
    let stripe = if (x / 8.0) as i32 % 2 == 0 { 1.0 } else { 0.6 };
    stripe * if x < 160.0 { 0.012 } else { 3.0 }
}

fn exposed(seed: u64, light: f32) -> Vec<u8> {
    paint(seed, 1.5, move |x, y| {
        let c = (window(x, y) * light).min(1.0);
        255.0 * if c <= 0.0031308 { c * 12.92 } else { 1.055 * c.powf(1.0 / 2.4) - 0.055 }
    })
}

/// Brightness difference between the bright and the dim stripes, read from the middle of each stripe.
fn stripes(px: &[u8], x0: usize, x1: usize) -> f32 {
    let (mut on, mut off, mut n_on, mut n_off) = (0.0, 0.0, 0.0, 0.0);
    for x in (x0..x1).filter(|x| (2..6).contains(&(x % 8))) {
        let m = stats(W, px, (x, 20, x + 1, 190)).0;
        if (x / 8) % 2 == 0 { (on, n_on) = (on + m, n_on + 1.0) } else { (off, n_off) = (off + m, n_off + 1.0) }
    }
    on / n_on - off / n_off
}

#[test]
fn hdr_brings_back_highlights_and_keeps_shadows() {
    let burst = [exposed(1, 1.0), exposed(2, 0.25), exposed(3, 4.0)];
    assert!(stripes(&burst[0], 176, 304) < 2.0, "the normal exposure is blown out");
    let out = merge(&burst, &PLAIN, true, false).2;
    // Before 1.5 the window's stripes came back at under 2 levels apart and the window turned grey (204).
    assert!(stripes(&out, 176, 304) > 8.0, "highlights {}", stripes(&out, 176, 304));
    assert!(stripes(&out, 16, 144) > 4.0, "shadows {}", stripes(&out, 16, 144));
    let (window, room) = (stats(W, &out, (170, 20, 310, 190)).0, stats(W, &out, (10, 20, 150, 190)).0);
    assert!(window > 225.0, "a bright window is not grey: {window}");
    assert!(window > room + 150.0, "the window stays the brightest part");
}

#[test]
fn detail_is_recovered_only_when_the_camera_moved() {
    let still: Vec<_> = (1..5).map(|s| paint(s, 2.0, |x, y| 110.0 + 50.0 * (x / 5.0).sin() * (y / 7.0).cos())).collect();
    assert_eq!(merge(&still, &PLAIN, false, true).0, W);
    // Stripes finer than the camera's pixels can show: 1.8 pixels per pair, seen from four different places.
    let fine = |shift: f32| move |x: f32, y: f32| 110.0 + 50.0 * ((x + shift) / 9.0).sin() * (y / 7.0).cos() + 25.0 * ((x + shift) * 6.2831853 / 1.8).sin();
    let moved: Vec<_> = [0.0, 0.5, 1.25, 2.75].map(|d| paint(1, 1.0, fine(d))).into();
    let (w, h, _) = merge(&moved, &PLAIN, false, true);
    assert_eq!((w, h), (W * 2, H * 2));
}

#[test]
fn odd_sizes_and_single_frames_work() {
    let small = vec![90u8; 37 * 21 * 4];
    assert_eq!(process(37, 21, &[&small], &NIGHT, false, false).2.len(), small.len());
    let tiny = vec![90u8; 5 * 3 * 4];
    assert_eq!(process(5, 3, &[&tiny, &tiny], &NIGHT, false, true).2.len(), tiny.len());
}

/// A phone's JPEG is not plain sRGB: its tone curve has a stronger toe and a soft shoulder.
fn phone_curve(c: f32) -> f32 {
    let c = c.max(0.0);
    let filmic = c * (2.51 * c + 0.03) / (c * (2.43 * c + 0.59) + 0.14); // a common filmic shoulder
    let s = filmic.clamp(0.0, 1.0);
    255.0 * if s <= 0.0031308 { s * 12.92 } else { 1.055 * s.powf(1.0 / 2.4) - 0.055 }
}

/// Light rises smoothly over 12 stops from left to right.
fn ramp(x: f32, _: f32) -> f32 {
    0.004 * 2f32.powf(x / W as f32 * 12.0)
}

fn phone_shot(seed: u64, noise: f32, light: f32) -> Vec<u8> {
    paint(seed, noise, move |x, y| phone_curve(ramp(x, y) * light))
}

fn columns(px: &[u8]) -> Vec<f32> {
    (0..W).map(|x| stats(W, px, (x, 40, x + 1, 170)).0).collect()
}

#[test]
fn hdr_from_a_phone_tone_curve_has_no_bands() {
    let burst = [phone_shot(1, 0.0, 1.0), phone_shot(2, 0.0, 0.25), phone_shot(3, 0.0, 4.0)];
    let out = merge(&burst, &PLAIN, true, false).2;
    let c = columns(&out);
    // Four columns at a time, so the 8-bit steps of the frames themselves don't count.
    let m: Vec<f32> = c.chunks_exact(4).map(|v| v.iter().sum::<f32>() / 4.0).collect();
    let drop = m.windows(2).map(|v| v[0] - v[1]).fold(0f32, f32::max);
    let band = m.windows(3).map(|v| (v[0] - 2.0 * v[1] + v[2]).abs()).fold(0f32, f32::max);
    // Before 1.5 one gain per frame left jumps of up to 48 levels where the frames handed over.
    assert!(drop <= 1.5, "brightness goes backwards by {drop}");
    assert!(band <= 6.0, "a band where the frames hand over: {band}");
}

#[test]
fn finishing_follows_the_light_of_the_photo() {
    use beyond_engine::finish::{Scene, adapt};
    let photo = Params { shadows: 0.22, highlights: 0.3, chroma: 0.45, sharpen: 0.25, saturation: 1.04, gain: 1.0, grain: 0.6, adapt: 1.0 };
    let read = |px: &[u8]| Scene::read(W, H, px, &noise::measure(Rgba { w: W, h: H, px }, None));
    // A person against a bright window: dark on the left, glare on the right.
    let backlit = paint(1, 1.0, |x, _| if x < 200.0 { 14.0 } else { 252.0 });
    let lifted = adapt(&read(&backlit), &photo);
    assert!(lifted.shadows > photo.shadows + 0.15 && lifted.highlights > photo.highlights + 0.15);
    // An evenly lit, clean, contrasty scene is left as it was.
    let even = paint(2, 0.5, |x, y| 30.0 + 190.0 * ((x / 37.0).sin() * (y / 29.0).cos() * 0.5 + 0.5));
    let kept = adapt(&read(&even), &photo);
    assert!((kept.shadows - photo.shadows).abs() < 0.03 && (kept.sharpen - photo.sharpen).abs() < 0.03, "{kept:?}");
    // Strong grain: less sharpening, more cleanup.
    let grainy = paint(3, 9.0, |x, y| 60.0 + 100.0 * ((x / 37.0).sin() * (y / 29.0).cos() * 0.5 + 0.5));
    let calm = adapt(&read(&grainy), &photo);
    assert!(calm.sharpen < photo.sharpen && calm.chroma > photo.chroma);
    // With adapt at 0 nothing moves.
    let off = adapt(&read(&backlit), &Params { adapt: 0.0, ..photo });
    assert_eq!(off.shadows, photo.shadows);
}
