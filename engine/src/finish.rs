//! Finishing: grain removal, brightening, local tone, colour noise and sharpening. Works in place.

use crate::noise::{self, Noise};
use crate::{Params, Rgba, from_lin, luma, par, to_lin};

/// Grain below this is already clean and left alone. A merged burst often has less than a level of grain left, and it
/// still gets the light cleanup that its noise calls for; the knee below keeps texture out of it.
const CLEAN: f32 = 0.8;
const ROWS: usize = 64;

pub fn finish(w: usize, h: usize, px: &mut [u8], p: &Params, limit: Option<&Noise>) {
    if w < 16 || h < 16 {
        return;
    }
    let before = noise::measure(Rgba { w, h, px }, None);
    let adapted = adapt(&Scene::read(w, h, px, &before), p);
    let p = &adapted;
    let mut grain = before;
    if let Some(limit) = limit {
        grain.iter_mut().zip(limit).for_each(|(g, l)| *g = g.min(*l));
    }
    // Grain goes first: the steps below lift dark areas and would lift their noise with them.
    remove_grain(w, h, px, p.grain, &grain);
    if p.gain != 1.0 {
        brighten(w, px, p.gain);
    }
    tone(w, h, px, p, 8.0 + 2.5 * noise::typical(&before));
    sharpen(w, h, px, p.sharpen);
}

/// What a photo shows about its light, read from a sample of its pixels.
#[derive(Clone, Copy, Debug)]
pub struct Scene {
    /// Typical brightness in linear light (the log average, as a light meter reads it).
    pub key: f32,
    /// Share of pixels that are nearly white, and nearly black.
    pub bright: f32,
    pub dark: f32,
    /// Distance between the 5th and the 95th percentile of brightness, in 8-bit levels.
    pub spread: f32,
    /// Typical grain in 8-bit levels.
    pub grain: f32,
}

impl Scene {
    pub fn read(w: usize, h: usize, px: &[u8], noise: &Noise) -> Scene {
        let step = ((w * h) / 40_000).max(1);
        let mut hist = [0u32; 256];
        let mut log = 0f64;
        let mut n = 0u32;
        for p in px.chunks_exact(4).step_by(step) {
            let v = luma(p);
            hist[v as usize] += 1;
            log += (to_lin(v as u8) as f64 + 1e-3).ln();
            n += 1;
        }
        let n = n.max(1);
        let share = |r: std::ops::RangeInclusive<usize>| r.map(|v| hist[v]).sum::<u32>() as f32 / n as f32;
        let at = |q: f32| {
            let mut seen = 0;
            (0..256).find(|&v| {
                seen += hist[v];
                seen as f32 >= q * n as f32
            }).unwrap_or(255) as f32
        };
        Scene {
            key: ((log / n as f64).exp() - 1e-3).max(0.0) as f32,
            bright: share(245..=255),
            dark: share(0..=24),
            spread: at(0.95) - at(0.05),
            grain: noise::typical(noise),
        }
    }
}

/// Moves the settings toward what this photo's light needs, scaled by `p.adapt`. Bounded, so no photo is pushed far.
/// After the camera makers' scene-aware tuning (backlight, dim light, haze); every rule follows a measurement.
pub fn adapt(s: &Scene, p: &Params) -> Params {
    let k = p.adapt.clamp(0.0, 1.0);
    if k == 0.0 {
        return *p;
    }
    let mut q = *p;
    // Backlight: a lot of near-black and some glare together. Lift the dark parts, hold the bright ones.
    let backlit = (s.dark / 0.25).min(1.0) * (s.bright / 0.03).min(1.0);
    // Dim: the typical brightness is well below mid-grey.
    let dim = ((0.09 - s.key) / 0.07).clamp(0.0, 1.0);
    // Flat: haze, fog or overcast leave the photo's brightness bunched together.
    let flat = ((150.0 - s.spread) / 90.0).clamp(0.0, 1.0) * (1.0 - dim);
    // Grainy: sharpening would sharpen the grain too.
    let grainy = ((s.grain - 2.0) / 4.0).clamp(0.0, 1.0);
    q.shadows += k * (0.25 * backlit + 0.15 * dim);
    q.highlights += k * (0.25 * backlit + 0.1 * (s.bright / 0.05).min(1.0));
    q.saturation += k * 0.05 * flat;
    // At most a quarter less: the sharpening ignores changes no larger than the grain anyway, and a bigger cut left
    // grainy small-sensor photos visibly softer than the phone's own.
    q.sharpen = q.sharpen * (1.0 - 0.25 * k * grainy) + k * 0.08 * flat * (1.0 - grainy);
    q.chroma += k * 0.2 * grainy;
    q.grain += k * 0.15 * grainy;
    q.shadows = q.shadows.clamp(0.0, 0.85);
    q.highlights = q.highlights.clamp(0.0, 0.9);
    q.chroma = q.chroma.clamp(0.0, 1.0);
    q.grain = q.grain.clamp(0.0, 1.0);
    q.sharpen = q.sharpen.clamp(0.0, 0.8);
    q.adapt = 0.0;
    q
}

