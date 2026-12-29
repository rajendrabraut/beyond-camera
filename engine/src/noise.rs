//! How strong the grain is at each brightness, in 8-bit units.

use crate::{Rgba, luma};

pub type Noise = [f32; 256];

const TILE: usize = 16;
const BINS: usize = 16;
/// Neighbouring pixels share noise after the camera's own processing, so look further.
const LAG: usize = 3;

/// Measures the calmest quarter of tiles at each brightness, so texture isn't mistaken for noise.
///
/// With `other` (a second frame and its shift) only what changed between the two frames counts. Texture that
/// fills the whole picture looks like noise in one frame, but it doesn't change.
pub fn measure(image: Rgba, other: Option<(Rgba, i32, i32)>) -> Noise {
    let (w, h) = (image.w, image.h);
    let mut found: [Vec<f32>; BINS] = Default::default();
    let mut noise = [0f32; 256];
    if w < TILE + 2 * LAG || h < TILE {
        return noise;
    }
    // Mean absolute difference of pure noise, in sigmas.
    let scale = (TILE * TILE) as f32 * if other.is_some() { 1.128 } else { 1.954 };
    for y in (0..=h - TILE).step_by(TILE.max(h / 72)) {
        for x in (0..=w - TILE - 2 * LAG).step_by(TILE.max(w / 96)) {
            let (ox, oy) = other.map_or((0, 0), |(_, dx, dy)| (x as i32 + dx, y as i32 + dy));
            if ox < 0 || oy < 0 || ox as usize + TILE > other.map_or(w, |o| o.0.w) || oy as usize + TILE > other.map_or(h, |o| o.0.h) {
                continue;
            }
            let (mut diff, mut mean) = (0, 0);
            for j in 0..TILE {
                for i in 0..TILE {
                    let a = image.luma(x + i, y + j);
                    mean += a;
                    diff += match other {
                        Some((o, ..)) => (a - o.luma(ox as usize + i, oy as usize + j)).abs(),
                        // Three points, so an even slope (sky, a lit wall) cancels out.
                        None => (a - 2 * image.luma(x + i + LAG, y + j) + image.luma(x + i + 2 * LAG, y + j)).abs(),
                    };
                }
            }
            let mean = mean as usize / (TILE * TILE);
            if (3..=250).contains(&mean) {
                found[mean * BINS / 256].push(diff as f32 / scale);
            }
        }
    }
    let bins: Vec<Option<f32>> = found
        .iter_mut()
        .map(|tiles| {
            tiles.sort_by(f32::total_cmp);
            (tiles.len() >= 6).then(|| tiles[tiles.len() / 4])
        })
        .collect();
    // Levels without enough flat tiles borrow the nearest measured one.
    let near = |b: usize| (0..BINS).filter(|&i| bins[i].is_some()).min_by_key(|&i| i.abs_diff(b)).and_then(|i| bins[i]);
    let filled: Vec<f32> = (0..BINS).map(|b| near(b).unwrap_or(0.0)).collect();
    for (v, n) in noise.iter_mut().enumerate() {
        let p = ((v as f32 + 0.5) * BINS as f32 / 256.0 - 0.5).clamp(0.0, BINS as f32 - 1.0);
        let i = p as usize;
        *n = filled[i] + (filled[(i + 1).min(BINS - 1)] - filled[i]) * (p - i as f32);
    }
    noise
}

/// Average over dark and middle tones, where noise shows.
pub fn typical(noise: &Noise) -> f32 {
    noise[24..=160].iter().sum::<f32>() / 137.0
}

impl Rgba<'_> {
    fn luma(&self, x: usize, y: usize) -> i32 {
        let k = (y * self.w + x) * 4;
        luma(&self.px[k..k + 4]) as i32
    }
}
