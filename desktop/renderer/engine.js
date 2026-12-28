// Port of the Android engine (app/.../engine/BurstEngine.kt and GrainFilter.kt) for webcam frames.
// Images are { width, height, data } with RGBA bytes, like ImageData.

export const TUNING = {
  photo: { shadows: 0.22, highlights: 0.3, chroma: 0.45, sharpen: 0.25, saturation: 1.04, gain: 1, grain: 0.6 },
  night: { shadows: 0.4, highlights: 0.45, chroma: 0.85, sharpen: 0.3, saturation: 1.08, gain: 1.3, grain: 0.85 }
}

const TILE_Q = 8 // tile size at quarter resolution
const TILE = 32 // the same tile at full resolution
const REFINE = 2
const CLEARLY_BETTER = 0.97 // smaller gains are noise, not a better match

const clamp = (v, lo, hi) => (v < lo ? lo : v > hi ? hi : v)
const luma = (d, i) => (d[i] * 77 + d[i + 1] * 150 + d[i + 2] * 29) >> 8

const TO_LIN = Float32Array.from({ length: 256 }, (_, v) => {
  const c = v / 255
  return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4
})
const FROM_LIN = Uint8ClampedArray.from({ length: 4097 }, (_, v) => {
  const c = v / 4096
  return (c <= 0.0031308 ? c * 12.92 : 1.055 * c ** (1 / 2.4) - 0.055) * 255
})
const fromLin = v => FROM_LIN[clamp((v * 4096) | 0, 0, 4096)]

/** Merges a burst of equally sized frames and finishes the result. One frame is finished on its own. */
export function process(frames, params) {
  const { width, height } = frames[0]
  const same = frames.filter(f => f.width === width && f.height === height)
  const merged = same.length > 1 && width >= TILE * 2 && height >= TILE * 2
    ? merge(same)
    : { width, height, data: new Uint8ClampedArray(frames[0].data) }
  finish(merged, params, same.length > 1 ? measureNoise(same[0], same[1]) : null)
  return merged
}

/** Night brightening: more when the scene is darker. */
export function nightGain(image) {
  let sum = 0
  let n = 0
  for (let i = 0; i < image.data.length; i += 4 * 97) {
    sum += luma(image.data, i)
    n++
  }
  return clamp(1.3 + (90 - sum / n) / 50, 1.3, 2.5)
}

// ---- Noise ----

/**
 * Brightness noise per level (256 values, 8-bit units), from the calmest quarter of tiles at each level.
 * With [other], another frame of the same scene, only what changed between the two counts, so texture doesn't.
 */
export function measureNoise({ width: w, height: h, data }, other = null) {
  const T = 16
  const BINS = 16
  const LAG = 3
  const scale = other ? 1.128 : 1.954 // mean absolute difference of pure noise, in sigmas
  const noise = new Float32Array(256)
  const found = Array.from({ length: BINS }, () => [])
  const stepX = Math.max(T, (w / 96) | 0)
  const stepY = Math.max(T, (h / 72) | 0)
  for (let y = 0; y + T <= h; y += stepY) {
    for (let x = 0; x + T + 2 * LAG <= w; x += stepX) {
      let diff = 0
      let mean = 0
      for (let j = 0; j < T; j++) {
        let k = ((y + j) * w + x) * 4
        for (let i = 0; i < T; i++, k += 4) {
          const a = luma(data, k)
          // Three points, so an even slope (a lit wall) cancels out and isn't taken for noise.
          diff += Math.abs(other ? a - luma(other.data, k) : a - 2 * luma(data, k + LAG * 4) + luma(data, k + LAG * 8))
          mean += a
        }
      }
      mean = (mean / (T * T)) | 0
      if (mean >= 3 && mean <= 250) found[(mean * BINS) >> 8].push(diff / (T * T * scale))
    }
  }
  const bins = found.map(t => (t.length < 6 ? -1 : t.sort((a, b) => a - b)[t.length >> 2]))
  const known = bins.map((v, i) => i).filter(i => bins[i] >= 0)
  if (!known.length) return noise
  const filled = bins.map((v, b) => bins[known.reduce((p, i) => (Math.abs(i - b) < Math.abs(p - b) ? i : p))])
  for (let v = 0; v < 256; v++) {
    const p = clamp(((v + 0.5) * BINS) / 256 - 0.5, 0, BINS - 1)
    const i = p | 0
    noise[v] = filled[i] + (filled[Math.min(BINS - 1, i + 1)] - filled[i]) * (p - i)
  }
  return noise
}