fn luma_plane(w: usize, px: &[u8]) -> Vec<u8> {
    let mut y = vec![0u8; px.len() / 4];
    par::chunks(&mut y, w * ROWS, |i, out| {
        for (o, p) in out.iter_mut().zip(px[i * w * ROWS * 4..].chunks_exact(4)) {
            *o = luma(p) as u8;
        }
    });
    y
}

/// Self-guided filter (He, Sun and Tang) that smooths where contrast is no larger than the noise, and keeps more and
/// more of it above that (see `knee`).
pub fn remove_grain(w: usize, h: usize, px: &mut [u8], strength: f32, noise: &Noise) {
    const R: usize = 3;
    if strength <= 0.0 || noise.iter().all(|&s| s < CLEAN) {
        return;
    }
    let y = luma_plane(w, px);
    par::chunks(px, w * ROWS * 4, |i, out| {
        let y0 = i * ROWS;
        let n = out.len() / (w * 4);
        let total = n + 4 * R;
        // The rows this strip needs around it; edges repeat.
        let row = |j: usize| (y0 + j).saturating_sub(2 * R).min(h - 1) * w;
        let mut y1 = vec![0f32; w * total];
        let mut y2 = vec![0f32; w * total];
        for j in 0..total {
            for x in 0..w {
                let v = y[row(j) + x] as f32;
                y1[j * w + x] = v;
                y2[j * w + x] = v * v;
            }
        }
        let mean = blur(&y1, w, total, R);
        let mut a = blur(&y2, w, total, R);
        for k in 0..w * total {
            let m = mean[k];
            let v = (a[k] - m * m).max(0.0);
            let s = noise[(m as usize).min(255)];
            let nv = if s < CLEAN { 0.0 } else { s * s };
            a[k] = if nv == 0.0 { 1.0 } else { knee(v / nv) };
            y2[k] = m * (1.0 - a[k]);
        }
        let ma = blur(&a, w, total, R);
        let mb = blur(&y2, w, total, R);
        for (k, p) in out.chunks_exact_mut(4).enumerate() {
            let s = k + 2 * R * w;
            add(p, ((ma[s] * y1[s] + mb[s] - y1[s]) * strength).round() as i32);
        }
    });
}

/// How much of a window's own contrast the grain filter keeps, from its variance `x` in units of the grain's variance.
///
/// Nothing up to 1.2 (grain alone rarely shows more in a 7x7 window), then rising quickly: half at 1.8, three
/// quarters at 3. Up to 1.5.0 a window was flattened up to 1.6 and kept only (x - 1.6) / x above it, so texture a
/// little stronger than the grain (leaves, fabric, skin, print) was mostly smoothed away with it.
fn knee(x: f32) -> f32 {
    const START: f32 = 1.2;
    const HALF: f32 = 0.6;
    let d = x - START;
    if d <= 0.0 { 0.0 } else { d / (d + HALF) }
}

fn add(p: &mut [u8], delta: i32) {
    for c in &mut p[..3] {
        *c = (*c as i32 + delta).clamp(0, 255) as u8;
    }
}

/// Mean over a (2r+1) square, edges repeated.
pub(crate) fn blur(src: &[f32], w: usize, h: usize, r: usize) -> Vec<f32> {
    let inv = 1.0 / (2 * r + 1) as f32;
    let mut tmp = vec![0f32; w * h];
    for (row, out) in src.chunks_exact(w).zip(tmp.chunks_exact_mut(w)) {
        let mut sum = row[0] * r as f32 + (0..=r).map(|k| row[k.min(w - 1)]).sum::<f32>();
        for x in 0..w {
            out[x] = sum * inv;
            sum += row[(x + r + 1).min(w - 1)] - row[x.saturating_sub(r)];
        }
    }
    let mut dst = vec![0f32; w * h];
    let mut sum = vec![0f64; w];
    let row = |y: usize| &tmp[y * w..(y + 1) * w];
    for k in 0..=2 * r {
        let from = row(k.saturating_sub(r).min(h - 1));
        sum.iter_mut().zip(from).for_each(|(s, v)| *s += *v as f64);
    }
    for (y, out) in dst.chunks_exact_mut(w).enumerate() {
        let (enter, leave) = (row((y + r + 1).min(h - 1)), row(y.saturating_sub(r)));
        for x in 0..w {
            out[x] = sum[x] as f32 * inv;
            sum[x] += enter[x] as f64 - leave[x] as f64;
        }
    }
    dst
}

/// Brightens in linear light. Highlights are compressed, not clipped, and mid-grey keeps its place.
fn brighten(w: usize, px: &mut [u8], gain: f32) {
    let white = gain * gain;
    let norm = 1.18 / (1.0 + 0.18 / white);
    par::chunks(px, w * ROWS * 4, |_, rows| {
        for p in rows.chunks_exact_mut(4) {
            let c = [to_lin(p[0]) * gain, to_lin(p[1]) * gain, to_lin(p[2]) * gain];
            let l = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
            let s = norm * (1.0 + l / white) / (1.0 + l);
            for i in 0..3 {
                p[i] = from_lin(c[i] * s);
            }
        }
    });
}

