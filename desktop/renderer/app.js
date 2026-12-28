import { SOUNDS } from './sounds.js'

const $ = id => document.getElementById(id)
const video = $('preview')
const FRAMES = { photo: 4, night: 12 }
const MAX_BURST = 50e6 // pixels in one burst (200 MB); 4K cameras get fewer Night frames
const MAX_PENDING = 2 // photos still being finished; each holds a burst of full-size frames

let mode = 'photo'
let stream = null
let opening = 0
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
    $('problem').hidden = true
    $('size').textContent = `${video.videoWidth} × ${video.videoHeight}`
    await listCameras(track.getSettings().deviceId)
  } catch (error) {
    if (turn !== opening) return
    stop()
    $('size').textContent = ''
    $('problem').firstElementChild.textContent = PROBLEMS[error.name] ?? `The camera didn’t start (${error.name}).`
    $('problem').hidden = false
  }
  refresh()
}

function stop() {
  stream?.getTracks().forEach(t => t.stop())
  stream = null
  video.srcObject = null
}

async function listCameras(current) {
  const cameras = (await navigator.mediaDevices.enumerateDevices()).filter(d => d.kind === 'videoinput')
  $('camera').replaceChildren(...cameras.map((c, i) => new Option(c.label.replace(/ \([0-9a-f]{4}:[0-9a-f]{4}\)$/, '') || `Camera ${i + 1}`, c.deviceId, false, c.deviceId === current)))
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

// ---- Photo and Night ----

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
  let grabbing = busy = true
  pending++
  refresh()
  try {
    if (night) note('Hold still')
    const frames = await grab(Math.min(FRAMES[mode], Math.max(4, Math.floor(MAX_BURST / (video.videoWidth * video.videoHeight)))))
    play('photo')
    $('flash').className = ''
    void $('flash').offsetWidth // restarts the animation
    $('flash').className = 'on'
    grabbing = busy = false
    note(night ? 'Finishing the photo' : '')
    refresh()
    const id = nextJob++
    const jpeg = await new Promise((resolve, reject) => {
      jobs.set(id, { resolve, reject })
      worker.postMessage({ id, night, frames }, frames.map(f => f.data.buffer))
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
    const tracks = [...stream.getVideoTracks(), ...(mic?.getAudioTracks() ?? [])]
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
  $('shutter').disabled = !stream || busy || (mode !== 'video' && pending >= MAX_PENDING)
  $('shutter').classList.toggle('busy', busy && mode === 'night')
  $('shutter').ariaLabel = countdown ? 'Cancel timer' : recording ? 'Stop recording' : mode === 'video' ? 'Record video' : 'Take photo'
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
  const go = () => (mode === 'video' ? startVideo() : takePhoto())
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
  if (recorder || busy || countdown) return
  mode = next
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
$('grid').onclick = () => toggle('grid')
$('mirror').onclick = () => toggle('mirror')
$('sound').onclick = () => toggle('sound')
$('last').onclick = () => beyond.openFolder(lastKind)
$('modes').onclick = ({ target }) => { if (target.dataset.mode) setMode(target.dataset.mode) }
navigator.mediaDevices.ondevicechange = () => (stream ? listCameras(stream.getVideoTracks()[0].getSettings().deviceId) : openCamera())
addEventListener('keydown', event => {
  if (event.repeat || event.ctrlKey || event.altKey || event.metaKey || event.target.tagName === 'SELECT') return
  const action = { ' ': press, t: cycleTimer, g: () => toggle('grid'), m: () => toggle('mirror'), s: () => toggle('sound') }[event.key.toLowerCase()]
  if (!action) return
  event.preventDefault()
  action()
})

openCamera()
