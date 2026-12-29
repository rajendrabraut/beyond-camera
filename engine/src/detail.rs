//! Recovers detail that a low-resolution camera can't show in one frame.
//!
//! A hand is never still, so every frame of a burst samples the scene at slightly different points. Placing all
//! samples on a finer grid shows more than any single frame. Nothing is invented: without movement there is
//! nothing to gain, and `recover` returns false.

use crate::merge::{Burst, Luma};
use crate::{Rgba, par};

/// Pixels per side of the finer grid, relative to the camera's.
pub const LARGE: usize = 2;
/// Width of the sample kernel in camera pixels. Chosen with [AMOUNT] by `examples/measure.rs`.
const KERNEL: f32 = 0.5;

/// Maps reference positions to positions in another frame: a shift plus a slight turn or zoom.
#[derive(Clone, Copy, Debug)]
pub struct Warp([f32; 6]);

impl Warp {
    fn at(&self, x: f32, y: f32) -> (f32, f32) {
        let m = &self.0;
        (m[0] + m[1] * x + m[2] * y + x, m[3] + m[4] * x + m[5] * y + y)
    }
}

/// Fills `out`, which has [LARGE] times the pixels per side.
pub fn recover(burst: &Burst, frames: &[&[u8]], out: &mut [u8]) -> bool {
    let (w, h, r) = (burst.w, burst.h, burst.reference);
    let smooth: Vec<Luma> = par::map(frames.len(), |i| soften(&Luma::of(Rgba { w, h, px: frames[i] })));
    let warps: Vec<Option<Warp>> = par::map(frames.len(), |i| {
        if i == r { Some(Warp([0.0; 6])) } else { follow(&smooth[r], &smooth[i], burst.shift(i)?) }
    });
    // Samples that land on the same spots add nothing: at least one frame must fall well between the pixels.
    let centre = (w as f32 / 2.0, h as f32 / 2.0);
    let between = |v: f32| (v - v.round()).abs() > 0.15;
    let useful = warps.iter().flatten().filter(|m| {
        let (x, y) = m.at(centre.0, centre.1);
        between(x - centre.0) || between(y - centre.1)
    });
    if useful.count() == 0 {
        return false;
    }

    let (bw, bh) = (w * LARGE, h * LARGE);
    let edges = contrast(&smooth[r]);
    let falloff = falloff();
    par::chunks(out, bw * 4 * 16, |strip, rows| {
        for (j, row) in rows.chunks_exact_mut(bw * 4).enumerate() {
            let y = ((strip * 16 + j) as f32 + 0.5) / LARGE as f32 - 0.5;
            for (i, p) in row.chunks_exact_mut(4).enumerate() {
                let x = (i as f32 + 0.5) / LARGE as f32 - 0.5;
                let here = sample(&smooth[r], x, y);
                // Edges may differ a little between frames because each samples them elsewhere.
                let limit = 2.5 * burst.noise[here as usize] + 4.0 + 0.6 * edges[(y.max(0.0) as usize).min(h - 1) * w + (x.max(0.0) as usize).min(w - 1)] as f32;
                let mut sum = [0f32; 4];
                for (f, warp) in warps.iter().enumerate() {
                    let Some(warp) = warp else { continue };
                    let (u, v) = warp.at(x, y);
                    let outside = u < 0.0 || v < 0.0 || u > w as f32 - 1.0 || v > h as f32 - 1.0;
                    if outside && f != r {
                        continue;
                    }
                    let same = if f == r { 1.0 } else { (2.0 - (sample(&smooth[f], u, v) - here).abs() / limit).clamp(0.0, 1.0) };
                    if same > 0.0 {
                        gather(frames[f], w, h, u, v, same, &falloff, &mut sum);
                    }
                }
                (0..3).for_each(|c| p[c] = (sum[c] / sum[3] + 0.5) as u8);
                p[3] = 255;
            }
        }
    });
    drop((smooth, edges)); // large; the next step needs room of its own
    crisp(bw, bh, out);
    true
}

