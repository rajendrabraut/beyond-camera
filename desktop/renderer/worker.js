import { nightGain, process, TUNING } from './engine.js'

onmessage = async ({ data: { id, night, frames } }) => {
  try {
    const params = night ? { ...TUNING.night, gain: nightGain(frames[0]) } : TUNING.photo
    const { width, height, data } = process(frames, params)
    const canvas = new OffscreenCanvas(width, height)
    canvas.getContext('2d').putImageData(new ImageData(data, width, height), 0, 0)
    const jpeg = await (await canvas.convertToBlob({ type: 'image/jpeg', quality: 0.95 })).arrayBuffer()
    postMessage({ id, jpeg }, [jpeg])
  } catch (error) {
    postMessage({ id, error: String(error) })
  }
}
