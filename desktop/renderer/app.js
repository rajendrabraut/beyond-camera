import { SOUNDS } from './sounds.js'
import { FPS, webmHeader, webmPicture } from './webm.js'

const $ = id => document.getElementById(id)
const video = $('preview')
const FRAMES = { pro: 1, photo: 4, hdr: 4, night: 12 }
const isVideo = () => ['video', 'timelapse', 'dual'].includes(mode)
const MAX_BURST = 50e6 // pixels in one burst (200 MB); 4K cameras get fewer Night frames
const MAX_PENDING = 2 // photos still being finished; each holds a burst of full-size frames

let mode = 'photo'
let stream = null
let second = null // the other camera in Dual
let opening = 0
let defaults = {} // the camera's settings before Pro changed them
let busy = false
let pending = 0
let timer = 0
let countdown = null
let recorder = null
let stopVideo = null
let lastKind = 'pictures'

// ---- Camera ----

const PROBLEMS = {
  NotAllowedError: 'Camera access is blocked. Allow desktop apps to use the camera in your system’s privacy settings.',
  NotFoundError: 'No camera found. Plug in a webcam.',
  NotReadableError: 'The camera is in use by another app. Close that app and try again.'
}

async function openCamera(deviceId = $('camera').value) {
  const turn = ++opening
  stop()
  refresh()
  try {
    const next = await navigator.mediaDevices.getUserMedia({
      video: { deviceId: deviceId ? { ideal: deviceId } : undefined, width: { ideal: 3840 }, height: { ideal: 2160 }, frameRate: { ideal: 30 } }
    })
    if (turn !== opening) return next.getTracks().forEach(t => t.stop())
    stream = next
    const track = stream.getVideoTracks()[0]
    track.onended = () => { if (stream === next) openCamera() }
    video.srcObject = stream
    await video.play()
    const { exposureCompensation, brightness, contrast, saturation, sharpness } = track.getSettings()
    defaults = Object.fromEntries(Object.entries({ exposureCompensation, brightness, contrast, saturation, sharpness }).filter(([, v]) => v !== undefined))
    $('problem').hidden = true
    $('size').textContent = `${video.videoWidth} × ${video.videoHeight}`
    await listCameras(track.getSettings().deviceId)
    showPro()
    if (mode === 'dual') await openSecond()
  } catch (error) {
    if (turn !== opening) return
    stop()
    $('size').textContent = ''
    $('problem').firstElementChild.textContent = PROBLEMS[error.name] ?? `The camera didn’t start (${error.name}).`
    $('problem').hidden = false
  }
  refresh()
}

/** Dual: opens the first camera that isn't the main one. */
async function openSecond() {
  closeSecond()
  const other = [...$('camera').options].find(o => !o.selected)
  try {
    if (!other) throw new Error('Connect a second camera')
    const next = await navigator.mediaDevices.getUserMedia({ video: { deviceId: { exact: other.value }, width: { ideal: 1280 }, height: { ideal: 720 } } })
    if (mode !== 'dual' || !stream || second) return next.getTracks().forEach(t => t.stop())
    second = next
    $('inset').srcObject = second
    await $('inset').play()
  } catch (error) {
    closeSecond()
    note(`Couldn’t open the second camera. ${PROBLEMS[error.name] ?? reason(error)}`)
  }
  refresh()
}

function closeSecond() {
  second?.getTracks().forEach(t => t.stop())
  second = null
  $('inset').srcObject = null
}

function stop() {
  closeSecond()
  stream?.getTracks().forEach(t => t.stop())
  stream = null
  video.srcObject = null
}

async function listCameras(current) {
  const cameras = (await navigator.mediaDevices.enumerateDevices()).filter(d => d.kind === 'videoinput')
  $('camera').replaceChildren(...cameras.map((c, i) => new Option(c.label.replace(/ \([0-9a-f]{4}:[0-9a-f]{4}\)$/, '') || `Camera ${i + 1}`, c.deviceId, false, c.deviceId === current)))
}

// ---- Pro and HDR: the camera's own controls ----