/// Weights of the three nearest samples, for positions from half a pixel before to half a pixel after the middle one.
type Falloff = [[f32; 3]; STEPS + 1];
const STEPS: usize = 64;

fn falloff() -> Falloff {
    std::array::from_fn(|i| {
        let at = i as f32 / STEPS as f32 - 0.5;
        [-1.0, 0.0, 1.0].map(|o: f32| (-(o - at).powi(2) / (2.0 * KERNEL * KERNEL)).exp())
    })
}

/// Adds the frame's samples around (u, v), the nearest ones most.
#[allow(clippy::too_many_arguments)]
fn gather(px: &[u8], w: usize, h: usize, u: f32, v: f32, trust: f32, falloff: &Falloff, sum: &mut [f32; 4]) {
    let (cx, cy) = ((u + 1.5) as i32 - 1, (v + 1.5) as i32 - 1); // rounds; positions are never below -1
    let near = |at: f32, middle: i32| falloff[(((at - middle as f32 + 0.5) * STEPS as f32 + 0.5) as usize).min(STEPS)];
    let (across, down) = (near(u, cx), near(v, cy));
    for (o, down) in (-1..=1).zip(down) {
        let down = down * trust;
        let row = (cy + o).clamp(0, h as i32 - 1) as usize * w;
        for (i, a) in across.iter().enumerate() {
            let k = (row + (cx - 1 + i as i32).clamp(0, w as i32 - 1) as usize) * 4;
            let n = a * down;
            (0..3).for_each(|c| sum[c] += px[k + c] as f32 * n);
            sum[3] += n;
        }
    }
}

fn soften(l: &Luma) -> Luma {
    let (w, h) = (l.w, l.h);
    let mut d = vec![0u8; w * h];
    par::chunks(&mut d, w, |y, out| {
        let row = |y: usize| &l.d[y * w..(y + 1) * w];
        let (a, b, c) = (row(y.saturating_sub(1)), row(y), row((y + 1).min(h - 1)));
        let sum = |x: usize| a[x] as u32 + 2 * b[x] as u32 + c[x] as u32;
        for x in 0..w {
            out[x] = ((sum(x.saturating_sub(1)) + 2 * sum(x) + sum((x + 1).min(w - 1)) + 8) >> 4) as u8;
        }
    });
    Luma { w, h, d }
}

fn sample(l: &Luma, x: f32, y: f32) -> f32 {
    let (x, y) = (x.clamp(0.0, l.w as f32 - 1.0), y.clamp(0.0, l.h as f32 - 1.0));
    let (i, j) = ((x as usize).min(l.w - 2), (y as usize).min(l.h - 2));
    let (fx, fy) = (x - i as f32, y - j as f32);
    let k = j * l.w + i;
    let [a, b, c, d] = [l.d[k], l.d[k + 1], l.d[k + l.w], l.d[k + l.w + 1]].map(f32::from);
    (a + (b - a) * fx) * (1.0 - fy) + (c + (d - c) * fx) * fy
}

/// Difference between the brightest and darkest pixel around each pixel.
fn contrast(l: &Luma) -> Vec<u8> {
    let mut out = vec![0u8; l.w * l.h];
    par::chunks(&mut out, l.w, |y, row| {
        let j = y.clamp(1, l.h - 3);
        for (x, out) in row.iter_mut().enumerate() {
            let i = x.clamp(1, l.w - 3);
            let (mut lo, mut hi) = (255, 0);
            for y in j - 1..=j + 2 {
                for &v in &l.d[y * l.w + i - 1..y * l.w + i + 3] {
                    (lo, hi) = (lo.min(v), hi.max(v));
                }
            }
            *out = hi - lo;
        }
    });
    out
}