const typical = noise => noise.subarray(24, 161).reduce((a, b) => a + b, 0) / 137

// ---- Alignment ----

function quarterLuma({ width, height, data }) {
  const w = width >> 2
  const h = height >> 2
  const d = new Int32Array(w * h)
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      let s = 0
      for (let j = 0; j < 4; j++) {
        let k = ((y * 4 + j) * width + x * 4) * 4
        for (let i = 0; i < 4; i++, k += 4) s += luma(data, k)
      }
      d[y * w + x] = s >> 4
    }
  }
  return { w, h, d }
}

function half(s) {
  const w = s.w >> 1
  const h = s.h >> 1
  const d = new Int32Array(w * h)
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const k = y * 2 * s.w + x * 2
      d[y * w + x] = (s.d[k] + s.d[k + 1] + s.d[k + s.w] + s.d[k + s.w + 1]) >> 2
    }
  }
  return { w, h, d }
}

function sharpness({ w, h, d }) {
  let sum = 0
  for (let y = 1; y < h - 1; y += 2) {
    for (let x = 1; x < w - 1; x += 2) {
      const k = y * w + x
      sum += Math.abs(d[k + 1] - d[k]) + Math.abs(d[k + w] - d[k])
    }
  }
  return sum
}

function tileSad(r, a, x0, y0, ox, oy, limit) {
  const x1 = Math.min(r.w, x0 + TILE_Q)
  const y1 = Math.min(r.h, y0 + TILE_Q)
  let sum = 0
  for (let y = y0; y < y1; y++) {
    const rRow = y * r.w
    const aRow = clamp(y + oy, 0, a.h - 1) * a.w
    for (let x = x0; x < x1; x++) sum += Math.abs(r.d[rRow + x] - a.d[aRow + clamp(x + ox, 0, a.w - 1)])
    if (sum > limit) return sum
  }
  return sum
}

function pyramid(l) {
  const levels = [l]
  while (levels.length < 4 && levels.at(-1).w >= TILE_Q * 8 && levels.at(-1).h >= TILE_Q * 8) levels.push(half(levels.at(-1)))
  return levels
}

