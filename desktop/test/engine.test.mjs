import test from 'node:test'
import assert from 'node:assert/strict'
import { measureNoise, nightGain, process, removeGrain, TUNING } from '../renderer/engine.js'

let seed = 1
const rand = () => ((seed = (seed * 48271) % 2147483647) / 2147483647)
const gauss = () => Math.sqrt(-2 * Math.log(rand())) * Math.cos(2 * Math.PI * rand())

/** Paints fn(x, y) in grey with optional noise. */
function paint(width, height, fn, noise = 0) {
  const data = new Uint8ClampedArray(width * height * 4)
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      const v = fn(x, y) + (noise ? gauss() * noise : 0)
      const k = (y * width + x) * 4
      data[k] = data[k + 1] = data[k + 2] = v
      data[k + 3] = 255
    }
  }
  return { width, height, data }
}

function stats({ width, data }, x0, y0, x1, y1) {
  let s = 0
  let q = 0
  let n = 0
  for (let y = y0; y < y1; y++) for (let x = x0; x < x1; x++, n++) {
    const v = data[(y * width + x) * 4 + 1]
    s += v
    q += v * v
  }
  return { mean: s / n, sd: Math.sqrt(Math.max(0, q / n - (s / n) ** 2)) }
}

// Dark wall on the left, bright one on the right, hard edge at x = 160.
const scene = x => (x < 160 ? 40 : 170)

test('measures noise and is not fooled by an even slope', () => {
  const noisy = measureNoise(paint(320, 240, scene, 8))
  assert.ok(Math.abs(noisy[40] - 8) < 2, `dark ${noisy[40]}`)
  assert.ok(measureNoise(paint(320, 240, x => 20 + x * 0.6)).every(s => s < 1.2))
})

test('merging a night burst removes grain, brightens and keeps the edge', () => {
  const burst = Array.from({ length: 8 }, () => paint(320, 240, scene, 8))
  const out = process(burst, { ...TUNING.night, gain: nightGain(burst[0]) })
  const dark = stats(out, 16, 16, 140, 224)
  assert.ok(dark.mean > 50, `mean ${dark.mean}`)
  assert.ok(dark.sd / dark.mean < 0.4 * (8 / 40), `relative noise ${dark.sd / dark.mean}`)
  const edge = stats(out, 164, 16, 168, 224).mean - stats(out, 152, 16, 156, 224).mean
  assert.ok(edge > 70, `edge ${edge}`)
})

test('follows a camera that moved between frames', () => {
  const texture = (x, y) => 110 + 50 * Math.sin(x / 5) * Math.cos(y / 7) + 30 * Math.sin((x + y) / 11)
  const out = process([0, 3, -6].map(d => paint(320, 240, (x, y) => texture(x + d, y - d), 4)), { ...TUNING.photo, sharpen: 0, shadows: 0, highlights: 0 })
  // Whichever frame became the reference, detail must survive at full strength.
  const contrast = stats(out, 32, 32, 288, 208).sd
  const original = stats(paint(320, 240, texture), 32, 32, 288, 208).sd
  assert.ok(contrast > original * 0.9, `${contrast} of ${original}`)
})

test('something that moved leaves no ghost', () => {
  const box = at => paint(320, 240, (x, y) => (x >= at && x < at + 40 && y >= 100 && y < 140 ? 220 : 60), 3)
  const out = process([box(40), box(140), box(240)], { ...TUNING.photo, sharpen: 0, shadows: 0, highlights: 0 })
  const spots = [40, 140, 240].map(x => stats(out, x + 8, 108, x + 32, 132).mean)
  assert.equal(spots.filter(m => m > 200).length, 1, spots.join())
  assert.equal(spots.filter(m => m < 70).length, 2, spots.join())
})

test('a clean photo passes the grain filter unchanged', () => {
  const image = paint(320, 240, x => 40 + x / 2)
  const before = Buffer.from(image.data)
  removeGrain(image, 0.85)
  assert.ok(before.equals(Buffer.from(image.data)))
})

test('texture that fills the whole picture is not smoothed away', () => {
  for (const fn of [(x, y) => (((x >> 3) + (y >> 3)) % 2 ? 90 : 160), (x, y) => 100 + 6 * Math.sin(x * 1.3) * Math.sin(y * 1.1)]) {
    const burst = () => [paint(320, 240, fn), paint(320, 240, fn), paint(320, 240, fn)]
    const [on, off] = [0.85, 0].map(grain => process(burst(), { ...TUNING.night, grain }))
    assert.ok(Buffer.from(on.data).equals(Buffer.from(off.data)))
  }
})

test('handles odd sizes, one frame and frames of different sizes', () => {
  assert.equal(process([paint(37, 21, scene, 5)], TUNING.photo).data.length, 37 * 21 * 4)
  assert.equal(process([paint(323, 241, scene, 5), paint(323, 241, scene, 5)], TUNING.photo).width, 323)
  assert.equal(process([paint(320, 240, scene, 5), paint(160, 120, scene, 5)], TUNING.photo).width, 320)
})

test('finishes a 1080p night burst in reasonable time', () => {
  const burst = Array.from({ length: 12 }, () => paint(1920, 1080, x => 30 + (x % 200) / 4))
  const start = performance.now()
  process(burst, TUNING.night)
  const ms = performance.now() - start
  console.log(`1080p, 12 frames: ${Math.round(ms)} ms`)
  assert.ok(ms < 20000, `${ms} ms`)
})
