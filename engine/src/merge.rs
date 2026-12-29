//! Aligns the frames of a burst and merges them, leaving out whatever moved.

use crate::noise::{self, Noise};
use crate::{Rgba, from_lin, luma, par, to_lin};

/// Tile size at full resolution, and the same tile at quarter resolution.
pub const TILE: usize = 32;
const TILE_Q: usize = 8;
/// Full-resolution search around the quarter-resolution match.
const REFINE: i32 = 2;
/// Smaller gains are noise, not a better match.
const CLEARLY_BETTER: f32 = 0.97;
/// Near white, a pixel no longer says how bright the scene was.
const CLIPPED: u8 = 250;

/// Brightness only, at reduced size.
pub struct Luma {
    pub w: usize,
    pub h: usize,
    pub d: Vec<u8>,
}

impl Luma {
    pub fn of(image: Rgba) -> Luma {
        Luma { w: image.w, h: image.h, d: image.px.chunks_exact(4).map(|p| luma(p) as u8).collect() }
    }

    pub fn quarter(image: Rgba) -> Luma {
        let (w, h) = (image.w / 4, image.h / 4);
        let mut d = vec![0u8; w * h];
        par::chunks(&mut d, w, |y, row| {
            for (x, out) in row.iter_mut().enumerate() {
                let mut sum = 0;
                for j in 0..4 {
                    let k = ((y * 4 + j) * image.w + x * 4) * 4;
                    sum += image.px[k..k + 16].chunks_exact(4).map(luma).sum::<u32>();
                }
                *out = (sum >> 4) as u8;
            }
        });
        Luma { w, h, d }
    }

    fn half(&self) -> Luma {
        let (w, h) = (self.w / 2, self.h / 2);
        let at = |x: usize, y: usize| self.d[y * self.w + x] as u32;
        let d = (0..w * h)
            .map(|k| {
                let (x, y) = (k % w * 2, k / w * 2);
                ((at(x, y) + at(x + 1, y) + at(x, y + 1) + at(x + 1, y + 1)) >> 2) as u8
            })
            .collect();
        Luma { w, h, d }
    }

    fn sharpness(&self) -> u64 {
        let rows = self.d.chunks_exact(self.w);
        rows.clone()
            .zip(rows.skip(1))
            .map(|(a, b)| (1..self.w).map(|x| (a[x].abs_diff(a[x - 1]) as u64) + a[x].abs_diff(b[x]) as u64).sum::<u64>())
            .sum()
    }
}

/// How far each tile moved, in quarter-resolution pixels.
struct Motion {
    tx: usize,
    ty: usize,
    d: Vec<(i32, i32)>,
}

/// Some full-width rows of one frame, starting at row `top`.
#[derive(Clone, Copy)]
pub struct Band<'a> {
    pub top: usize,
    pub px: &'a [u8],
}

impl<'a> Band<'a> {
    fn image(self, w: usize) -> Rgba<'a> {
        Rgba { w, h: self.px.len() / (w * 4), px: self.px }
    }
}

pub struct Burst {
    pub w: usize,
    pub h: usize,
    hdr: bool,
    quarters: Vec<Luma>,
    pub reference: usize,
    /// Brings each frame to the reference's brightness, in linear light.
    gains: Vec<f32>,
    motions: Vec<Option<Motion>>,
    pub noise: Noise,
    pub temporal: Option<Noise>,
}

impl Burst {
    pub fn new(w: usize, h: usize, hdr: bool) -> Burst {
        Burst { w, h, hdr, quarters: vec![], reference: 0, gains: vec![], motions: vec![], noise: [0.0; 256], temporal: None }
    }

    pub fn add(&mut self, quarter: Luma) {
        self.quarters.push(quarter);
    }

    /// Picks the reference (the normal exposure, or the sharpest frame) and finds how the others moved.
    pub fn align(&mut self) {
        let q = &self.quarters;
        self.reference = if self.hdr { 0 } else { (0..q.len()).max_by_key(|&i| (q[i].sharpness(), q.len() - i)).unwrap_or(0) };
        let r = self.reference;
        self.gains = (0..q.len()).map(|i| if self.hdr && i != r { exposure_ratio(&q[r], &q[i]) } else { 1.0 }).collect();
        let levels = pyramid(Luma { w: q[r].w, h: q[r].h, d: q[r].d.clone() });
        self.motions = par::map(q.len(), |i| {
            if i == r || q[i].w != q[r].w || q[i].h != q[r].h {
                return None;
            }
            let lut = exposure_lut(self.gains[i]);
            let d = q[i].d.iter().map(|&v| lut[v as usize]).collect();
            Some(track(&levels, &pyramid(Luma { w: q[i].w, h: q[i].h, d })))
        });
    }

