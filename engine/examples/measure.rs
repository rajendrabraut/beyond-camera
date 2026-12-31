//! Measures the engine on simulated shots with a known answer: `cargo run --release --example measure`.
//!
//! Each shot is the scene seen through a small random hand movement, the lens, a colour-filter sensor with photon
//! and read noise, and JPEG-like compression. A simulation is not a phone; use it to compare versions.

use beyond_engine::{Params, process};
use std::time::Instant;

struct Rng(u64);
impl Rng {
    fn next(&mut self) -> f32 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 >> 40) as f32 / (1u64 << 24) as f32
    }
    fn gauss(&mut self) -> f32 {
        (-2.0 * (self.next() + 1e-9).ln()).sqrt() * (6.2831853 * self.next()).cos()
    }
}

/// Scene brightness in linear light; x and y run over 0..1280 and 0..960 for every camera size.
fn scene(x: f32, y: f32) -> [f32; 3] {
    let (cx, cy) = ((x / 320.0).floor(), (y / 320.0).floor());
    let (u, v) = (x - cx * 320.0 - 160.0, y - cy * 320.0 - 160.0);
    let grey = |g: f32| [g, g, g];
    match (cx as i32 + cy as i32 * 4) % 12 {
        // Star: finer and finer towards the middle.
        0 | 5 | 10 => grey(if (v.atan2(u) * 36.0).sin() > 0.0 { 0.55 } else { 0.08 }),
        // Lettering-like strokes of different widths.
        1 | 6 | 8 => {
            let line = (v / 24.0).floor();
            let stroke = 1.6 + (line + 7.0).abs() * 0.25;
            let on = (u / stroke).rem_euclid(4.0) < 1.5 && v.rem_euclid(24.0) < 15.0;
            grey(if on { 0.04 } else { 0.6 })
        }
        // Leaves and fabric: detail at many sizes.
        2 | 7 | 9 => {
            let t: f32 = (1..7).map(|k| { let f = 1.7f32.powi(k) * 0.05; ((u * f + k as f32).sin() * (v * f * 1.1 - k as f32).cos()) / (k as f32).sqrt() }).sum();
            let g = 0.2 + 0.07 * t;
            [g * 0.8, g, g * 0.5]
        }
        3 => grey(0.02 + 0.5 * (u + 160.0) / 320.0),
        4 => grey(0.03),
        _ => [0.35, 0.18, 0.12],
    }
}

fn encode(v: f32) -> f32 {
    let c = v.clamp(0.0, 1.0);
    255.0 * if c <= 0.0031308 { c * 12.92 } else { 1.055 * c.powf(1.0 / 2.4) - 0.055 }
}

/// Where a camera pixel looks: size of one pixel in scene units, hand shift and turn.
#[derive(Clone, Copy)]
struct View { pitch: f32, dx: f32, dy: f32, turn: f32 }
impl View {
    fn at(&self, x: f32, y: f32) -> (f32, f32) {
        let (x, y) = (x * self.pitch, y * self.pitch);
        (x + self.dx - self.turn * (y - 480.0), y + self.dy + self.turn * (x - 640.0))
    }
}

fn shoot(w: usize, h: usize, view: View, light: f32, noise: f32, rng: &mut Rng) -> Vec<u8> {
    let mut raw = vec![0f32; w * h];
    for y in 0..h {
        for x in 0..w {
            let c = [[0, 1], [1, 2]][y % 2][x % 2];
            let mut sum = 0.0;
            for j in 0..4 {
                for i in 0..4 {
                    let (u, v) = view.at(x as f32 + 0.5 + (i as f32 - 1.5) * 0.3, y as f32 + 0.5 + (j as f32 - 1.5) * 0.3);
                    sum += scene(u, v)[c];
                }
            }
            let s = sum / 16.0 * light;
            raw[y * w + x] = (s + rng.gauss() * noise * (s + 0.01).sqrt()).max(0.0);
        }
    }
    let mut rgb = vec![[0f32; 3]; w * h];
    for y in 0..h {
        for x in 0..w {
            let (mut sum, mut n) = ([0f32; 3], [0f32; 3]);
            for j in -1i32..=1 {
                for i in -1i32..=1 {
                    let (a, b) = ((x as i32 + i).clamp(0, w as i32 - 1) as usize, (y as i32 + j).clamp(0, h as i32 - 1) as usize);
                    let c = [[0, 1], [1, 2]][b % 2][a % 2];
                    let k = if i == 0 && j == 0 { 1000.0 } else if c == 1 && i != 0 && j != 0 { 0.0 } else { 1.0 };
                    sum[c] += raw[b * w + a] * k;
                    n[c] += k;
                }
            }
            (0..3).for_each(|c| rgb[y * w + x][c] = encode(sum[c] / n[c]));
        }
    }
    compress(w, h, &mut rgb);
    rgb.iter().flat_map(|p| [p[0], p[1], p[2], 255.0].map(|v| v.round().clamp(0.0, 255.0) as u8)).collect()
}

