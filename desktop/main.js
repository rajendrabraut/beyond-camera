const { app, BrowserWindow, Menu, ipcMain, protocol, session, shell } = require('electron')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const ORIGIN = 'app://beyond'
const FILES = {
  '/': ['index.html', 'text/html'],
  '/style.css': ['style.css', 'text/css'],
  '/app.js': ['app.js', 'text/javascript'],
  '/worker.js': ['worker.js', 'text/javascript'],
  '/engine.js': ['engine.js', 'text/javascript'],
  '/engine.wasm': ['engine.wasm', 'application/wasm'],
  '/sounds.js': ['sounds.js', 'text/javascript'],
  '/webm.js': ['webm.js', 'text/javascript']
}
const CSP = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; connect-src 'self'; style-src 'self'; img-src blob:; worker-src 'self'; base-uri 'none'; form-action 'none'"
const MAX_BYTES = 256 * 1024 * 1024
const NO_PICTURE = 2048 // bytes; a video file smaller than this is only a header

let win = null
let recording = null // { stream, file }

protocol.registerSchemesAsPrivileged([{ scheme: 'app', privileges: { standard: true, secure: true, supportFetchAPI: true } }])

// ---- Saving ----

/** Pictures/BeyondCamera or Videos/BeyondCamera; --save-dir=PATH overrides both. */
function folder(kind) {
  const override = app.commandLine.getSwitchValue('save-dir')
  let dir = override
  if (!dir) {
    try {
      dir = path.join(app.getPath(kind), 'BeyondCamera')
    } catch {
      dir = path.join(os.homedir(), 'BeyondCamera')
    }
  }
  fs.mkdirSync(dir, { recursive: true })
  return dir
}

/** Opens a new file named like the phone app's (UTC, hundredths of a second); never overwrites one. */
function createFile(dir, prefix, extension) {
  for (let at = Date.now(); ; at += 10) {
    const stamp = new Date(at).toISOString().replace(/\D/g, '').slice(0, 16)
    const file = path.join(dir, `${prefix}_${stamp}.${extension}`)
    try {
      return { file, fd: fs.openSync(file, 'wx') }
    } catch (error) {
      if (error.code !== 'EEXIST') throw error
    }
  }
}

function bytes(data) {
  if (!(data instanceof ArrayBuffer) || data.byteLength === 0 || data.byteLength > MAX_BYTES) throw new Error('Bad data')
  return Buffer.from(data)
}

function handle(channel, action) {
  ipcMain.handle(channel, (event, ...args) => {
    if (!event.senderFrame?.url.startsWith(`${ORIGIN}/`)) throw new Error('Not allowed')
    return action(...args)
  })
}

/** Closes the recording and returns its name, or null when there was none or it held no picture. */
function endVideo() {
  if (!recording) return null
  const { stream, file } = recording
  recording = null
  return new Promise((resolve, reject) => {
    stream.once('error', reject)
    stream.end(() => {
      const empty = stream.bytesWritten < NO_PICTURE
      if (empty) fs.rmSync(file, { force: true })
      resolve(empty ? null : path.basename(file))
    })
  })
}

handle('save-photo', async data => {
  const { file, fd } = createFile(folder('pictures'), 'BYND_IMG', 'jpg')
  try {
    fs.writeFileSync(fd, bytes(data))
  } catch (error) {
    fs.closeSync(fd)
    fs.rmSync(file, { force: true })
    throw error
  }
  fs.closeSync(fd)
  return path.basename(file)
})
handle('video-start', async extension => {
  if (recording) throw new Error('Already recording')
  const { file, fd } = createFile(folder('videos'), 'BYND_VID', extension === 'mp4' ? 'mp4' : 'webm')
  recording = { file, stream: fs.createWriteStream(file, { fd }) }
  recording.stream.on('error', () => {})
})
handle('video-data', data => {
  const stream = recording?.stream
  if (!stream) throw new Error('Not recording')
  return new Promise((resolve, reject) => stream.write(bytes(data), error => (error ? reject(error) : resolve())))
})
handle('video-end', endVideo)
handle('open-folder', kind => shell.openPath(folder(kind === 'videos' ? 'videos' : 'pictures')))

// ---- Window ----

function createWindow() {
  win = new BrowserWindow({
    width: 1180,
    height: 780,
    minWidth: 640,
    minHeight: 480,
    backgroundColor: '#121218',
    title: 'Beyond Camera',
    icon: path.join(__dirname, 'renderer', 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      sandbox: true,
      nodeIntegration: false,
      spellcheck: false,
      backgroundThrottling: false // keeps recording smooth while the window is covered
    }
  })
  win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
  win.webContents.on('will-navigate', event => event.preventDefault())
  win.on('closed', () => { win = null })
  win.loadURL(`${ORIGIN}/`)
}

if (!app.requestSingleInstanceLock()) {
  app.quit()
} else {
  app.on('second-instance', () => {
    if (win?.isMinimized()) win.restore()
    win?.focus()
  })
  app.whenReady().then(() => {
    Menu.setApplicationMenu(null)
    protocol.handle('app', async request => {
      const url = new URL(request.url)
      const entry = url.host === 'beyond' && FILES[url.pathname]
      if (!entry) return new Response(null, { status: 404 })
      return new Response(await fs.promises.readFile(path.join(__dirname, 'renderer', entry[0])), {
        headers: { 'Content-Type': `${entry[1]}; charset=utf-8`, 'Content-Security-Policy': CSP, 'X-Content-Type-Options': 'nosniff' }
      })
    })
    // Offline like the phone app: nothing but the app's own files may load.
    session.defaultSession.webRequest.onBeforeRequest((details, done) => done({ cancel: !/^(app|blob|data):/.test(details.url) }))
    const allowed = (permission, origin) => permission === 'media' && String(origin).startsWith(ORIGIN)
    session.defaultSession.setPermissionRequestHandler((contents, permission, done, details) => done(allowed(permission, details.requestingUrl)))
    session.defaultSession.setPermissionCheckHandler((contents, permission, origin) => allowed(permission, origin))
    createWindow()
  })
  app.on('window-all-closed', async () => {
    await Promise.resolve(endVideo()).catch(() => {})
    app.quit()
  })
}
