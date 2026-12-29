import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadEngine, nightGain, TUNING } from '../renderer/engine.js'

// The engine itself is tested in engine/tests; this checks the WebAssembly build and the way into it.
const process = await loadEngine(readFileSync(new URL('../renderer/engine.wasm', import.meta.url)))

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

test('exposures bring back what the normal one blew out', () => {
  // Stripes in glaring light on the right, seen at normal, a quarter and four times the exposure.
  const light = x => (x < 160 ? 0.02 : 3) * ((x >> 3) % 2 ? 1 : 0.6)
  const shot = factor => paint(320, 240, x => 255 * Math.min(1, light(x) * factor) ** (1 / 2.2), 1)
  const frames = [shot(1), shot(1 / 4), shot(4)]
  assert.ok(stats(frames[0], 176, 16, 304, 224).sd < 3)
  assert.ok(stats(process(frames, TUNING.hdr, true), 176, 16, 304, 224).sd > 10)
})

test('memory is given back after each photo', () => {
  const burst = Array.from({ length: 4 }, () => paint(640, 480, scene, 5))
  process(burst, TUNING.photo)
  const before = process.memory()
  for (let i = 0; i < 5; i++) process(burst, TUNING.photo)
  assert.equal(process.memory(), before)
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