/// JPEG quality 95 rounding of brightness and (half-size) colour in 8x8 blocks.
fn compress(w: usize, h: usize, rgb: &mut [[f32; 3]]) {
    const Q: [f32; 64] = [16., 11., 10., 16., 24., 40., 51., 61., 12., 12., 14., 19., 26., 58., 60., 55., 14., 13., 16., 24., 40., 57., 69., 56., 14., 17., 22., 29., 51., 87., 80., 62., 18., 22., 37., 56., 68., 109., 103., 77., 24., 35., 55., 64., 81., 104., 113., 92., 49., 64., 78., 87., 103., 121., 120., 101., 72., 92., 95., 98., 112., 100., 103., 99.];
    let cos: Vec<f32> = (0..64).map(|k| ((k % 8) as f32 * 2.0 + 1.0).mul_add((k / 8) as f32 * 0.19634954, 0.0).cos() * if k < 8 { 0.35355339 } else { 0.5 }).collect();
    let plane = |w: usize, h: usize, d: &mut [f32]| {
        for by in (0..h - 7).step_by(8) {
            for bx in (0..w - 7).step_by(8) {
                let mut f = [0f32; 64];
                for u in 0..64 {
                    let mut s = 0.0;
                    for k in 0..64 { s += d[(by + k / 8) * w + bx + k % 8] * cos[u / 8 * 8 + k / 8] * cos[u % 8 * 8 + k % 8]; }
                    let q = (Q[u] * 0.1).max(1.0);
                    f[u] = (s / q).round() * q;
                }
                for k in 0..64 {
                    d[(by + k / 8) * w + bx + k % 8] = (0..64).map(|u| f[u] * cos[u / 8 * 8 + k / 8] * cos[u % 8 * 8 + k % 8]).sum();
                }
            }
        }
    };
    let mut y: Vec<f32> = rgb.iter().map(|p| 0.299 * p[0] + 0.587 * p[1] + 0.114 * p[2]).collect();
    let (cw, ch) = (w / 2, h / 2);
    let mut colour = [2, 0].map(|c| {
        let mut d: Vec<f32> = (0..cw * ch).map(|k| { let a = k / cw * 2 * w + k % cw * 2; [a, a + 1, a + w, a + w + 1].iter().map(|&i| rgb[i][c] - y[i]).sum::<f32>() / 4.0 }).collect();
        plane(cw, ch, &mut d);
        d
    });
    plane(w, h, &mut y);
    let [b, r] = &mut colour;
    for k in 0..w * h {
        let c = (k / w / 2).min(ch - 1) * cw + (k % w / 2).min(cw - 1);
        rgb[k] = [y[k] + r[c], y[k] - 0.509 * r[c] - 0.194 * b[c], y[k] + b[c]];
    }
}

fn luma(px: &[u8]) -> Vec<f32> {
    px.chunks_exact(4).map(|p| 0.299 * p[0] as f32 + 0.587 * p[1] as f32 + 0.114 * p[2] as f32).collect()
}

/// Enlarges with a cubic filter, as a gallery app would when zooming in.
fn enlarge(w: usize, h: usize, d: &[f32], bw: usize, bh: usize) -> Vec<f32> {
    let cubic = |t: f32| { let t = t.abs(); if t < 1.0 { 1.5 * t * t * t - 2.5 * t * t + 1.0 } else if t < 2.0 { -0.5 * t * t * t + 2.5 * t * t - 4.0 * t + 2.0 } else { 0.0 } };
    (0..bw * bh).map(|k| {
        let (x, y) = (((k % bw) as f32 + 0.5) * w as f32 / bw as f32 - 0.5, ((k / bw) as f32 + 0.5) * h as f32 / bh as f32 - 0.5);
        let mut s = 0.0;
        for j in -1..3 { for i in -1..3 {
            let (a, b) = (x.floor() as i32 + i, y.floor() as i32 + j);
            s += d[b.clamp(0, h as i32 - 1) as usize * w + a.clamp(0, w as i32 - 1) as usize] * cubic(x - a as f32) * cubic(y - b as f32);
        } }
        s
    }).collect()
}

/// The scene as a perfect camera with twice the resolution would see it.
fn truth(bw: usize, bh: usize, view: View, light: f32) -> Vec<f32> {
    let fine = View { pitch: view.pitch / 2.0, ..view };
    (0..bw * bh).map(|k| {
        let mut s = 0.0;
        for o in [(0.25, 0.25), (0.75, 0.25), (0.25, 0.75), (0.75, 0.75)] {
            let (u, v) = fine.at((k % bw) as f32 + o.0, (k / bw) as f32 + o.1);
            let c = scene(u, v);
            s += (0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]) / 4.0;
        }
        encode(s * light)
    }).collect()
}

