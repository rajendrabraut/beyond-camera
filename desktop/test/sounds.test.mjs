import assert from 'node:assert/strict'
import test from 'node:test'
import { SOUNDS } from '../renderer/sounds.js'

const RATE = 48000
const crossings = samples => samples.reduce((n, v, i) => n + (i > 0 && v > 0 !== samples[i - 1] > 0), 0)

test('every sound is audible, never clips and ends quietly', () => {
  for (const [name, make] of Object.entries(SOUNDS)) {
    const samples = make(RATE)
    const peak = samples.reduce((m, v) => Math.max(m, Math.abs(v)), 0)
    assert.ok(peak > 0.2 && peak <= 1, `${name}: peak ${peak}`)
    assert.ok(samples.slice(-48).every(v => Math.abs(v) < 0.01), `${name} is cut off`)
  }
})

test('recording starts on a rising sound and stops on a falling one', () => {
  const rises = samples => crossings(samples.slice(samples.length / 2)) > crossings(samples.slice(0, samples.length / 2))
  assert.equal(rises(SOUNDS.start(RATE)), true)
  assert.equal(rises(SOUNDS.stop(RATE)), false)
})
