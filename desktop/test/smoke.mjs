// Drives the real app with Chromium's simulated webcam: node test/smoke.mjs [path to the installed app]
// Without a path it runs the source tree. Uses the DevTools protocol, so the app needs no test code.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdtempSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'

const PORT = 9339
const work = mkdtempSync(join(tmpdir(), 'beyond-smoke-'))
const saved = join(work, 'saved')
const target = process.argv[2]
const command = target ?? createRequire(import.meta.url)('electron')
const child = spawn(command, [
  ...(target ? [] : [resolve(import.meta.dirname, '..')]),
  `--save-dir=${saved}`, `--user-data-dir=${join(work, 'profile')}`, `--remote-debugging-port=${PORT}`,
  '--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream'
], { stdio: 'inherit' })
let exited = null
child.on('exit', code => { exited = code ?? 'signal' })

async function until(what, check, seconds = 30) {
  for (const end = Date.now() + seconds * 1000; Date.now() < end; await sleep(200)) {
    if (exited !== null) throw new Error(`The app closed (${exited}) while waiting for: ${what}`)
    const value = await check()
    if (value) return value
  }
  throw new Error(`Timed out waiting for: ${what}`)
}

try {
  const page = await until('the window', async () => {
    const pages = await fetch(`http://127.0.0.1:${PORT}/json`).then(r => r.json(), () => [])
    return pages.find(p => p.url.startsWith('app://'))
  }, 60)
  const socket = new WebSocket(page.webSocketDebuggerUrl)
  await new Promise((done, fail) => { socket.onopen = done; socket.onerror = fail })
  const replies = new Map()
  const errors = []
  let id = 0
  socket.onmessage = ({ data }) => {
    const message = JSON.parse(data)
    if (message.id) replies.get(message.id)(message)
    else if (message.method === 'Runtime.exceptionThrown') errors.push(message.params.exceptionDetails.exception?.description)
  }
  const send = (method, params = {}) => new Promise(done => {
    replies.set(++id, done)
    socket.send(JSON.stringify({ id, method, params }))
  })
  const js = async expression => {
    const { result } = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true, userGesture: true })
    if (result.exceptionDetails) throw new Error(result.exceptionDetails.exception?.description ?? result.exceptionDetails.text)
    return result.result.value
  }
  const files = kind => { try { return readdirSync(saved).filter(f => f.endsWith(kind)) } catch { return [] } }
  const ready = () => js("document.getElementById('shutter')?.disabled === false")
  const press = () => js("document.getElementById('shutter').click()")
  const mode = name => js(`document.querySelector('[data-mode=${name}]').click()`)
  const note = () => js("document.getElementById('note').textContent")
  await send('Runtime.enable')

  await until('the camera', ready)
  // Someone typing or clicking while the window is in front must not take extra photos.
  await js("for (const type of ['keydown', 'click']) addEventListener(type, event => event.isTrusted && event.stopImmediatePropagation(), true)")
  console.log('camera:', await js("document.getElementById('size').textContent"))
  assert.equal(await js("fetch('https://example.com/').then(() => 'online', () => 'blocked')"), 'blocked')
  assert.equal(await js('typeof require + typeof process'), 'undefinedundefined')

  await js("window.played = 0; const start = AudioBufferSourceNode.prototype.start; AudioBufferSourceNode.prototype.start = function () { played++; return start.call(this) }")
  for (const [index, name] of ['photo', 'night'].entries()) {
    await mode(name)
    await until('the shutter', ready)
    const start = Date.now()
    await press()
    await until(`${name} to be saved`, async () => /^Saved/.test(await note()) && files('.jpg').length > index, 60)
    console.log(`${name}: ${Date.now() - start} ms`)
  }
  for (const file of files('.jpg')) {
    const jpeg = readFileSync(join(saved, file))
    assert.match(file, /^BYND_IMG_\d{16}\.jpg$/)
    assert.ok(jpeg[0] === 0xff && jpeg[1] === 0xd8 && jpeg.length > 5000, `${file}: ${jpeg.length} bytes`)
  }

  await mode('video')
  await until('the shutter', ready)
  await press()
  await until('recording', () => js("document.body.classList.contains('recording')"))
  await sleep(200) // stopping almost at once must still give a real video
  await press()
  await until('the video to be saved', async () => /^Saved BYND_VID/.test(await note()))
  const [clip] = readdirSync(saved).filter(f => f.startsWith('BYND_VID'))
  console.log('video:', clip, statSync(join(saved, clip)).size, 'bytes')
  assert.ok(statSync(join(saved, clip)).size > 20000)

  assert.equal(await js('played'), 4, 'sounds: photo, night, recording start and stop')
  await js("document.getElementById('sound').click()")
  assert.equal(await js("document.getElementById('sound').ariaPressed"), 'false')

  const shot = await send('Page.captureScreenshot', { format: 'png' })
  writeFileSync(join(work, 'window.png'), Buffer.from(shot.result.data, 'base64'))
  assert.deepEqual(errors, [])
  console.log('PASS', work)
} catch (error) {
  console.error('FAIL', error.message)
  process.exitCode = 1
} finally {
  child.kill()
  setTimeout(() => process.exit(), 1500)
}
