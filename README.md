# Beyond Camera

Beyond Camera opens directly to the viewfinder and works offline. It uses Kotlin, Jetpack Compose
and CameraX.

## Modes

| Mode | What it does |
|---|---|
| Photo | Rapid capture with flash off, optional HDR and live QR / barcode hints |
| Portrait | Keeps the person sharp and blurs the background (on-device segmentation) |
| Night | Saves the first shot immediately and merges 4 to 6 longer exposures to brighten dark scenes and reduce noise |
| Pro | White balance, focus, shutter speed, ISO and exposure, where the phone's camera supports them |
| Video | 720p / 1080p with stabilisation when the phone supports it |
| Clip | Short video that stops by itself after 10 / 15 / 30 / 60 seconds |
| Time-lapse | One frame every 0.5 – 5 seconds, encoded as a 30 fps video |
| Dual | Front and back cameras in one video (picture-in-picture). Shown only on phones that can run both cameras at once (Android 11+ and supporting hardware) |
| Scan | QR codes and barcodes, live or from a picture already on the phone |

## Image engine

With flash off, Photo mode looks at up to three recent camera frames already available at the
shutter tap. It selects an earlier frame within 120 ms only when it matches the latest scene
and shows materially sharper edges. The camera stream determines the available resolution.
When the stream has no recent frame, Photo requests a hardware still. On compatible cameras,
Photo enables optical stabilization and limits how slow the shutter may get. JPEG encoding and HDR finishing run afterward. Pro, Portrait and Night
use maximum-quality still capture.

The app's own engine (`engine/`, in Rust) was written from scratch, following openly published
methods (no code copied):

- **Burst alignment** after Google's HDR+ paper and its open analysis by Monod, Delon and Veit
  (IPOL 2021): coarse-to-fine tile matching on an image pyramid (each tile tries its parent's motion
  and two neighbours'), then a pixel-accurate refinement at full resolution. Each tile can move on its
  own, so hand shake and small subject movement are handled.
- **Robust merge**: tiles that don't match the reference, and single pixels that changed (people,
  leaves), are left out, with thresholds set from the noise the engine measures in each photo. The
  sharpest frame is used as the reference.
- **Grain removal**: the engine measures the noise at each brightness level, then smooths only where
  local contrast is no larger than that noise (a self-guided filter after He, Sun and Tang). It runs
  before shadows are lifted, so their noise isn't lifted too. Clean daylight photos are left alone.
- **Finishing**: local tone mapping on a smooth base layer (shadows lifted, highlights held, fine
  detail kept), edge-aware colour-noise reduction, and sharpening that skips noise.

| Mode | What the engine does |
|---|---|
| Photo (Smart processing on) | Single-frame tone, colour-noise reduction and sharpening |
| Night | 4 to 6 frames merged for brightness and noise reduction. The shutter ring spins during capture |
| HDR | Single-frame local tone mapping with stronger shadow lift and highlight compression |
| Enhanced zoom at 2x and above | Single-frame noise-aware sharpening |
| Portrait | On-device background blur, with finishing applied first when Smart processing is on |
| Pro, or the phone maker's own HDR / Night / Bokeh | Untouched camera output |

Each tap saves the original JPEG to the gallery. The app then applies any finishing, square crop or
time stamp in the background and replaces that same gallery item. Hold the shutter for a continuous
burst of originals by default. Pro and CameraX Extensions save the camera's JPEG directly.

## Night exposure and sharpness

On phones with manual sensor control and flash off, Night reads the metered exposure and trades ISO for
shutter time: up to 1/10 s with optical stabilization, 1/20 s without (both avoid lamp flicker bands). When
auto-exposure is already at its limit it gathers up to twice the light. Other phones merge 5 automatic frames.

The full-resolution still is requested at the tap, not after the instant photo is saved. If it still comes
out heavily smeared because the phone moved, the sharp instant photo is kept instead.

## Scene-aware capture

