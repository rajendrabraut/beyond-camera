//! Aligns the frames of a burst and merges them, leaving out whatever moved.

use crate::finish;
use crate::noise::{self, Noise};
use crate::{Rgba, from_lin, luma, par, to_lin};

/// Tile size at full resolution, and the same tile at quarter resolution.
pub const TILE: usize = 32;
const TILE_Q: usize = 8;
/// Full-resolution search around the quarter-resolution match.
const REFINE: i32 = 2;
/// Smaller gains are noise, not a better match.
const CLEARLY_BETTER: f32 = 0.97;
/// Share of the reference's fine variation (texture and grain) below which a frame of the same exposure counts as
/// smeared.
const SMEARED: f32 = 0.65;
/// Every 8-bit value as itself: the reference's own values.
const IDENTITY: [u8; 256] = {
    let mut t = [0u8; 256];
    let mut i = 0;
    while i < 256 {
        t[i] = i as u8;
        i += 1;
    }
    t
};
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
    /// Brings each frame to the reference's brightness, in linear light: one number per frame, enough to follow motion.
    gains: Vec<f32>,
    /// What each 8-bit value of a frame means in the reference's linear light. Measured from the frames themselves,
    /// because a phone's JPEG has its own tone curve, and one gain per frame leaves bands where frames hand over.
    response: Vec<[f32; 256]>,
    motions: Vec<Option<Motion>>,
    pub noise: Noise,
    pub temporal: Option<Noise>,
}

