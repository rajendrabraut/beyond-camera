# Remaining

- Phone checks in [TESTING](TESTING.md).
- iOS: compiles and starts in the simulator, but has not been tried on an iPhone.
- Desktop build tools: 7 moderate known vulnerabilities (`npm audit`) wait for a newer electron-builder. None are in the
  packaged app. Remove the `tar` override once electron-builder asks for tar 8.0.2 or newer.
- Android: a video starts 0.4 s after the tap so its start sound isn't recorded. Check on a phone that this is enough.
- Lint: 37 warnings, no errors; most are newer library versions.
- HDR still uses one frame.
- Processing time and memory on a phone are not measured; the grain filter and extra frames add background work.
- Desktop: not tried with a real webcam. Not code-signed, so Windows shows a warning. No Pro, Portrait, HDR, Scan, Dual or
  Time-lapse.
- Android: fine texture that fills the whole picture is measured as noise and softened slightly (about 1.5 of 255 levels
  on a test pattern). Desktop avoids this by comparing two frames; Android could do the same for merged photos.