/// Follows the whole picture to a small fraction of a pixel (Lucas-Kanade with six unknowns). Things that moved
/// on their own are ignored. None when the frame can't be followed reliably.
fn follow(a: &Luma, b: &Luma, start: (i32, i32)) -> Option<Warp> {
    let mut warp = Warp([start.0 as f32, 0.0, 0.0, start.1 as f32, 0.0, 0.0]);
    let size = a.w.max(a.h) as f32;
    let mut inliers = 0.0;
    // About as many points for a large picture as for a small one: more take time without following it better.
    let sparse = ((a.w * a.h) as f32 / 60_000.0).sqrt() as usize;
    for round in 0..12 {
        let step = sparse.max(if round < 6 { 5 } else { 3 });
        let tolerance = if round < 4 { 40.0 } else { 14.0 };
        let mut ata = [[0f64; 7]; 6];
        let (mut n, mut used) = (0u32, 0u32);
        for y in (8..a.h - 8).step_by(step) {
            for x in (8..a.w - 8).step_by(step) {
                let at = |i: usize, j: usize| a.d[j * a.w + i] as f32;
                let (gx, gy) = ((at(x + 1, y) - at(x - 1, y)) / 2.0, (at(x, y + 1) - at(x, y - 1)) / 2.0);
                if gx.abs() + gy.abs() < 3.0 {
                    continue;
                }
                let (u, v) = warp.at(x as f32, y as f32);
                if u < 1.0 || v < 1.0 || u > b.w as f32 - 2.0 || v > b.h as f32 - 2.0 {
                    continue;
                }
                n += 1;
                let e = at(x, y) - sample(b, u, v);
                if e.abs() > tolerance {
                    continue;
                }
                used += 1;
                let trust = (1.0 - (e / tolerance).powi(2)).powi(2);
                let (sx, sy) = (x as f32 / size, y as f32 / size);
                let row = [gx, gx * sx, gx * sy, gy, gy * sx, gy * sy, e];
                for i in 0..6 {
                    for j in 0..7 {
                        ata[i][j] += (row[i] * row[j] * trust) as f64;
                    }
                }
            }
        }
        if n < 200 {
            return None;
        }
        inliers = used as f32 / n as f32;
        let d = solve(ata)?;
        for i in 0..6 {
            warp.0[i] += d[i] as f32 / if i % 3 == 0 { 1.0 } else { size };
        }
    }
    let (x, y) = warp.at(0.0, 0.0);
    let near = (x - start.0 as f32).abs() < 24.0 && (y - start.1 as f32).abs() < 24.0;
    (inliers > 0.6 && near).then_some(warp)
}

fn solve(mut m: [[f64; 7]; 6]) -> Option<[f64; 6]> {
    for i in 0..6 {
        let p = (i..6).max_by(|&a, &b| m[a][i].abs().total_cmp(&m[b][i].abs()))?;
        m.swap(i, p);
        if m[i][i].abs() < 1e-6 {
            return None;
        }
        for r in 0..6 {
            if r != i {
                let f = m[r][i] / m[i][i];
                (i..7).for_each(|c| m[r][c] -= f * m[i][c]);
            }
        }
    }
    Some(std::array::from_fn(|i| m[i][6] / m[i][i]))
}

/// Undoes the softness of the camera's pixels and of the sample kernel, both about one camera pixel wide.
fn crisp(w: usize, h: usize, px: &mut [u8]) {
    const AMOUNT: f32 = 2.8;
    let y = Luma::of(Rgba { w, h, px });
    let soft = soften(&soften(&y));
    par::chunks(px, w * 4, |j, row| {
        for (x, p) in row.chunks_exact_mut(4).enumerate() {
            let k = j * w + x;
            let d = ((y.d[k] as f32 - soft.d[k] as f32) * AMOUNT).round() as i32;
            (0..3).for_each(|c| p[c] = (p[c] as i32 + d).clamp(0, 255) as u8);
        }
    });
}