// Name, what must be set to manual for it to work, and how to show a value.
const CONTROLS = {
  exposureTime: ['Shutter', 'exposureMode', v => (v < 5000 ? `1/${Math.round(10000 / v)} s` : `${(v / 10000).toFixed(1)} s`)], // unit: 100 µs
  exposureCompensation: ['Exposure', null, v => `${v > 0 ? '+' : ''}${v.toFixed(1)}`],
  iso: ['ISO', 'exposureMode', Math.round],
  colorTemperature: ['White balance', 'whiteBalanceMode', v => `${Math.round(v)} K`],
  focusDistance: ['Focus', 'focusMode', v => v.toFixed(2)],
  brightness: ['Brightness', null, Math.round],
  contrast: ['Contrast', null, Math.round],
  saturation: ['Saturation', null, Math.round],
  sharpness: ['Sharpness', null, Math.round]
}

const setCamera = settings => stream.getVideoTracks()[0].applyConstraints({ advanced: [settings] })
const automatic = capabilities => Object.fromEntries(['exposureMode', 'whiteBalanceMode', 'focusMode']
  .filter(m => capabilities[m]?.includes('continuous')).map(m => [m, 'continuous']))

/** Fills the Pro panel with the controls this camera really has. */
function showPro() {
  const track = stream?.getVideoTracks()[0]
  const can = track?.getCapabilities() ?? {}
  const now = track?.getSettings() ?? {}
  const rows = Object.entries(CONTROLS).filter(([key, [, manual]]) => can[key]?.max > can[key]?.min && (!manual || can[manual]?.includes('manual')))
  $('pro').replaceChildren(...rows.flatMap(([key, [name, manual, show]]) => {
    const label = Object.assign(document.createElement('label'), { textContent: name, htmlFor: `pro-${key}` })
    const slider = Object.assign(document.createElement('input'), { type: 'range', id: `pro-${key}`, min: can[key].min, max: can[key].max, step: can[key].step || 'any' })
    const value = document.createElement('output')
    slider.value = now[key] ?? can[key].min
    value.textContent = show(+slider.value)
    slider.oninput = () => {
      value.textContent = show(+slider.value)
      setCamera({ ...(manual && { [manual]: 'manual' }), [key]: +slider.value }).catch(() => note(`The camera refused this ${name.toLowerCase()} value`))
    }
    return [label, slider, value]
  }))
  if (rows.length) {
    const reset = Object.assign(document.createElement('button'), { type: 'button', textContent: 'Automatic' })
    reset.onclick = () => resetCamera().then(showPro)
    $('pro').append(reset)
  } else {
    $('pro').append(Object.assign(document.createElement('p'), { textContent: 'This camera has no manual controls.' }))
  }
}

async function resetCamera() {
  const track = stream?.getVideoTracks()[0]
  if (track) await track.applyConstraints({ advanced: [{ ...defaults, ...automatic(track.getCapabilities()) }] }).catch(() => {})
}

/** Takes a normal, a darker and a brighter frame, or returns null when the camera's exposure can't be set. */
async function grabExposures() {
  const track = stream.getVideoTracks()[0]
  const can = track.getCapabilities()
  const { exposureTime: normal } = track.getSettings()
  if (!normal || !can.exposureTime || !can.exposureMode?.includes('manual')) return null
  const frames = await grab(1)
  try {
    for (const factor of [1 / 4, 4]) {
      const exposureTime = Math.min(can.exposureTime.max, Math.max(can.exposureTime.min, normal * factor))
      await setCamera({ exposureMode: 'manual', exposureTime })
      await new Promise(done => setTimeout(done, 400)) // webcams take several frames to follow
      frames.push(...await grab(1))
    }
    return frames
  } catch {
    return null
  } finally {
    await setCamera(can.exposureMode.includes('continuous') ? { exposureMode: 'continuous' } : { exposureMode: 'manual', exposureTime: normal }).catch(() => {})
  }
}

// ---- Sounds ----

/** Plays a camera sound unless sounds are off; resolves when it's over. */
async function play(name) {
  if ($('sound').ariaPressed !== 'true') return
  try {
    // Closed after each sound: an open audio output keeps the computer from sleeping.
    const audio = new AudioContext()
    const samples = SOUNDS[name](audio.sampleRate)
    const buffer = audio.createBuffer(1, samples.length, audio.sampleRate)
    buffer.copyToChannel(samples, 0)
    const source = audio.createBufferSource()
    source.buffer = buffer
    source.connect(audio.destination)
    source.start()
    setTimeout(() => audio.close(), buffer.duration * 1000 + 1000)
    await new Promise(done => setTimeout(done, (buffer.duration + audio.baseLatency) * 1000 + 100))
  } catch {} // a sound must never stop a photo or video
}

// ---- Photos ----

