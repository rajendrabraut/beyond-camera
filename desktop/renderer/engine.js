// Loads the Rust image engine (engine/, built into engine.wasm by `npm run engine`).
// Images are { width, height, data } with RGBA bytes, like ImageData.

export const TUNING = {
  photo: { shadows: 0.22, highlights: 0.3, chroma: 0.45, sharpen: 0.25, saturation: 1.04, gain: 1, grain: 0.6 },
  night: { shadows: 0.4, highlights: 0.45, chroma: 0.85, sharpen: 0.3, saturation: 1.08, gain: 1.3, grain: 0.85 },
  hdr: { shadows: 0.48, highlights: 0.62, chroma: 0.5, sharpen: 0.3, saturation: 1.08, gain: 1, grain: 0.6 }
}

/**
 * Returns process(frames, params, exposures): merges a burst of equally sized frames and finishes the picture.
 * With `exposures` the frames were taken at different exposures, the normal one first.
 */
export async function loadEngine(wasm) {
  const { instance: { exports: engine } } = await WebAssembly.instantiate(wasm)
  const process = (frames, p, exposures = false) => {
    const { width, height } = frames[0]
    const same = frames.filter(f => f.width === width && f.height === height)
    const size = width * height * 4
    const input = engine.reserve(size * same.length)
    same.forEach((f, i) => new Uint8Array(engine.memory.buffer, input + i * size, size).set(f.data))
    const result = engine.run(input, width, height, same.length, exposures, false,
      p.shadows, p.highlights, p.chroma, p.sharpen, p.saturation, p.gain, p.grain)
    engine.release(input, size * same.length)
    const [at, w, h] = new Uint32Array(engine.memory.buffer, result, 3)
    const data = new Uint8ClampedArray(engine.memory.buffer, at, w * h * 4).slice()
    engine.release(at, w * h * 4)
    return { width: w, height: h, data }
  }
  process.memory = () => engine.memory.buffer.byteLength
  return process
}

/** Night brightening: more when the scene is darker. */
export function nightGain({ data }) {
  let sum = 0
  let n = 0
  for (let i = 0; i < data.length; i += 4 * 97) {
    sum += (data[i] * 77 + data[i + 1] * 150 + data[i + 2] * 29) >> 8
    n++
  }
  return Math.min(2.5, Math.max(1.3, 1.3 + (90 - sum / n) / 50))
}