/** Coarse-to-fine tile motion at quarter resolution (HDR+ style: parent tile and its two nearest neighbours). */
function alignTiles(refLevels, altLevels) {
  let prev = null
  for (let l = refLevels.length - 1; l >= 0; l--) {
    const r = refLevels[l]
    const a = altLevels[l]
    const tx = Math.max(1, (r.w / TILE_Q) | 0)
    const ty = Math.max(1, (r.h / TILE_Q) | 0)
    const dx = new Int32Array(tx * ty)
    const dy = new Int32Array(tx * ty)
    const radius = !prev ? 4 : l > 0 ? 2 : 1
    for (let j = 0; j < ty; j++) {
      for (let i = 0; i < tx; i++) {
        const starts = []
        if (!prev) starts.push([0, 0])
        else {
          const pi = Math.min(i >> 1, prev.tx - 1)
          const pj = Math.min(j >> 1, prev.ty - 1)
          for (const [ii, jj] of [[pi, pj], [i % 2 ? pi + 1 : pi - 1, pj], [pi, j % 2 ? pj + 1 : pj - 1]]) {
            if (ii < 0 || jj < 0 || ii >= prev.tx || jj >= prev.ty) continue
            const k = jj * prev.tx + ii
            const s = [prev.dx[k] * 2, prev.dy[k] * 2]
            if (!starts.some(o => o[0] === s[0] && o[1] === s[1])) starts.push(s)
          }
        }
        let bx = 0
        let by = 0
        let best = Infinity
        for (const [cx, cy] of starts) {
          for (let sy = cy - radius; sy <= cy + radius; sy++) {
            for (let sx = cx - radius; sx <= cx + radius; sx++) {
              const s = tileSad(r, a, i * TILE_Q, j * TILE_Q, sx, sy, best)
              if (s < best || (s === best && Math.abs(sx) + Math.abs(sy) < Math.abs(bx) + Math.abs(by))) {
                best = s
                bx = sx
                by = sy
              }
            }
          }
        }
        dx[j * tx + i] = bx
        dy[j * tx + i] = by
      }
    }
    prev = { tx, ty, dx, dy }
  }
  // In dark or plain tiles the best match is mostly chance, so keep a tile's own motion only when clearly better.
  const m = prev
  const gx = m.dx.slice().sort()[m.dx.length >> 1]
  const gy = m.dy.slice().sort()[m.dy.length >> 1]
  for (let j = 0; j < m.ty; j++) {
    for (let i = 0; i < m.tx; i++) {
      const k = j * m.tx + i
      if (m.dx[k] === gx && m.dy[k] === gy) continue
      const own = tileSad(refLevels[0], altLevels[0], i * TILE_Q, j * TILE_Q, m.dx[k], m.dy[k], Infinity)
      const shared = tileSad(refLevels[0], altLevels[0], i * TILE_Q, j * TILE_Q, gx, gy, Infinity)
      if (shared <= own * 1.35 + TILE_Q * TILE_Q) {
        m.dx[k] = gx
        m.dy[k] = gy
      }
    }
  }
  return m
}

function tileError(ref, alt, w, h, x0, y0, x1, y1, ox, oy) {
  let sum = 0
  let count = 0
  for (let y = y0; y < y1; y += 2) {
    const ay = y + oy
    if (ay < 0 || ay >= h) continue
    for (let x = x0; x < x1; x += 2) {
      const ax = x + ox
      if (ax < 0 || ax >= w) continue
      sum += Math.abs(ref[(y * w + x) * 4 + 1] - alt[(ay * w + ax) * 4 + 1])
      count++
    }
  }
  return count < 32 ? Infinity : sum / count
}

// ---- Merge ----