/// Smooth 1/8-size brightness and colour: the base layer for tone and colour noise.
fn low_maps(w: usize, h: usize, px: &[u8]) -> (usize, usize, [Vec<f32>; 3]) {
    let (lw, lh) = ((w / 8).max(1), (h / 8).max(1));
    let mut cells = vec![[0f32; 3]; lw * lh];
    par::chunks(&mut cells, lw, |j, row| {
        for (i, cell) in row.iter_mut().enumerate() {
            let mut sum = [0u32; 3];
            for y in j * 8..j * 8 + 8 {
                let k = (y * w + i * 8) * 4;
                for p in px[k..k + 32].chunks_exact(4) {
                    (0..3).for_each(|c| sum[c] += p[c] as u32);
                }
            }
            let [r, g, b] = sum.map(|v| v as f32 / 64.0);
            let l = 0.299 * r + 0.587 * g + 0.114 * b;
            *cell = [l, (b - l) * 0.564, (r - l) * 0.713];
        }
    });
    let wide = (lw.min(lh) / 40).max(2);
    let maps = par::map(3, |c| {
        let plane: Vec<f32> = cells.iter().map(|v| v[c]).collect();
        let r = if c == 0 { wide } else { 2 };
        blur(&blur(&plane, lw, lh, r), lw, lh, r)
    });
    (lw, lh, maps.try_into().unwrap())
}

/// Lifts shadows and holds highlights by area, so fine detail keeps its contrast, and calms colour noise.
fn tone(w: usize, h: usize, px: &mut [u8], p: &Params, chroma_limit: f32) {
    let (lw, lh, [ly, lcb, lcr]) = low_maps(w, h, px);
    let gains: Vec<f32> = (0..=256)
        .map(|v| {
            let u = (v as f32 / 256.0).clamp(0.02, 1.0);
            let k = ((u - 0.6) / 0.4).max(0.0);
            ((1.0 + p.shadows * 1.6 * (1.0 - u).powi(3)) * (1.0 - p.highlights * 0.22 * k * k)).clamp(0.6, 2.4)
        })
        .collect();
    par::chunks(px, w * 4, |y, row| {
        let place = |v: usize, low: usize, full: usize| {
            let f = ((v as f32 + 0.5) * low as f32 / full as f32 - 0.5).clamp(0.0, low as f32 - 1.0);
            (f as usize, (f as usize + 1).min(low - 1), f.fract())
        };
        let (ya, yb, wy) = place(y, lh, h);
        for (x, q) in row.chunks_exact_mut(4).enumerate() {
            let (xa, xb, wx) = place(x, lw, w);
            let at = |m: &[f32]| {
                let top = m[ya * lw + xa] + (m[ya * lw + xb] - m[ya * lw + xa]) * wx;
                let low = m[yb * lw + xa] + (m[yb * lw + xb] - m[yb * lw + xa]) * wx;
                top + (low - top) * wy
            };
            let (base, low_cb, low_cr) = (at(&ly).clamp(0.0, 255.99), at(&lcb), at(&lcr));
            let (r, g, b) = (q[0] as f32, q[1] as f32, q[2] as f32);
            let l = 0.299 * r + 0.587 * g + 0.114 * b;
            let (mut cb, mut cr) = ((b - l) * 0.564, (r - l) * 0.713);
            // Small differences from the smooth colour are noise; big ones are edges.
            let mag = (cb - low_cb).abs() + (cr - low_cr).abs();
            if mag < chroma_limit {
                let k = p.chroma * (1.0 - mag / chroma_limit);
                cb += (low_cb - cb) * k;
                cr += (low_cr - cr) * k;
            }
            let i = base as usize;
            let gain = gains[i] + (gains[i + 1] - gains[i]) * base.fract();
            let colour = p.saturation * gain.sqrt();
            (cb, cr) = (cb * colour, cr * colour);
            q[0] = (l * gain + 1.403 * cr) as u8;
            q[1] = (l * gain - 0.344 * cb - 0.714 * cr) as u8;
            q[2] = (l * gain + 1.773 * cb) as u8;
        }
    });
}

/// Unsharp mask that ignores changes no larger than the remaining noise.
fn sharpen(w: usize, h: usize, px: &mut [u8], amount: f32) {
    if amount <= 0.0 {
        return;
    }
    // Measured again: the tone curve changed how strong the remaining noise is.
    let limit = noise::measure(Rgba { w, h, px }, None).map(|s| (4.5 * s + 4.0).clamp(4.0, 80.0) as i32);
    let k = (amount * 256.0) as i32;
    let y = luma_plane(w, px);
    par::chunks(px, w * 4, |j, row| {
        let at = |j: usize, x: usize| y[j * w + x] as i32;
        for (x, p) in row.chunks_exact_mut(4).enumerate() {
            let c = at(j, x);
            let lap = 4 * c - at(j.saturating_sub(1), x) - at((j + 1).min(h - 1), x) - at(j, x.saturating_sub(1)) - at(j, (x + 1).min(w - 1));
            if lap.abs() >= limit[c as usize] {
                add(p, (lap * k) >> 10);
            }
        }
    });
}