const worker = new Worker('/worker.js', { type: 'module' })
const jobs = new Map()
let nextJob = 0
worker.onmessage = ({ data }) => {
  const job = jobs.get(data.id)
  jobs.delete(data.id)
  data.error ? job.reject(new Error(data.error)) : job.resolve(data.jpeg)
}
worker.onerror = () => {
  jobs.forEach(job => job.reject(new Error('Processing failed')))
  jobs.clear()
}

const nextFrame = () => new Promise((resolve, reject) => {
  const late = setTimeout(() => reject(new Error('The camera stopped sending pictures')), 3000)
  video.requestVideoFrameCallback(() => {
    clearTimeout(late)
    resolve()
  })
})

/** Copies the next [count] different camera frames at full size. */
async function grab(count) {
  const { videoWidth: width, videoHeight: height } = video
  const context = new OffscreenCanvas(width, height).getContext('2d', { willReadFrequently: true })
  const frames = []
  while (frames.length < count) {
    await nextFrame()
    context.drawImage(video, 0, 0)
    frames.push({ width, height, data: context.getImageData(0, 0, width, height).data })
  }
  return frames
}

async function takePhoto() {
  const night = mode === 'night'
  const look = mode
  let grabbing = busy = true
  pending++
  refresh()
  try {
    if (night || look === 'hdr') note('Hold still')
    const bracket = look === 'hdr' ? await grabExposures() : null
    const frames = bracket ?? await grab(look === 'pro' ? 1 : Math.min(FRAMES[mode], Math.max(4, Math.floor(MAX_BURST / (video.videoWidth * video.videoHeight)))))
    play('photo')
    $('flash').className = ''
    void $('flash').offsetWidth // restarts the animation
    $('flash').className = 'on'
    grabbing = busy = false
    note(night || look === 'hdr' ? 'Finishing the photo' : '')
    refresh()
    const id = nextJob++
    const jpeg = await new Promise((resolve, reject) => {
      jobs.set(id, { resolve, reject })
      worker.postMessage({ id, look, exposures: bracket !== null, frames }, frames.map(f => f.data.buffer))
    })
    const name = await beyond.savePhoto(jpeg)
    showLast('pictures', new Blob([jpeg], { type: 'image/jpeg' }))
    note(`Saved ${name}`)
  } catch (error) {
    note(`Couldn’t save the photo. ${reason(error)}`)
  } finally {
    if (grabbing) busy = false // otherwise it may belong to a newer photo or video
    pending--
    refresh()
  }
}

// ---- Video ----

const STARTED = 500 // bytes; the recorder writes its full header once the first picture is encoded

const FORMATS = ['video/mp4;codecs=avc1.640028,mp4a.40.2', 'video/mp4;codecs=avc1.640028,opus', 'video/webm;codecs=vp9,opus', 'video/webm;codecs=vp8,opus']

async function startVideo() {
  busy = true
  refresh()
  let mic = null
  try {
    await play('start') // first, so the microphone doesn't record it
    mic = await navigator.mediaDevices.getUserMedia({ audio: true }).catch(() => null)
    const pictures = mode === 'dual' ? compose() : null
    const tracks = [...(pictures?.stream ?? stream).getVideoTracks(), ...(mic?.getAudioTracks() ?? [])]
    const mimeType = FORMATS.find(f => MediaRecorder.isTypeSupported(f))
    const current = new MediaRecorder(new MediaStream(tracks), { mimeType, videoBitsPerSecond: 10_000_000 })
    await beyond.startVideo(current.mimeType.includes('mp4') ? 'mp4' : 'webm')
    let writes = Promise.resolve()
    let failure = null
    let size = 0
    current.ondataavailable = ({ data }) => {
      if (!data.size) return
      size += data.size
      writes = writes.then(async () => beyond.videoData(await data.arrayBuffer())).catch(error => {
        failure ??= error
        if (current.state !== 'inactive') current.stop()
      })
    }
    current.onstop = async () => {
      play('stop')
      mic?.getTracks().forEach(t => t.stop())
      pictures?.stop()
      clearInterval(clock)
      $('clock').textContent = ''
      busy = true
      recorder = null
      refresh()
      try {
        await writes
        const name = await beyond.endVideo()
        showLast('videos')
        note(failure ? `Recording stopped early. ${reason(failure)}` : name ? `Saved ${name}` : 'The camera sent no video. Try again.')
      } catch (error) {
        note(`Couldn’t save the video. ${reason(error)}`)
      }
      busy = false
      refresh()
    }
    current.start(1000)
    recorder = current
    stopVideo = async () => {
      busy = true
      refresh()
      note('Finishing the video')
      // The first picture can take a few seconds to encode; stopping before it would leave an empty video.
      for (const end = Date.now() + 8000; size < STARTED && Date.now() < end && current.state !== 'inactive';) {
        await new Promise(done => setTimeout(done, 100))
      }
      if (current.state !== 'inactive') current.stop()
    }
    note(mic ? '' : 'No microphone, recording without sound')
    const began = Date.now()
    const tick = () => {
      const s = ((Date.now() - began) / 1000) | 0
      $('clock').textContent = `${String((s / 60) | 0).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`
    }
    const clock = setInterval(tick, 500)
    tick()
  } catch (error) {
    mic?.getTracks().forEach(t => t.stop())
    await beyond.endVideo().catch(() => {})
    note(`Couldn’t start recording. ${reason(error)}`)
  }
  busy = false
  refresh()
}