    /// Typical movement of a frame in full-resolution pixels: hand shake moves the whole picture together.
    pub fn shift(&self, frame: usize) -> Option<(i32, i32)> {
        self.motions[frame].as_ref().map(|m| {
            let (x, y) = median(&m.d);
            (x * 4, y * 4)
        })
    }

    /// Rows of `frame` needed to merge rows `y0..y1` of the picture.
    pub fn span(&self, frame: usize, y0: usize, y1: usize) -> (usize, usize) {
        let Some(m) = &self.motions[frame] else { return (y0, y1) };
        let row = |y: usize| (y / TILE).min(m.ty - 1);
        let moves = m.d[row(y0) * m.tx..(row(y1 - 1) + 1) * m.tx].iter().map(|d| d.1 * 4);
        let (lo, hi) = moves.fold((i32::MAX, i32::MIN), |(lo, hi), v| (lo.min(v), hi.max(v)));
        let clip = |v: i32| v.clamp(0, self.h as i32) as usize;
        (clip(y0 as i32 + lo - REFINE), clip(y1 as i32 + hi + REFINE))
    }

    /// Measures noise from the same rows of every frame.
    pub fn measure(&mut self, bands: &[Band]) {
        let w = self.w;
        let base = bands[self.reference];
        self.noise = noise::measure(base.image(w), None);
        if self.hdr {
            return;
        }
        let other = (0..bands.len()).find(|&i| i != self.reference && self.motions[i].is_some());
        self.temporal = other.and_then(|i| {
            let (dx, dy) = self.shift(i)?;
            let dy = dy + base.top as i32 - bands[i].top as i32;
            let (a, b) = (base.image(w), bands[i].image(w));
            let (dx, dy) = nudge(a, b, dx, dy);
            Some(noise::measure(a, Some((b, dx, dy))))
        });
    }

    /// Merges the rows of `out`, which start at `y0` (a multiple of [TILE]).
    pub fn merge(&self, y0: usize, bands: &[Band], out: &mut [u8]) {
        let w = self.w;
        let ghost = self.ghost_table();
        let luts: Vec<[u8; 256]> = self.gains.iter().map(|&g| exposure_lut(g)).collect();
        let white = self.gains.iter().fold(1f32, |a, &b| a.max(b));
        let norm = 1.18 / (1.0 + 0.18 / (white * white));
        par::chunks(out, w * TILE * 4, |strip, out| {
            let y0 = y0 + strip * TILE;
            let rows = out.len() / (w * 4);
            let base = &bands[self.reference];
            let from = (y0 - base.top) * w * 4;
            let base = &base.px[from..from + out.len()];
            let mut light = vec![[0f32; 4]; if self.hdr { TILE * TILE } else { 0 }];
            let mut sums = vec![[0u32; 4]; TILE * TILE];
            for x0 in (0..w).step_by(TILE) {
                let cols = TILE.min(w - x0);
                let tile = Tile { w, x0, cols, y0, rows, base };
                if self.hdr { tile.start_hdr(&mut light) } else { tile.start(&mut sums) }
                for (i, band) in bands.iter().enumerate() {
                    let Some(m) = &self.motions[i] else { continue };
                    let d = m.d[(y0 / TILE).min(m.ty - 1) * m.tx + (x0 / TILE).min(m.tx - 1)];
                    let (dx, dy, error) = tile.refine(band, d.0 * 4, d.1 * 4, &luts[i]);
                    let sigma = tile.noise(&self.noise);
                    let (lo, hi) = (1.8 * sigma + 3.0, 4.5 * sigma + 10.0);
                    let trust = (256.0 * (hi - error) / (hi - lo)).clamp(0.0, 256.0) as u32;
                    if self.hdr {
                        tile.add_hdr(band, dx, dy, trust, &ghost, &luts[i], self.gains[i], &mut light);
                    } else if trust > 0 {
                        tile.add(band, dx, dy, trust, &ghost, &mut sums);
                    }
                }
                for y in 0..rows {
                    for x in 0..cols {
                        let k = (y * w + x0 + x) * 4;
                        let rgb = if self.hdr {
                            // Recovered highlights are compressed to fit; mid-grey keeps its place.
                            let [r, g, b, n] = light[y * TILE + x];
                            let l = (0.2126 * r + 0.7152 * g + 0.0722 * b) / n;
                            let s = norm * (1.0 + l / (white * white)) / (1.0 + l) / n;
                            [from_lin(r * s), from_lin(g * s), from_lin(b * s)]
                        } else {
                            let [r, g, b, n] = sums[y * TILE + x];
                            [r, g, b].map(|v| ((v + n / 2) / n) as u8)
                        };
                        out[k..k + 3].copy_from_slice(&rgb);
                        out[k + 3] = 255;
                    }
                }
            }
        });
    }