function merge(frames) {
  const { width: w, height: h } = frames[0]
  const quarter = frames.map(quarterLuma)
  let ref = 0
  let sharpest = -1
  quarter.forEach((q, i) => {
    const s = sharpness(q)
    if (s > sharpest) {
      sharpest = s
      ref = i
    }
  })
  const base = frames[ref].data
  const noise = measureNoise(frames[ref])
  const refLevels = pyramid(quarter[ref])

  // Pixels that changed by more than the noise at that brightness (something moved) are left out.
  const ghost = new Uint16Array(65536)
  for (let v = 0; v < 256; v++) {
    const g1 = 3.5 * noise[v] + 4
    const g2 = g1 * 2.5
    for (let d = 0; d < 256; d++) ghost[(v << 8) | d] = d <= g1 ? 256 : d >= g2 ? 0 : (256 * (g2 - d)) / (g2 - g1)
  }

  const n = w * h
  const sum = new Uint32Array(n * 3)
  const weight = new Uint32Array(n).fill(256)
  for (let k = 0; k < n; k++) {
    sum[k * 3] = base[k * 4] << 8
    sum[k * 3 + 1] = base[k * 4 + 1] << 8
    sum[k * 3 + 2] = base[k * 4 + 2] << 8
  }

  frames.forEach((frame, f) => {
    if (f === ref) return
    const alt = frame.data
    const m = alignTiles(refLevels, pyramid(quarter[f]))
    for (let y0 = 0; y0 < h; y0 += TILE) {
      const y1 = Math.min(h, y0 + TILE)
      for (let x0 = 0; x0 < w; x0 += TILE) {
        const x1 = Math.min(w, x0 + TILE)
        const t = Math.min(m.ty - 1, y0 / TILE) * m.tx + Math.min(m.tx - 1, x0 / TILE)
        const cx = m.dx[t] * 4
        const cy = m.dy[t] * 4
        let bx = cx
        let by = cy
        let best = tileError(base, alt, w, h, x0, y0, x1, y1, bx, by)
        for (let round = 0; round < 3; round++) {
          let moved = false
          for (const [sx, sy] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
            const nx = bx + sx
            const ny = by + sy
            if (Math.abs(nx - cx) > REFINE || Math.abs(ny - cy) > REFINE) continue
            const e = tileError(base, alt, w, h, x0, y0, x1, y1, nx, ny)
            if (e < best * CLEARLY_BETTER) {
              best = e
              bx = nx
              by = ny
              moved = true
            }
          }
          if (!moved) break
        }
        let sigma = 0
        let count = 0
        for (let y = y0; y < y1; y += 8) for (let x = x0; x < x1; x += 8, count++) sigma += noise[base[(y * w + x) * 4 + 1]]
        sigma /= count
        const lo = 1.8 * sigma + 3
        const hi = 4.5 * sigma + 10
        const wt = best <= lo ? 256 : best >= hi ? 0 : ((256 * (hi - best)) / (hi - lo)) | 0
        if (!wt) continue
        for (let y = y0; y < y1; y++) {
          const ay = y + by
          if (ay < 0 || ay >= h) continue
          for (let x = x0; x < x1; x++) {
            const ax = x + bx
            if (ax < 0 || ax >= w) continue
            const k = y * w + x
            const q = (ay * w + ax) * 4
            const g = base[k * 4 + 1]
            const wi = (wt * ghost[(g << 8) | Math.abs(alt[q + 1] - g)]) >> 8
            if (!wi) continue
            sum[k * 3] += alt[q] * wi
            sum[k * 3 + 1] += alt[q + 1] * wi
            sum[k * 3 + 2] += alt[q + 2] * wi
            weight[k] += wi
          }
        }
      }
    }
  })

  const data = new Uint8ClampedArray(n * 4)
  for (let k = 0; k < n; k++) {
    data[k * 4] = sum[k * 3] / weight[k]
    data[k * 4 + 1] = sum[k * 3 + 1] / weight[k]
    data[k * 4 + 2] = sum[k * 3 + 2] / weight[k]
    data[k * 4 + 3] = 255
  }
  return { width: w, height: h, data }
}

// ---- Finishing ----

function box(src, w, h, r) {
  const tmp = new Float32Array(w * h)
  const dst = new Float32Array(w * h)
  const inv = 1 / (2 * r + 1)
  for (let y = 0; y < h; y++) {
    const row = y * w
    let sum = 0
    for (let k = -r; k <= r; k++) sum += src[row + clamp(k, 0, w - 1)]
    for (let x = 0; x < w; x++) {
      tmp[row + x] = sum * inv
      sum += src[row + Math.min(w - 1, x + r + 1)] - src[row + Math.max(0, x - r)]
    }
  }
  const col = new Float64Array(w)
  for (let k = -r; k <= r; k++) {
    const row = clamp(k, 0, h - 1) * w
    for (let x = 0; x < w; x++) col[x] += tmp[row + x]
  }
  for (let y = 0; y < h; y++) {
    const add = Math.min(h - 1, y + r + 1) * w
    const sub = Math.max(0, y - r) * w
    for (let x = 0; x < w; x++) {
      dst[y * w + x] = col[x] * inv
      col[x] += tmp[add + x] - tmp[sub + x]
    }
  }
  return dst
}