/** Dual: the main camera with the second one in the corner, as one stream of pictures. */
function compose() {
  const canvas = document.createElement('canvas')
  canvas.width = video.videoWidth
  canvas.height = video.videoHeight
  const context = canvas.getContext('2d', { alpha: false })
  const inset = $('inset')
  const draw = () => {
    context.drawImage(video, 0, 0)
    if (!inset.videoWidth) return
    const w = canvas.width * 0.3
    const h = (w * inset.videoHeight) / inset.videoWidth
    context.drawImage(inset, canvas.width * 0.97 - w, canvas.height * 0.95 - h, w, h)
  }
  draw()
  const timer = setInterval(draw, 1000 / FPS)
  const output = canvas.captureStream(FPS)
  return {
    stream: output,
    stop: () => {
      clearInterval(timer)
      output.getTracks().forEach(t => t.stop())
    }
  }
}

// ---- Time-lapse ----

const INTERVALS = [0.5, 1, 2, 5]
let interval = 1

async function startTimelapse() {
  busy = true
  refresh()
  const width = video.videoWidth & ~1
  const height = video.videoHeight & ~1
  let writes = Promise.resolve()
  let failure = null
  let written = 0
  let taken = 0
  let encoder = null
  const save = data => {
    writes = writes.then(() => beyond.videoData(data.buffer)).catch(error => { failure ??= error })
  }
  try {
    play('start')
    await beyond.startVideo('webm')
    encoder = new VideoEncoder({
      output: chunk => {
        const data = new Uint8Array(chunk.byteLength)
        chunk.copyTo(data)
        save(webmPicture(written++, chunk.type === 'key', data))
      },
      error: error => { failure ??= error }
    })
    encoder.configure({ codec: 'vp8', width, height, bitrate: 12_000_000, framerate: FPS })
    save(webmHeader(width, height))
  } catch (error) {
    if (encoder && encoder.state !== 'closed') encoder.close()
    await beyond.endVideo().catch(() => {})
    note(`Couldn’t start the time-lapse. ${reason(error)}`)
    busy = false
    return refresh()
  }
  const shoot = () => {
    if (failure || !stream || (video.videoWidth & ~1) !== width || (video.videoHeight & ~1) !== height) return stopVideo()
    const picture = new VideoFrame(video, { timestamp: Math.round((taken * 1e6) / FPS), visibleRect: { x: 0, y: 0, width, height } })
    encoder.encode(picture, { keyFrame: taken % FPS === 0 })
    picture.close()
    $('clock').textContent = `${++taken} pictures, ${(taken / FPS).toFixed(1)} s`
  }
  const timer = setInterval(shoot, interval * 1000)
  recorder = encoder
  stopVideo = async () => {
    clearInterval(timer)
    busy = true
    recorder = null
    refresh()
    note('Finishing the video')
    play('stop')
    try {
      if (encoder.state !== 'closed') {
        await encoder.flush()
        encoder.close()
      }
      await writes
      const name = await beyond.endVideo()
      showLast('videos')
      note(failure ? `The time-lapse stopped early. ${reason(failure)}` : name ? `Saved ${name}` : 'The camera sent no pictures. Try again.')
    } catch (error) {
      await beyond.endVideo().catch(() => {})
      note(`Couldn’t save the video. ${reason(error)}`)
    }
    $('clock').textContent = ''
    busy = false
    refresh()
  }
  shoot()
  busy = false
  refresh()
}