impl Burst {
    pub fn new(w: usize, h: usize, hdr: bool) -> Burst {
        Burst {
            w, h, hdr, quarters: vec![], reference: 0, gains: vec![], response: vec![], motions: vec![], noise: [0.0; 256],
            temporal: None,
        }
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
        let motions = &self.motions;
        self.response = par::map(q.len(), |i| match &motions[i] {
            Some(m) if self.hdr => response(&q[r], &q[i], median(&m.d), self.gains[i]),
            _ => linear(self.gains[i]),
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
            // The merge is no grainier than the normal frame at the same brightness. Measured on the merge alone, fine
            // regular texture in recovered highlights (railings, blinds, window frames) reads as grain and is smoothed.
            self.temporal = Some(self.noise);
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
        let luts: Vec<[u8; 256]> = self.response.iter().map(to_reference).collect();
        let (white, norm) = self.curve();
        let floors: Vec<f32> = self.response.iter().map(|r| r[CLIPPED as usize]).collect();
        par::chunks(out, w * TILE * 4, |strip, out| {
            let y0 = y0 + strip * TILE;
            let rows = out.len() / (w * 4);
            let base = &bands[self.reference];
            let from = (y0 - base.top) * w * 4;
            let base = &base.px[from..from + out.len()];
            let mut light = vec![[0f32; 4]; if self.hdr { TILE * TILE } else { 0 }];
            // In HDR, the least light a pixel can have had: a clipped pixel says the scene was at least that bright.
            let mut floor = vec![0f32; if self.hdr { TILE * TILE } else { 0 }];
            let mut sums = vec![[0u32; 4]; TILE * TILE];
            for x0 in (0..w).step_by(TILE) {
                let cols = TILE.min(w - x0);
                let tile = Tile { w, x0, cols, y0, rows, base };
                if self.hdr { tile.start_hdr(&mut light, &mut floor, floors[self.reference]) } else { tile.start(&mut sums) }
                let sigma = tile.noise(&self.noise);
                let crisp = tile.texture(None, 0, 0, &IDENTITY);
                // In HDR, how clearly the reference shows texture here: frames of other exposures have other grain, so
                // in plain tiles their fine variation says nothing about sharpness.
                let textured = ((crisp / (2.0 * sigma * sigma + 1.0) - 1.1) / 0.4).clamp(0.0, 1.0);
                for (i, band) in bands.iter().enumerate() {
                    let Some(m) = &self.motions[i] else { continue };
                    let d = m.d[(y0 / TILE).min(m.ty - 1) * m.tx + (x0 / TILE).min(m.tx - 1)];
                    let (dx, dy, error) = tile.refine(band, d.0 * 4, d.1 * 4, &luts[i]);
                    let (lo, hi) = (1.8 * sigma + 3.0, 4.5 * sigma + 10.0);
                    let mut trust = (256.0 * (hi - error) / (hi - lo)).clamp(0.0, 256.0);
                    if trust > 0.0 {
                        // A frame smeared by hand shake or a longer exposure shows the same texture with less
                        // contrast; averaged in, it softens the merge. It counts less the less of the reference's fine
                        // variation it shows (the per-frame sharpness weighting of lucky imaging, Fried 1978, applied
                        // per tile).
                        let ratio = (tile.texture(Some(band), dx, dy, &luts[i]) + 1.0) / (crisp + 1.0);
                        trust *= if self.hdr {
                            1.0 - textured * (1.0 - ratio.min(1.0).powi(4))
                        } else {
                            // Frames of one exposure share their grain, so a plain tile reads about 1 and keeps its
                            // trust, without relying on a measure of the grain; a frame that shows a quarter less fine
                            // variation than the reference was smeared and counts very little.
                            ((ratio - SMEARED) / (0.95 - SMEARED)).clamp(0.0, 1.0).powi(2)
                        };
                    }
                    let trust = trust as u32;
                    if self.hdr {
                        let lut = (&luts[i], &self.response[i]);
                        tile.add_hdr(band, dx, dy, trust, &ghost, lut, floors[i], &mut light, &mut floor);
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
                            let mut l = (0.2126 * r + 0.7152 * g + 0.0722 * b) / n;
                            // Blown out in every frame: as bright as the darkest frame could show, never grey.
                            let wanted = floor[y * TILE + x];
                            let lift = if l < wanted { wanted / l.max(1e-6) } else { 1.0 };
                            l *= lift;
                            let s = lift * norm * (1.0 + l / (white * white)) / (1.0 + l) / n;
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
        let base = &bands[self.reference];
        let from = (y0 - base.top) * w * 4;
        self.keep_detail(&base.px[from..from + out.len()], out);
    }

    /// Gives the merge back the reference's own fine detail wherever that clearly stands above the grain.
    ///
    /// Frames are lined up to whole pixels, so a frame that was off by part of a pixel averages fine texture
    /// (leaves, fabric, lettering) a little out of step, and the merge comes out softer than its sharpest frame.
    /// Here the merge keeps its own coarse light and its calmer grain, and takes its fine detail from the reference
    /// where that detail is well above the reference's grain: the guide-image detail transfer of Petschnigg et al.
    /// (2004) and Eisemann and Durand (2004), used with the reference frame as guide. Plain areas keep the merge.
    ///
    /// HDR's highlight compression also flattens texture in the mid-tones by up to a quarter. There the merge's own
    /// texture, split from its coarse light by an edge-following base, gets back the contrast the curve took: the
    /// base/detail split of Durand and Dorsey (2002), where only the base is compressed. Blown-out parts of the
    /// reference are left to the merge.
    fn keep_detail(&self, reference: &[u8], out: &mut [u8]) {
        /// Radius of the box whose mean is the coarse light; what is left is the fine detail.
        const R: usize = 2;
        /// Radius of HDR's base light: its highlight compression flattens texture at every size, not just the finest.
        const WIDE: usize = 6;
        const ROWS: usize = 64;
        /// Local strength of the reference's detail, in units of its grain, where the transfer starts and where it is
        /// complete. Grain alone reads about 1 here (a 5x5 window of the 5x5 high-pass); the test below keeps it out.
        const FROM: f32 = 1.0;
        const FULL: f32 = 1.6;
        /// Share of the reference's fine variation that grain alone leaves in a merge of a few frames, at most, and the
        /// share from which it is all detail.
        const SAME: f32 = 0.3;
        const ALL: f32 = 0.55;
        let (w, rows) = (self.w, out.len() / (self.w * 4));
        // Rows each strip reads above and below: two boxes in a row each way.
        let margin = 2 * if self.hdr { WIDE } else { R };
        if rows == 0 || w < 2 * WIDE + 1 {
            return;
        }
        let (white, norm) = self.curve();
        let gains: Vec<f32> = (0..256).map(|v| (1.0 / slope(to_lin(v as u8), white, norm)).min(1.35)).collect();
        // The reference as the merge would show it: in HDR, through the merge's own highlight compression, so that
        // edges and coarse light match and only the fine detail differs.
        let tone: Vec<f32> = (0..256)
            .map(|v| if self.hdr { encode(compress(to_lin(v as u8), white, norm)) } else { v as f32 })
            .collect();
        let shown: Vec<i32> = tone.iter().map(|v| v.round() as i32).collect();
        // The reference's grain at each level of `shown`: the grain at the level it came from, times the curve's slope.
        let grain: Vec<f32> = (0..256)
            .map(|u| {
                let v = (0..256).find(|&v| tone[v] >= u as f32).unwrap_or(255);
                let (a, b) = (v.saturating_sub(1), (v + 1).min(255));
                self.noise[v] * (tone[b] - tone[a]) / (b - a) as f32
            })
            .collect();
        // The merge as it is before this step: strips change their own rows and read their neighbours'.
        let merged: Vec<u8> = out.chunks_exact(4).map(|p| luma(p) as u8).collect();
        let area = ((2 * R + 1) * (2 * R + 1)) as f32;
        // `strength` below is area³ times the mean square of the reference's detail; where it is under this, at the
        // level of the coarse light, there is no detail to transfer.
        let faint: Vec<f32> = grain.iter().map(|s| (FROM * s.max(0.5)).powi(2) * area.powi(3)).collect();
        par::chunks(out, w * ROWS * 4, |strip, out| {
            let y0 = strip * ROWS;
            let n = out.len() / (w * 4);
            let total = n + 2 * margin;
            // The rows this strip needs around it; the band's edges repeat, so bands meet without a seam.
            let row = |j: usize| (y0 + j).saturating_sub(margin).min(rows - 1) * w;
            let mut r = Vec::with_capacity(w * total);
            let mut m = Vec::with_capacity(w * total);
            for j in 0..total {
                r.extend(reference[row(j) * 4..(row(j) + w) * 4].chunks_exact(4).map(|p| shown[luma(p) as usize]));
                m.extend(merged[row(j)..row(j) + w].iter().map(|&v| v as i32));
            }
            // Sums over 5x5 squares: the coarse light of the reference and of the difference from the merge.
            let [br, bd] = box_sums(w, total, R, |k| [r[k], r[k] - m[k]]);
            // How strong the fine detail is around each pixel, in the reference and in the merge (whose coarse light
            // is the reference's minus the difference's).
            let a = area as i32;
            let [strength, calm] =
                box_sums(w, total, R, |k| [(r[k] * a - br[k]).pow(2), (m[k] * a - br[k] + bd[k]).pow(2)]);
            let (wide, near_white) = if self.hdr {
                let pixels = |j: usize| reference[row(j) * 4..(row(j) + w) * 4].chunks_exact(4);
                let blown: Vec<i32> = (0..total).flat_map(|j| pixels(j).map(|p| clipped(p) as i32)).collect();
                let [near_white] = box_sums(w, total, R + 2, |k| [blown[k]]);
                (smooth_base(&m, w, total, WIDE), near_white)
            } else {
                (vec![], vec![])
            };
            for (k, p) in out.chunks_exact_mut(4).enumerate() {
                let s = k + margin * w;
                let level = (br[s] / area as i32).clamp(0, 255) as usize;
                if !self.hdr && (strength[s] as f32 <= faint[level] || (calm[s] as f32) < SAME * strength[s] as f32) {
                    continue;
                }
                // Detail counts once its local strength is clearly above the reference's grain there.
                let sigma = grain[level].max(0.5);
                let local = (strength[s] as f32 / area).sqrt() / area;
                let keep = ((local / sigma - FROM) / (FULL - FROM)).clamp(0.0, 1.0);
                // Detail is in every frame and survives the merge; grain differs from frame to frame and mostly
                // averages out, even grain the camera smeared, which one frame can't tell from texture. Where the merge
                // kept little of the reference's fine variation, that variation was grain.
                let kept = calm[s] as f32 / strength[s].max(1) as f32;
                let keep = keep.min(((kept - SAME) / (ALL - SAME)).clamp(0.0, 1.0));
                if keep == 0.0 && !self.hdr {
                    continue;
                }
                let (r, m, br) = (r[s] as f32, m[s] as f32, br[s] as f32 / area);
                // Fine detail of the reference, and of the merge: each minus its own coarse light.
                let (detail, own) = (r - br, m - br + bd[s] as f32 / area);
                let (mut gain, mut flat, mut weight) = (1.0, 0.0, 1.0);
                if self.hdr {
                    // Fades out where a quarter of the square around is blown out.
                    weight = (1.0 - 4.0 * near_white[s] as f32 / ((2 * R + 5) * (2 * R + 5)) as f32).clamp(0.0, 1.0);
                    if weight == 0.0 {
                        continue;
                    }
                    let (base, edge) = wide[s];
                    gain = gains[(base + 0.5).clamp(0.0, 255.0) as usize];
                    // Gives texture back the contrast the compression took. Near big edges the base follows them and
                    // the gain fades, so they get no halo.
                    flat = (gain - 1.0) * (m - base) * (1.0 - edge * edge);
                }
                // The reference's detail in place of the merge's, with the same contrast given back.
                let delta = (weight * (flat + gain * keep * (detail - own))).round() as i32;
                if delta != 0 {
                    for c in &mut p[..3] {
                        *c = (*c as i32 + delta).clamp(0, 255) as u8;
                    }
                }
            }
        });
    }

    /// The HDR merge's brightest light and the factor that keeps mid-grey in place.
    fn curve(&self) -> (f32, f32) {
        // Headroom above the brightest light a frame can show, so recovered highlights keep their texture below white.
        let white = 1.3 * self.response.iter().fold(1f32, |a, r| a.max(r[CLIPPED as usize]));
        (white, 1.18 / (1.0 + 0.18 / (white * white)))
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

    /// Mean squared difference between neighbouring pixels: how much fine texture (and grain) the tile shows, in
    /// the reference (`band` None) or in a frame shifted by (dx, dy), in the reference's values.
    fn texture(&self, band: Option<&Band>, dx: i32, dy: i32, lut: &[u8; 256]) -> f32 {
        let (xs, ys, corner) = match band {
            Some(band) => self.overlap(band, dx, dy),
            None => (0..self.cols, 0..self.rows, 0),
        };
        let at = |x: usize, y: usize| match band {
            Some(band) => lut[band.px[(corner + (y * self.w + x) as i64) as usize * 4 + 1] as usize] as i32,
            None => self.base(x, y)[1] as i32,
        };
        let (mut sum, mut n) = (0i64, 0i64);
        for y in ys.clone().step_by(2).filter(|&y| y + 1 < ys.end) {
            for x in xs.clone().step_by(2).filter(|&x| x + 1 < xs.end) {
                let c = at(x, y);
                let (a, b) = (at(x + 1, y) - c, at(x, y + 1) - c);
                sum += (a * a + b * b) as i64;
                n += 2;
            }
        }
        if n == 0 { 0.0 } else { sum as f32 / n as f32 }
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
                let p = self.base(x, y);
                let n = (trust * ghost[(p[1] as usize) << 8 | apart(p, [q[0], q[1], q[2]]) as usize] as u32) >> 8;
                let s = &mut sums[y * TILE + x];
                s[0] += q[0] as u32 * n;
                s[1] += q[1] as u32 * n;
                s[2] += q[2] as u32 * n;
                s[3] += n;
            }
        }
    }

    fn start_hdr(&self, light: &mut [[f32; 4]], floor: &mut [f32], clip: f32) {
        for y in 0..self.rows {
            for x in 0..self.cols {
                let p = self.base(x, y);
                let over = clipped(p);
                // A clipped reference only says "at least this bright" (kept in `floor`), so it barely counts.
                let n = ((well_exposed(p) + 0.03) * headroom(p)).max(1e-4);
                let c = [to_lin(p[0]), to_lin(p[1]), to_lin(p[2])];
                light[y * TILE + x] = [c[0] * n, c[1] * n, c[2] * n, n];
                floor[y * TILE + x] = if over { clip } else { lum(c) * (1.0 - headroom(p)) };
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn add_hdr(
        &self, band: &Band, dx: i32, dy: i32, trust: u32, ghost: &[u16], (lut, lin): (&[u8; 256], &[f32; 256]), clip: f32,
        light: &mut [[f32; 4]], floor: &mut [f32],
    ) {
        let (xs, ys, corner) = self.overlap(band, dx, dy);
        for y in ys {
            for x in xs.clone() {
                let k = (corner + (y * self.w + x) as i64) as usize * 4;
                let q = &band.px[k..k + 4];
                let p = self.base(x, y);
                // Near white in the reference, a frame that shows the same scene says how bright it was at least: all
                // of it when clipped there too, and more of its own reading the closer that comes to its white.
                let near_white = headroom(p) < 1.0 && trust >= 128;
                if clipped(q) {
                    if near_white {
                        floor[y * TILE + x] = floor[y * TILE + x].max(clip);
                    }
                    continue;
                }
                if near_white {
                    let c = [lin[q[0] as usize], lin[q[1] as usize], lin[q[2] as usize]];
                    floor[y * TILE + x] = floor[y * TILE + x].max(lum(c) * (1.0 - headroom(q)));
                }
                let mut n = well_exposed(q) * headroom(q);
                if !clipped(p) {
                    // Trust this frame only where it shows the same scene as the reference.
                    let d = apart(p, [lut[q[0] as usize], lut[q[1] as usize], lut[q[2] as usize]]);
                    n *= ghost[(p[1] as usize) << 8 | d as usize] as f32 / 256.0 * trust as f32 / 256.0;
                }
                let s = &mut light[y * TILE + x];
                (0..3).for_each(|c| s[c] += lin[q[c] as usize] * n);
                s[3] += n;
            }
        }
    }
}

/// How different two pixels are, for the ghost check: the largest difference of the three channels. Green alone lets
/// a red or blue object pass for something dark of the same green, and its colour is merged in, a tile at a time.
fn apart(p: &[u8], q: [u8; 3]) -> u8 {
    p[0].abs_diff(q[0]).max(p[1].abs_diff(q[1])).max(p[2].abs_diff(q[2]))
}

/// Sums of each of the `N` values `at(k)` (k = y * w + x) over each (2r+1) square, edges repeated. Whole numbers, so
/// the running sums never drift; several at once, so each pixel is read once.
fn box_sums<const N: usize>(w: usize, h: usize, r: usize, at: impl Fn(usize) -> [i32; N]) -> [Vec<i32>; N] {
    let mut out: [Vec<i32>; N] = std::array::from_fn(|_| vec![0i32; w * h]);
    // Across: each row, its ends repeated r times, summed with a running sum.
    let mut padded: [Vec<i32>; N] = std::array::from_fn(|_| vec![0i32; w + 2 * r]);
    for y in 0..h {
        for x in 0..w + 2 * r {
            let v = at(y * w + x.saturating_sub(r).min(w - 1));
            padded.iter_mut().zip(v).for_each(|(plane, v)| plane[x] = v);
        }
        for i in 0..N {
            let row = &padded[i];
            let mut sum: i32 = row[..2 * r].iter().sum();
            for ((o, enter), leave) in out[i][y * w..(y + 1) * w].iter_mut().zip(&row[2 * r..]).zip(row) {
                sum += enter;
                *o = sum;
                sum -= leave;
            }
        }
    }
    // Down: the same over the row sums, a whole row at a time.
    for plane in &mut out {
        let across = std::mem::take(plane);
        let mut sums = vec![0i32; w * h];
        let row = |y: usize| &across[y * w..(y + 1) * w];
        let mut sum = vec![0i32; w];
        for k in 0..=2 * r {
            sum.iter_mut().zip(row(k.saturating_sub(r).min(h - 1))).for_each(|(s, v)| *s += v);
        }
        for (y, dst) in sums.chunks_exact_mut(w).enumerate() {
            dst.copy_from_slice(&sum);
            let (enter, leave) = (row((y + r + 1).min(h - 1)), row(y.saturating_sub(r)));
            sum.iter_mut().zip(enter.iter().zip(leave)).for_each(|(s, (e, l))| *s += e - l);
        }
        *plane = sums;
    }
    out
}

/// The coarse light of `m`: smooth over texture, but following edges much stronger than texture, so that what is
/// left (`m` minus this) is texture without edges. With it, how much it follows `m` there (0 over texture, near 1 at
/// a big edge). A self-guided filter (He, Sun and Tang 2010) with a fixed contrast limit, as in the edge-aware
/// base/detail split for tone mapping of Durand and Dorsey (2002).
fn smooth_base(m: &[i32], w: usize, h: usize, r: usize) -> Vec<(f32, f32)> {
    /// Contrast, in 8-bit levels, above which a change counts as an edge rather than texture.
    const EDGE: f32 = 24.0;
    let area = ((2 * r + 1) * (2 * r + 1)) as f32;
    let [sum, sum_sq] = box_sums(w, h, r, |k| [m[k], m[k] * m[k]]);
    let mut a = vec![0f32; m.len()];
    let mut b = vec![0f32; m.len()];
    for k in 0..m.len() {
        let mean = sum[k] as f32 / area;
        let v = (sum_sq[k] as f32 / area - mean * mean).max(0.0);
        a[k] = v / (v + EDGE * EDGE);
        b[k] = mean * (1.0 - a[k]);
    }
    let (ma, mb) = (finish::blur(&a, w, h, r), finish::blur(&b, w, h, r));
    m.iter().zip(ma.iter().zip(&mb)).map(|(&v, (&a, b))| (a * v as f32 + b, a)).collect()
}

/// The HDR merge's highlight compression: linear light in, linear light out. Mid-grey keeps its place.
fn compress(l: f32, white: f32, norm: f32) -> f32 {
    norm * l * (1.0 + l / (white * white)) / (1.0 + l)
}

/// Linear light to an 8-bit sRGB value, without rounding.
fn encode(c: f32) -> f32 {
    let c = c.clamp(0.0, 1.0);
    255.0 * if c <= 0.0031308 { c * 12.92 } else { 1.055 * c.powf(1.0 / 2.4) - 0.055 }
}

/// How much the HDR merge's highlight compression flattens local contrast at output light `out` (1 = not at all): the
/// slope of its curve on log axes, read where the curve gives `out`. Contrast in a picture is a ratio of light, so
/// this is what fine detail keeps of its contrast there.
fn slope(out: f32, white: f32, norm: f32) -> f32 {
    // The curve is out = norm * l * (1 + l / white²) / (1 + l); solve for l.
    let (a, b) = (norm / (white * white), norm - out);
    let l = if a > 0.0 { (-b + (b * b + 4.0 * a * out).sqrt()) / (2.0 * a) } else { out / b.max(1e-3) };
    let q = l / (white * white);
    (1.0 + q / (1.0 + q) - l / (1.0 + l)).clamp(0.4, 1.0)
}

fn clipped(p: &[u8]) -> bool {
    p[..3].iter().any(|&v| v >= CLIPPED)
}

fn lum(c: [f32; 3]) -> f32 {
    0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
}

/// 1 well below white, falling to 0 at the clipping point: the tone curve's shoulder bends values there, so a frame
/// hands over gradually instead of at one level, which would leave a visible step.
fn headroom(p: &[u8]) -> f32 {
    let top = p[0].max(p[1]).max(p[2]);
    ((CLIPPED as f32 - top as f32) / 24.0).clamp(0.0, 1.0)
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

/// Each value at one gain in linear light: what an sRGB picture would mean.
fn linear(gain: f32) -> [f32; 256] {
    std::array::from_fn(|v| to_lin(v as u8) * gain)
}

/// The reference's 8-bit value for each value of a frame.
fn to_reference(lin: &[f32; 256]) -> [u8; 256] {
    std::array::from_fn(|v| from_lin(lin[v]))
}

/// Linear light of a fractional 8-bit value.
fn to_lin_f(v: f32) -> f32 {
    let v = v.clamp(0.0, 255.0);
    let i = (v as usize).min(254);
    to_lin(i as u8) + (to_lin(i as u8 + 1) - to_lin(i as u8)) * (v - i as f32)
}

/// What each value of `frame` means in the reference's linear light, from the pixels the two share (a comparametric
/// estimate, after Mann and Picard 1995 and Grossberg and Nayar 2003). `shift` lines the frame up with the reference,
/// in quarter-size pixels. Values the reference can't vouch for (clipped there, or never seen) keep the nearest
/// measured ratio, so the curve stays smooth and only ever rises.
fn response(reference: &Luma, frame: &Luma, (dx, dy): (i32, i32), gain: f32) -> [f32; 256] {
    // Below the toe the reference is mostly noise; near its top the phone's shoulder and clipping bend it.
    const LOW: u8 = 3;
    const HIGH: u8 = CLIPPED - 6;
    let mut hist = vec![[0u32; 256]; 256];
    for y in (0..reference.h).step_by(2) {
        let fy = y as i32 + dy;
        if fy < 0 || fy >= frame.h as i32 {
            continue;
        }
        for x in (0..reference.w).step_by(2) {
            let fx = x as i32 + dx;
            if fx < 0 || fx >= frame.w as i32 {
                continue;
            }
            let (a, b) = (reference.d[y * reference.w + x], frame.d[fy as usize * frame.w + fx as usize]);
            if (LOW..=HIGH).contains(&a) && (1..CLIPPED).contains(&b) {
                hist[b as usize][a as usize] += 1;
            }
        }
    }
    let total: u32 = hist.iter().map(|h| h.iter().sum::<u32>()).sum();
    let enough = (total / 2000).max(12);
    let mut ratio = [f32::NAN; 256];
    for v in 1..256 {
        let h = &hist[v];
        let n: u32 = h.iter().sum();
        if n < enough {
            continue;
        }
        // Median, read between levels so neighbouring values don't share one answer.
        let half = n as f32 / 2.0;
        let mut seen = 0.0;
        for (a, &c) in h.iter().enumerate() {
            if c > 0 && seen + c as f32 >= half {
                let at = a as f32 - 0.5 + (half - seen) / c as f32;
                ratio[v] = to_lin_f(at) / to_lin(v as u8);
                break;
            }
            seen += c as f32;
        }
    }
    let known: Vec<usize> = (0..256).filter(|&v| ratio[v].is_finite()).collect();
    if known.is_empty() {
        return linear(gain);
    }
    // Fill the gaps: inside, from the measured neighbours; beyond them, the nearest measured ratio.
    for v in 0..256 {
        if ratio[v].is_finite() {
            continue;
        }
        let below = known.iter().rev().find(|&&k| k < v);
        let above = known.iter().find(|&&k| k > v);
        ratio[v] = match (below, above) {
            (Some(&a), Some(&b)) => ratio[a] + (ratio[b] - ratio[a]) * (v - a) as f32 / (b - a) as f32,
            (Some(&a), None) => ratio[a],
            (None, Some(&b)) => ratio[b],
            (None, None) => gain,
        };
    }
    // Calm the medians' noise, keep every ratio near the measured gain, then make sure brighter stays brighter.
    let smooth: Vec<f32> = (0..256usize)
        .map(|v| {
            let (from, to) = (v.saturating_sub(3), (v + 3).min(255));
            (from..=to).map(|k| ratio[k]).sum::<f32>() / (to - from + 1) as f32
        })
        .collect();
    let mut out = [0f32; 256];
    for v in 1..256 {
        let r = smooth[v].clamp(gain / 4.0, gain * 4.0);
        out[v] = (to_lin(v as u8) * r).max(out[v - 1] * 1.0001 + 1e-6);
    }
    out
}

fn exposure_lut(gain: f32) -> [u8; 256] {
    std::array::from_fn(|v| if gain == 1.0 { v as u8 } else { from_lin(to_lin(v as u8) * gain) })
}

/// Linear-light ratio reference / frame over pixels that are well exposed in both.
fn exposure_ratio(a: &Luma, b: &Luma) -> f32 {
    // Well-exposed pixels first; a scene of deep shadow and glare has few, so then nearly every unclipped one.
    let strict = ratio_over(a, b, 25..=225);
    if strict.is_finite() { strict } else { ratio_over(a, b, 4..=245) }
}

fn ratio_over(a: &Luma, b: &Luma, usable: std::ops::RangeInclusive<u8>) -> f32 {
    let mut ratios: Vec<f32> = (a.d.iter().zip(&b.d))
        .step_by(3)
        .filter(|(a, b)| usable.contains(*a) && usable.contains(*b))
        .map(|(&a, &b)| to_lin(a) / to_lin(b))
        .collect();
    if ratios.len() < 100 {
        return if usable.start() == &4 { 1.0 } else { f32::NAN };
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
