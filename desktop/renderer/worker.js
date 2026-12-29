import { loadEngine, nightGain, TUNING } from './engine.js'

const load = () => fetch('/engine.wasm').then(r => r.arrayBuffer()).then(loadEngine)
let engine = load()

onmessage = async ({ data: { id, look, exposures, frames } }) => {
  try {
    const process = await engine
    const params = look === 'night' ? { ...TUNING.night, gain: nightGain(frames[0]) } : TUNING[look]
    const { width, height, data } = params ? process(frames, params, exposures) : frames[0] // Pro keeps the camera's own picture
    const canvas = new OffscreenCanvas(width, height)
    canvas.getContext('2d').putImageData(new ImageData(data, width, height), 0, 0)
    const jpeg = await (await canvas.convertToBlob({ type: 'image/jpeg', quality: 0.95 })).arrayBuffer()
    postMessage({ id, jpeg }, [jpeg])
  } catch (error) {
    engine = load() // a failed run leaves its memory in use
    postMessage({ id, error: String(error) })
  }
}
