/** Camera sounds, generated here so the app needs no sound files. Each returns mono samples from -1 to 1. */

const build = (seconds, rate, wave) => Float32Array.from({ length: Math.round(seconds * rate) }, (_, i) => wave(i / rate))

/** One mechanical tap: a burst of noise with a low knock under it, dying away within [decay] seconds. */
const tap = (t, decay) => (t < 0 ? 0 : Math.exp(-t / decay) * (0.45 * (Math.random() * 2 - 1) + 0.35 * Math.sin(2 * Math.PI * 190 * t)))

/** A soft note that starts at [from] and lasts 0.11 s, faded in and out so it doesn't crackle. */
const beep = (t, from, hertz) => {
  const p = (t - from) / 0.11
  return p <= 0 || p >= 1 ? 0 : 0.4 * Math.sin(Math.PI * p) * Math.sin(2 * Math.PI * hertz * (t - from))
}

export const SOUNDS = {
  photo: rate => build(0.16, rate, t => tap(t, 0.007) + tap(t - 0.07, 0.011)),
  start: rate => build(0.24, rate, t => beep(t, 0, 660) + beep(t, 0.12, 990)),
  stop: rate => build(0.24, rate, t => beep(t, 0, 990) + beep(t, 0.12, 660))
}