The live view tracks ISO, exposure and the share of blown-out and crushed areas, and sorts the
scene into normal, low light or high contrast (with hysteresis, so it doesn't flicker). With Smart
processing on, Photo merges extra frames in the background in dim light and uses the HDR look in
high-contrast scenes; manual HDR always wins. A small teal icon shows which is active. In the dark,
auto-exposure may lower the frame rate (ranges that stop at 15 fps or above are preferred, because slower
ones blur handheld shots) for brighter photos and video. This is skipped with manual Pro exposure and the phone maker's extensions.

## Other features

- Pinch, quick stops (1x / 2x / 4x …) and a fine slider for zoom; tap to focus
- In-app viewer: swipe left for older captures, swipe right from the newest to return to the camera,
  pinch or double-tap to zoom at full resolution, share, delete, details
- Aspect ratios 1:1, 3:4, 9:16, full screen; timer; grid lines; time stamp; flash and video light
- Volume buttons as shutter, countdown or zoom. Hold the shutter for burst by default, with a video option
- Scan history, QR code creation, scan from a gallery picture
- Saves to `Pictures/BeyondCamera` and `Movies/BeyondCamera`

## Privacy and security

- **No internet permission.** The manifest strips `INTERNET`, so nothing can leave the phone unless
  you share it yourself. The analytics uploader bundled with the segmentation library is removed.
- Scanned links are never opened automatically. Only `http` / `https` links can be opened, and
  suspicious ones (no encryption, raw number address, look-alike characters, hidden `@` address,
  unusual port) show a warning first. Scanned text is cleaned of control characters and length-capped.
- Location tagging is off by default and asks for permission only when you turn it on.
- App data is excluded from cloud backup and device transfer.
- QR and barcode reading uses ZXing, fully on-device.
- Release builds are minified with R8 and signed.

## Requirements

- Android 8.0 (API 26) or newer
- JDK 17 and the Android SDK (compileSdk 36)

## Build

```bash
./gradlew assembleDebug
```

On Windows, use `gradlew.bat assembleDebug` instead. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Release build

```bash
./gradlew assembleRelease
```

The signed APK is written to `app/build/outputs/apk/release/app-release.apk`.

Signing reads the first of these that exists (neither is committed):

1. `keystore.properties` in the project root
2. `~/.android/beyond-camera-keystore.properties`

The file needs these keys:

```properties
storeFile=C:/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

If neither file exists, the release build is signed with the debug key, so it still installs but can't be published.

## Camera updates

Rapid taps in Photo mode can save separate frames while JPEG encoding and enhancement run.
If two taps arrive between camera frames, both photos can show the same frame. The shutter dims
while a flash or other still capture is in progress.
Night saves its first frame while the shutter ring indicates the rest of the capture.

## Installing from GitHub Releases

Install `-release.apk` to update the existing Beyond Camera installation. The release retains
the `com.beyond.camera` package and signing certificate. Install `-diagnostics.apk` to test captures
alongside the release and older debug builds under the separate `com.beyond.camera.diagnostics` package.
Starting with 1.0.1.0, the GitHub debug download is named `-diagnostics.apk`, and GitHub builds it
with the same signing certificate as the earlier diagnostics download.
GitHub also publishes a `-release.aab` for store submission.

For a PC, install `-windows-x64-setup.exe` (or run `-windows-x64-portable.exe`) on Windows, and
`-linux-amd64.deb` (Debian, Ubuntu, Mint) or `-linux-x86_64.AppImage` on Linux.

## iOS build

The native iOS 16+ camera lives in [ios](ios). It captures photos and videos and saves them
to Apple Photos. On a Mac, install Xcode and XcodeGen, run `xcodegen generate` in `ios`,
then open `BeyondCamera.xcodeproj`. Select your Apple development team to run on a physical device.
The iOS GitHub workflow compiles the device build and launches the simulator build.

## Desktop (Windows and Linux)

The webcam app lives in [desktop](desktop). It uses Electron and the same Rust image engine as the Android app,
built as WebAssembly. Building it needs Rust with the `wasm32-unknown-unknown` target.

| Mode | What it does |
|---|---|
| Photo | Merges 4 webcam frames to reduce noise, then finishes the photo |
| HDR | Combines a normal, a darker and a brighter picture; without exposure control, it merges 4 frames and evens out the light |
| Pro | Shutter, ISO, white balance, focus and more, as far as the webcam allows; saves the camera's own picture |
| Time-lapse | A picture every 0.5, 1, 2 or 5 seconds, played at 30 per second (WebM) |
| Dual | Video from two cameras, the second one in the corner; shown when two are connected |
| Night | Merges up to 12 frames and brightens dark scenes. Keep the computer still |
| Video | MP4 (WebM where MP4 isn't available) with sound |

It also has a camera picker, timer, grid, mirrored preview, and photo and video sounds that can be turned off.
Shortcuts: Space (shutter), T, G, M, S.
Files go to `BeyondCamera` in your Pictures and Videos folders. The app blocks all network requests.
Portrait and Scan are phone-only for now.

```bash
cd desktop
npm ci
npm start        # run it
npm test         # image engine tests
npm run smoke    # drive the real app with a simulated webcam
npm run dist     # build packages for this system into desktop/dist
```

The desktop packages are not code-signed, so Windows shows a SmartScreen warning on first start.

## Versioning

Four-part Android versions use `a.b.c.d` (current: `1.4.0.0`).
The Android version code is `a*10000000 + b*1000000 + c*1000 + d` (`1.4.0.0` = `14000000`).
The iOS and desktop version is `1.4.0`. The desktop build fails if it doesn't match the Android version.

## Tech stack

| Part | Version |
|---|---|
| Android Gradle Plugin | 8.13.0 |
| Gradle | 8.14.3 |
| Kotlin | 2.0.21 |
| CameraX (core, video, view, extensions) | 1.6.2 |
| Compose BOM | 2024.10.01 |
| ZXing core | 3.5.3 |
| ML Kit selfie segmentation | 16.0.0-beta6 |
| Electron (desktop) | 45.8.2 |

## Credits

The interface, icons and layout are original to this project. It is not affiliated with any phone maker.