// ---- Interface ----

const reason = error => (/ENOSPC/.test(error.message) ? 'The disk is full.' : /EACCES|EPERM/.test(error.message) ? 'The folder can’t be written to.' : error.message)

let noteTimer
function note(text) {
  $('note').textContent = text
  clearTimeout(noteTimer)
  if (text) noteTimer = setTimeout(() => { $('note').textContent = '' }, 5000)
}

let lastUrl = ''
function showLast(kind, blob) {
  lastKind = kind
  URL.revokeObjectURL(lastUrl)
  lastUrl = blob ? URL.createObjectURL(blob) : ''
  $('last').style.backgroundImage = lastUrl && `url(${lastUrl})`
}

function refresh() {
  const recording = recorder !== null
  document.body.className = [mode, recording && 'recording'].filter(Boolean).join(' ')
  $('shutter').disabled = (!stream && !recording) || busy || (!isVideo() && pending >= MAX_PENDING) || (mode === 'dual' && !second && !recording)
  $('pro').hidden = mode !== 'pro' || !stream
  $('inset').hidden = mode !== 'dual' || !second
  $('interval').hidden = mode !== 'timelapse' || recording
  $('modes').querySelector('[data-mode=dual]').hidden = $('camera').options.length < 2
  $('shutter').classList.toggle('busy', busy && (mode === 'night' || mode === 'hdr'))
  $('shutter').ariaLabel = countdown ? 'Cancel timer' : recording ? 'Stop recording' : isVideo() ? 'Record video' : 'Take photo'
  $('camera').disabled = recording || busy
  for (const button of $('modes').children) {
    button.ariaChecked = String(button.dataset.mode === mode)
    button.disabled = recording || busy
  }
}

function press() {
  if ($('shutter').disabled) return
  if (recorder) return stopVideo()
  if (countdown) {
    clearInterval(countdown)
    countdown = null
    $('count').textContent = ''
    return refresh()
  }
  const go = () => (mode === 'timelapse' ? startTimelapse() : isVideo() ? startVideo() : takePhoto())
  if (!timer) return go()
  let left = timer
  $('count').textContent = left
  countdown = setInterval(() => {
    $('count').textContent = --left || ''
    if (left) return
    clearInterval(countdown)
    countdown = null
    if (stream) go()
    else refresh()
  }, 1000)
  refresh()
}

function setMode(next) {
  if (recorder || busy || countdown || next === mode) return
  const last = mode
  mode = next
  if (last === 'pro') resetCamera().then(showPro)
  if (last === 'dual') closeSecond()
  if (next === 'dual') openSecond()
  refresh()
}

function toggle(id) {
  const on = $(id).ariaPressed !== 'true'
  $(id).ariaPressed = String(on)
  if (id === 'grid') $('lines').hidden = !on
  else if (id === 'mirror') $('view').classList.toggle('mirror', on)
}

function cycleTimer() {
  timer = { 0: 3, 3: 10, 10: 0 }[timer]
  $('timer').textContent = timer ? `Timer ${timer} s` : 'Timer off'
  $('timer').classList.toggle('on', timer > 0)
}

$('shutter').onclick = press
$('camera').onchange = () => openCamera()
$('retry').onclick = () => openCamera()
$('timer').onclick = cycleTimer
$('interval').onclick = () => {
  interval = INTERVALS[(INTERVALS.indexOf(interval) + 1) % INTERVALS.length]
  $('interval').textContent = `${interval} s`
}
$('grid').onclick = () => toggle('grid')
$('mirror').onclick = () => toggle('mirror')
$('sound').onclick = () => toggle('sound')
$('last').onclick = () => beyond.openFolder(lastKind)
$('modes').onclick = ({ target }) => { if (target.dataset.mode) setMode(target.dataset.mode) }
navigator.mediaDevices.ondevicechange = () => (stream ? listCameras(stream.getVideoTracks()[0].getSettings().deviceId) : openCamera())
addEventListener('keydown', event => {
  if (event.repeat || event.ctrlKey || event.altKey || event.metaKey || event.target.tagName === 'SELECT' || event.target.type === 'range') return
  const action = { ' ': press, t: cycleTimer, g: () => toggle('grid'), m: () => toggle('mirror'), s: () => toggle('sound') }[event.key.toLowerCase()]
  if (!action) return
  event.preventDefault()
  action()
})

openCamera()
