//! What the camera apps rely on. Sizes are small so the whole file runs in seconds.

use beyond_engine::{Params, Rgba, finish, noise, process};

const W: usize = 320;
const H: usize = 210; // not a multiple of the strips and tiles
const PLAIN: Params = Params { shadows: 0.0, highlights: 0.0, chroma: 0.45, sharpen: 0.0, saturation: 1.0, gain: 1.0, grain: 0.6 };
const NIGHT: Params = Params { shadows: 0.4, highlights: 0.45, chroma: 0.85, sharpen: 0.3, saturation: 1.08, gain: 1.3, grain: 0.85 };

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

#[test]
fn hdr_brings_back_highlights_and_keeps_shadows() {
    let burst = [exposed(1, 1.0), exposed(2, 0.25), exposed(3, 4.0)];
    let (bright, dark) = ((170, 20, 310, 190), (10, 20, 150, 190));
    assert!(stats(W, &burst[0], bright).1 < 3.0, "the normal exposure is blown out");
    let out = merge(&burst, &PLAIN, true, false).2;
    assert!(stats(W, &out, bright).1 > 12.0, "highlights {:?}", stats(W, &out, bright));
    assert!(stats(W, &out, dark).1 > 2.0, "shadows {:?}", stats(W, &out, dark));
    assert!(stats(W, &out, bright).0 > stats(W, &out, dark).0 + 60.0, "the window stays the brightest part");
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