    /// 256 = same pixel, 0 = something moved. Two shots of a dark wall differ by more than two shots of a bright
    /// one, so the limits follow the noise at each brightness.
    fn ghost_table(&self) -> Vec<u16> {
        (0..65536)
            .map(|k| {
                let (v, d) = (k >> 8, (k & 255) as f32);
                let g1 = 3.5 * self.noise[v] + 4.0;
                let g2 = g1 * 2.5;
                (256.0 * (g2 - d) / (g2 - g1)).clamp(0.0, 256.0) as u16
            })
            .collect()
    }
}

struct Tile<'a> {
    w: usize,
    x0: usize,
    cols: usize,
    y0: usize,
    rows: usize,
    base: &'a [u8],
}

impl Tile<'_> {
    fn base(&self, x: usize, y: usize) -> &[u8] {
        let k = (y * self.w + self.x0 + x) * 4;
        &self.base[k..k + 4]
    }

    fn noise(&self, noise: &Noise) -> f32 {
        let (mut sum, mut n) = (0.0, 0.0);
        for y in (0..self.rows).step_by(8) {
            for x in (0..self.cols).step_by(8) {
                sum += noise[self.base(x, y)[1] as usize];
                n += 1.0;
            }
        }
        sum / n
    }

    /// The part of the tile that the shifted frame covers, with the frame's pixel for the tile's corner.
    fn overlap(&self, band: &Band, dx: i32, dy: i32) -> (std::ops::Range<usize>, std::ops::Range<usize>, i64) {
        let have = (band.px.len() / (self.w * 4)) as i32;
        let (left, top) = (self.x0 as i32 + dx, self.y0 as i32 + dy - band.top as i32);
        let clip = |start: i32, size: usize, limit: i32| {
            let from = (-start).clamp(0, size as i32);
            from as usize..(limit - start).clamp(from, size as i32) as usize
        };
        (clip(left, self.cols, self.w as i32), clip(top, self.rows, have), top as i64 * self.w as i64 + left as i64)
    }

    fn error(&self, band: &Band, dx: i32, dy: i32, lut: &[u8; 256]) -> f32 {
        let (xs, ys, corner) = self.overlap(band, dx, dy);
        let (mut sum, mut n) = (0u32, 0u32);
        for y in ys.step_by(2) {
            for x in xs.clone().step_by(2) {
                let k = (corner + (y * self.w + x) as i64) as usize * 4;
                sum += self.base(x, y)[1].abs_diff(lut[band.px[k + 1] as usize]) as u32;
                n += 1;
            }
        }
        if n < 32 { f32::MAX } else { sum as f32 / n as f32 }
    }

    fn refine(&self, band: &Band, cx: i32, cy: i32, lut: &[u8; 256]) -> (i32, i32, f32) {
        let (mut bx, mut by) = (cx, cy);
        let mut best = self.error(band, bx, by, lut);
        for _ in 0..3 {
            let mut moved = false;
            for (sx, sy) in [(1, 0), (-1, 0), (0, 1), (0, -1)] {
                let (nx, ny) = (bx + sx, by + sy);
                if (nx - cx).abs() > REFINE || (ny - cy).abs() > REFINE {
                    continue;
                }
                let e = self.error(band, nx, ny, lut);
                if e < best * CLEARLY_BETTER {
                    (best, bx, by, moved) = (e, nx, ny, true);
                }
            }
            if !moved {
                break;
            }
        }
        (bx, by, best)
    }

    fn start(&self, sums: &mut [[u32; 4]]) {
        for y in 0..self.rows {
            for x in 0..self.cols {
                let p = self.base(x, y);
                sums[y * TILE + x] = [p[0] as u32 * 256, p[1] as u32 * 256, p[2] as u32 * 256, 256];
            }
        }
    }

    fn add(&self, band: &Band, dx: i32, dy: i32, trust: u32, ghost: &[u16], sums: &mut [[u32; 4]]) {
        let (xs, ys, corner) = self.overlap(band, dx, dy);
        for y in ys {
            for x in xs.clone() {
                let k = (corner + (y * self.w + x) as i64) as usize * 4;
                let q = &band.px[k..k + 4];
                let g = self.base(x, y)[1];
                let n = (trust * ghost[(g as usize) << 8 | g.abs_diff(q[1]) as usize] as u32) >> 8;
                let s = &mut sums[y * TILE + x];
                s[0] += q[0] as u32 * n;
                s[1] += q[1] as u32 * n;
                s[2] += q[2] as u32 * n;
                s[3] += n;
            }
        }
    }

    fn start_hdr(&self, light: &mut [[f32; 4]]) {
        for y in 0..self.rows {
            for x in 0..self.cols {
                let p = self.base(x, y);
                let n = if clipped(p) { 0.02 } else { well_exposed(p) + 0.03 };
                light[y * TILE + x] = [to_lin(p[0]) * n, to_lin(p[1]) * n, to_lin(p[2]) * n, n];
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn add_hdr(&self, band: &Band, dx: i32, dy: i32, trust: u32, ghost: &[u16], lut: &[u8; 256], gain: f32, light: &mut [[f32; 4]]) {
        let (xs, ys, corner) = self.overlap(band, dx, dy);
        for y in ys {
            for x in xs.clone() {
                let k = (corner + (y * self.w + x) as i64) as usize * 4;
                let q = &band.px[k..k + 4];
                if clipped(q) {
                    continue;
                }
                let p = self.base(x, y);
                let mut n = well_exposed(q);
                if !clipped(p) {
                    // Trust this frame only where it shows the same scene as the reference.
                    let g = p[1];
                    n *= ghost[(g as usize) << 8 | g.abs_diff(lut[q[1] as usize]) as usize] as f32 / 256.0 * trust as f32 / 256.0;
                }
                let s = &mut light[y * TILE + x];
                (0..3).for_each(|c| s[c] += to_lin(q[c]) * gain * n);
                s[3] += n;
            }
        }
    }
}

fn clipped(p: &[u8]) -> bool {
    p[..3].iter().any(|&v| v >= CLIPPED)
}

fn well_exposed(p: &[u8]) -> f32 {
    static TABLE: std::sync::LazyLock<[f32; 256]> = std::sync::LazyLock::new(|| {
        std::array::from_fn(|v| {
            let t = v as f32 / 255.0 - 0.5;
            (-(t * t) / 0.08).exp()
        })
    });
    TABLE[luma(p) as usize]
}

fn exposure_lut(gain: f32) -> [u8; 256] {
    std::array::from_fn(|v| if gain == 1.0 { v as u8 } else { from_lin(to_lin(v as u8) * gain) })
}

/// Linear-light ratio reference / frame over pixels that are well exposed in both.
fn exposure_ratio(a: &Luma, b: &Luma) -> f32 {
    let usable = 25..=225;
    let mut ratios: Vec<f32> = (a.d.iter().zip(&b.d))
        .step_by(3)
        .filter(|(a, b)| usable.contains(*a) && usable.contains(*b))
        .map(|(&a, &b)| to_lin(a) / to_lin(b))
        .collect();
    if ratios.len() < 100 {
        return 1.0;
    }
    let mid = ratios.len() / 2;
    ratios.select_nth_unstable_by(mid, f32::total_cmp).1.clamp(0.05, 20.0)
}

fn pyramid(l: Luma) -> Vec<Luma> {
    let mut levels = vec![l];
    while let Some(last) = levels.last() {
        if levels.len() == 4 || last.w < TILE_Q * 8 || last.h < TILE_Q * 8 {
            break;
        }
        levels.push(last.half());
    }
    levels
}

fn sad(r: &Luma, a: &Luma, x0: usize, y0: usize, (dx, dy): (i32, i32), limit: u32) -> u32 {
    let (x1, y1) = (r.w.min(x0 + TILE_Q), r.h.min(y0 + TILE_Q));
    let left = x0 as i32 + dx;
    let inside = left >= 0 && left as usize + (x1 - x0) <= a.w;
    let mut sum = 0;
    for y in y0..y1 {
        let row = &r.d[y * r.w + x0..y * r.w + x1];
        let from = (y as i32 + dy).clamp(0, a.h as i32 - 1) as usize * a.w;
        sum += if inside {
            row.iter().zip(&a.d[from + left as usize..]).map(|(p, q)| p.abs_diff(*q) as u32).sum::<u32>()
        } else {
            let at = |i: usize| a.d[from + (left + i as i32).clamp(0, a.w as i32 - 1) as usize];
            row.iter().enumerate().map(|(i, p)| p.abs_diff(at(i)) as u32).sum()
        };
        if sum > limit {
            break;
        }
    }
    sum
}

/// Coarse-to-fine tile motion, HDR+ style: each tile tries its parent's motion and the two nearest neighbours'.
fn track(reference: &[Luma], alt: &[Luma]) -> Motion {
    let mut prev: Option<Motion> = None;
    for (level, (r, a)) in reference.iter().zip(alt).enumerate().rev() {
        let (tx, ty) = ((r.w / TILE_Q).max(1), (r.h / TILE_Q).max(1));
        let radius = if prev.is_none() { 4 } else if level > 0 { 2 } else { 1 };
        let mut d = Vec::with_capacity(tx * ty);
        for j in 0..ty {
            for i in 0..tx {
                let mut starts = vec![(0, 0)];
                if let Some(m) = &prev {
                    let (pi, pj) = ((i / 2).min(m.tx - 1) as i32, (j / 2).min(m.ty - 1) as i32);
                    let (ni, nj) = (pi + if i % 2 == 0 { -1 } else { 1 }, pj + if j % 2 == 0 { -1 } else { 1 });
                    starts.clear();
                    for (x, y) in [(pi, pj), (ni, pj), (pi, nj)] {
                        if x >= 0 && y >= 0 && x < m.tx as i32 && y < m.ty as i32 {
                            let (dx, dy) = m.d[y as usize * m.tx + x as usize];
                            if !starts.contains(&(dx * 2, dy * 2)) {
                                starts.push((dx * 2, dy * 2));
                            }
                        }
                    }
                }
                let (mut best, mut at) = (u32::MAX, (0i32, 0i32));
                for (cx, cy) in starts {
                    for y in cy - radius..=cy + radius {
                        for x in cx - radius..=cx + radius {
                            let s = sad(r, a, i * TILE_Q, j * TILE_Q, (x, y), best);
                            if s < best || (s == best && x.abs() + y.abs() < at.0.abs() + at.1.abs()) {
                                (best, at) = (s, (x, y));
                            }
                        }
                    }
                }
                d.push(at);
            }
        }
        prev = Some(Motion { tx, ty, d });
    }
    let mut m = prev.unwrap();
    // In dark or plain tiles the best match is mostly chance, and following it smears texture, so a tile keeps its
    // own motion only when that is clearly better than the shared one.
    let shared = median(&m.d);
    for (k, d) in m.d.iter_mut().enumerate() {
        let error = |d| sad(&reference[0], &alt[0], k % m.tx * TILE_Q, k / m.tx * TILE_Q, d, u32::MAX) as f32;
        if *d != shared && error(shared) <= error(*d) * 1.35 + (TILE_Q * TILE_Q) as f32 {
            *d = shared;
        }
    }
    m
}

fn median(d: &[(i32, i32)]) -> (i32, i32) {
    let mid = |mut v: Vec<i32>| {
        let m = v.len() / 2;
        *v.select_nth_unstable(m).1
    };
    (mid(d.iter().map(|d| d.0).collect()), mid(d.iter().map(|d| d.1).collect()))
}

/// Finds the best whole-pixel shift near (dx, dy) for the whole picture.
fn nudge(a: Rgba, b: Rgba, dx: i32, dy: i32) -> (i32, i32) {
    let error = |dx: i32, dy: i32| {
        let (mut sum, mut n) = (0u64, 0u64);
        for y in (0..a.h).step_by(8) {
            for x in (0..a.w).step_by(8) {
                let (bx, by) = (x as i32 + dx, y as i32 + dy);
                if bx >= 0 && by >= 0 && (bx as usize) < b.w && (by as usize) < b.h {
                    let k = (by as usize * b.w + bx as usize) * 4 + 1;
                    sum += a.px[(y * a.w + x) * 4 + 1].abs_diff(b.px[k]) as u64;
                    n += 1;
                }
            }
        }
        if n == 0 { u64::MAX } else { sum * 1000 / n }
    };
    let near = (-3i32..=3).flat_map(|y| (-3i32..=3).map(move |x| (dx + x, dy + y)));
    near.min_by_key(|&(x, y)| (error(x, y), x.abs_diff(dx) + y.abs_diff(dy))).unwrap()
}