/// Error in dB (higher is better) and share of the scene's fine detail that is present (1 = all).
fn score(bw: usize, bh: usize, got: &[f32], truths: &[Vec<f32>]) -> (f32, f32) {
    truths.iter().map(|truth| {
        let high = |d: &[f32], k: usize| { let mut s = 0.0; for j in 0..5 { for i in 0..5 { s += d[k + j * bw + i - 2 * bw - 2]; } } d[k] - s / 25.0 };
        let (mut e, mut n, mut ab, mut aa, mut bb) = (0.0f64, 0.0f64, 0.0f64, 0.0f64, 0.0f64);
        for y in 40..bh - 40 { for x in 40..bw - 40 {
            let k = y * bw + x;
            e += (got[k] - truth[k]).powi(2) as f64;
            n += 1.0;
            let (a, b) = (high(got, k) as f64, high(truth, k) as f64);
            ab += a * b; aa += a * a; bb += b * b;
        } }
        ((10.0 * (65025.0 * n / e).log10()) as f32, (ab / (aa * bb).sqrt()) as f32)
    }).max_by(|a, b| a.0.total_cmp(&b.0)).unwrap()
}

const PLAIN: Params = Params { shadows: 0.0, highlights: 0.0, chroma: 0.45, sharpen: 0.25, saturation: 1.0, gain: 1.0, grain: 0.6, adapt: 0.0 };

fn low_resolution(name: &str, light: f32, noise: f32) -> String {
    let (w, h) = (512, 384);
    let mut rng = Rng(42);
    let views: Vec<View> = (0..5).map(|_| View { pitch: 2.5, dx: rng.gauss() * 6.0, dy: rng.gauss() * 6.0, turn: rng.gauss() * 0.002 }).collect();
    let shots: Vec<Vec<u8>> = views.iter().map(|v| shoot(w, h, *v, light, noise, &mut rng)).collect();
    let truths: Vec<Vec<f32>> = views.iter().map(|v| truth(w * 2, h * 2, *v, light)).collect();
    let frames: Vec<&[u8]> = shots.iter().map(|s| &s[..]).collect();
    let out = [("low resolution, one frame", 1, false), ("low resolution, 5 merged", 5, false), ("low resolution, 5 recovered", 5, true)].map(|(label, count, recover)| {
        let (ow, _, px) = process(w, h, &frames[..count], &PLAIN, false, recover);
        let big = if ow == w { enlarge(w, h, &luma(&px), w * 2, h * 2) } else { luma(&px) };
        let (e, d) = score(w * 2, h * 2, &big, &truths);
        format!("{:44} {e:8.2} {d:8.3}\n", format!("{name}: {label}"))
    }).concat();
    // A camera with four times the pixels on the same sensor: each pixel gets a quarter of the light.
    let sharp = View { pitch: 1.25, ..views[0] };
    let shot = shoot(w * 2, h * 2, sharp, light, noise * 2.0, &mut rng);
    let (_, _, px) = process(w * 2, h * 2, &[&shot], &PLAIN, false, false);
    let (e, d) = score(w * 2, h * 2, &luma(&px), &truths[..1]);
    out + &format!("{:44} {e:8.2} {d:8.3}\n", format!("{name}: 4 x the pixels, one frame"))
}

/// Time for a phone-sized photo on this computer.
fn speed(name: &str, w: usize, h: usize, count: usize, recover: bool) {
    let shots: Vec<Vec<u8>> = (0..count).map(|i| {
        let shift = i as f32 * 1.37;
        (0..w * h).flat_map(|k| {
            let (x, y) = ((k % w) as f32 + shift, (k / w) as f32 - shift);
            let v = (120.0 + 60.0 * (x * 0.07).sin() * (y * 0.05).cos() + 30.0 * (x * 0.9 + y * 0.31).sin()) as u8;
            [v, v, v, 255]
        }).collect()
    }).collect();
    let frames: Vec<&[u8]> = shots.iter().map(|s| &s[..]).collect();
    let start = Instant::now();
    let (ow, oh, _) = process(w, h, &frames, &PLAIN, false, recover);
    println!("{name:44} {:6} ms  {ow}x{oh}", start.elapsed().as_millis());
}

fn main() {
    println!("{:44} {:>8} {:>8}", "handheld", "error dB", "detail");
    let runs = [("daylight", 1.0, 0.012), ("indoors", 0.5, 0.04)].map(|(n, l, s)| std::thread::spawn(move || low_resolution(n, l, s)));
    for run in runs { print!("{}", run.join().unwrap()); }
    speed("2 MP, 5 frames, detail recovered", 1600, 1200, 5, true);
    speed("5 MP, 5 frames, detail recovered", 2592, 1944, 5, true);
    speed("12 MP, one frame", 4000, 3000, 1, false);
}