/** Self-guided filter (He, Sun and Tang) that smooths only where contrast is no larger than the measured noise. */
export function removeGrain(image, strength, limit = null) {
  const { width: w, height: h, data } = image
  const CLEAN = 1.2 // already clean, left alone
  // Texture that fills the picture looks like noise in one photo, but it doesn't change between frames ([limit]).
  const noise = measureNoise(image).map((s, v) => (limit ? Math.min(s, limit[v]) : s))
  if (strength <= 0 || noise.every(s => s < CLEAN)) return
  const n = w * h
  const y1 = new Float32Array(n)
  const y2 = new Float32Array(n)
  for (let k = 0; k < n; k++) {
    y1[k] = luma(data, k * 4)
    y2[k] = y1[k] * y1[k]
  }
  const mean = box(y1, w, h, 3)
  const a = box(y2, w, h, 3)
  for (let k = 0; k < n; k++) {
    const m = mean[k]
    const v = Math.max(0, a[k] - m * m)
    const s = noise[clamp(m | 0, 0, 255)]
    const nv = s < CLEAN ? 0 : 1.6 * s * s
    a[k] = nv === 0 ? 1 : v <= nv ? 0 : (v - nv) / v
    y2[k] = m * (1 - a[k])
  }
  const ma = box(a, w, h, 3)
  const mb = box(y2, w, h, 3)
  for (let k = 0; k < n; k++) {
    const delta = Math.round((ma[k] * y1[k] + mb[k] - y1[k]) * strength)
    if (!delta) continue
    data[k * 4] += delta
    data[k * 4 + 1] += delta
    data[k * 4 + 2] += delta
  }
}

function brighten({ data }, gain) {
  const white = gain * gain
  const norm = 1.18 / (1 + 0.18 / white) // keeps mid-grey in place while highlights are compressed
  for (let i = 0; i < data.length; i += 4) {
    const r = TO_LIN[data[i]] * gain
    const g = TO_LIN[data[i + 1]] * gain
    const b = TO_LIN[data[i + 2]] * gain
    const l = 0.2126 * r + 0.7152 * g + 0.0722 * b
    const s = (norm * (1 + l / white)) / (1 + l)
    data[i] = fromLin(r * s)
    data[i + 1] = fromLin(g * s)
    data[i + 2] = fromLin(b * s)
  }
}

/** Smooth 1/8-size brightness and colour, the base layer for tone and colour noise. */
function lowMaps({ width, height, data }) {
  const w = Math.max(1, width >> 3)
  const h = Math.max(1, height >> 3)
  const y = new Float32Array(w * h)
  const cb = new Float32Array(w * h)
  const cr = new Float32Array(w * h)
  for (let j = 0; j < h; j++) {
    for (let i = 0; i < w; i++) {
      let r = 0
      let g = 0
      let b = 0
      let c = 0
      for (let v = j * 8; v < Math.min(height, j * 8 + 8); v++) {
        for (let u = i * 8; u < Math.min(width, i * 8 + 8); u++, c++) {
          const k = (v * width + u) * 4
          r += data[k]
          g += data[k + 1]
          b += data[k + 2]
        }
      }
      const l = (0.299 * r + 0.587 * g + 0.114 * b) / c
      y[j * w + i] = l
      cb[j * w + i] = (b / c - l) * 0.564
      cr[j * w + i] = (r / c - l) * 0.713
    }
  }
  const smooth = (s, r) => box(box(s, w, h, r), w, h, r)
  return { w, h, y: smooth(y, Math.max(2, (Math.min(w, h) / 40) | 0)), cb: smooth(cb, 2), cr: smooth(cr, 2) }
}

function finish(image, p, limit) {
  const { width: w, height: h, data } = image
  const sigma = typical(measureNoise(image))
  // Grain goes first: the steps below lift dark areas and would lift their noise with them.
  removeGrain(image, p.grain, limit)
  if (p.gain !== 1) brighten(image, p.gain)

  const low = lowMaps(image)
  const chromaT = 8 + 2.5 * sigma
  const gains = Float32Array.from({ length: 257 }, (_, v) => {
    const u = clamp(v / 256, 0.02, 1)
    const k = Math.max(0, (u - 0.6) / 0.4)
    return clamp((1 + p.shadows * 1.6 * (1 - u) ** 3) * (1 - p.highlights * 0.22 * k * k), 0.6, 2.4)
  })
  for (let y = 0; y < h; y++) {
    const fy = clamp(((y + 0.5) * low.h) / h - 0.5, 0, low.h - 1)
    const ya = fy | 0
    const yb = Math.min(low.h - 1, ya + 1)
    const wy = fy - ya
    for (let x = 0; x < w; x++) {
      const fx = clamp(((x + 0.5) * low.w) / w - 0.5, 0, low.w - 1)
      const xa = fx | 0
      const xb = Math.min(low.w - 1, xa + 1)
      const wx = fx - xa
      const a = ya * low.w + xa
      const b = ya * low.w + xb
      const c = yb * low.w + xa
      const d = yb * low.w + xb
      const w00 = (1 - wx) * (1 - wy)
      const w01 = wx * (1 - wy)
      const w10 = (1 - wx) * wy
      const w11 = wx * wy
      const baseY = clamp(low.y[a] * w00 + low.y[b] * w01 + low.y[c] * w10 + low.y[d] * w11, 0, 255.99)
      const lowCb = low.cb[a] * w00 + low.cb[b] * w01 + low.cb[c] * w10 + low.cb[d] * w11
      const lowCr = low.cr[a] * w00 + low.cr[b] * w01 + low.cr[c] * w10 + low.cr[d] * w11
      const i = (y * w + x) * 4
      const l = 0.299 * data[i] + 0.587 * data[i + 1] + 0.114 * data[i + 2]
      let cb = (data[i + 2] - l) * 0.564
      let cr = (data[i] - l) * 0.713
      // Small differences from the smooth colour are noise; big ones are edges.
      const mag = Math.abs(cb - lowCb) + Math.abs(cr - lowCr)
      if (mag < chromaT) {
        const k = p.chroma * (1 - mag / chromaT)
        cb += (lowCb - cb) * k
        cr += (lowCr - cr) * k
      }
      const g = gains[baseY | 0] + (gains[(baseY | 0) + 1] - gains[baseY | 0]) * (baseY % 1)
      const cs = p.saturation * Math.sqrt(g)
      cb *= cs
      cr *= cs
      data[i] = l * g + 1.403 * cr
      data[i + 1] = l * g - 0.344 * cb - 0.714 * cr
      data[i + 2] = l * g + 1.773 * cb
    }
  }
  sharpen(image, p.sharpen)
}

/** Unsharp mask that ignores changes no larger than the remaining noise. */
function sharpen(image, amount) {
  const { width: w, height: h, data } = image
  const limit = measureNoise(image).map(s => clamp(4.5 * s + 4, 4, 80))
  const y = new Int16Array(w * h)
  for (let k = 0; k < y.length; k++) y[k] = luma(data, k * 4)
  for (let j = 0; j < h; j++) {
    for (let x = 0; x < w; x++) {
      const k = j * w + x
      const lap = 4 * y[k] - y[j ? k - w : k] - y[j < h - 1 ? k + w : k] - y[x ? k - 1 : k] - y[x < w - 1 ? k + 1 : k]
      if (Math.abs(lap) < limit[y[k]]) continue
      const delta = (lap * amount) / 4
      data[k * 4] += delta
      data[k * 4 + 1] += delta
      data[k * 4 + 2] += delta
    }
  }
}
