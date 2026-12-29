# Remaining

- Phone checks in [TESTING](TESTING.md).
- iOS: compiles and starts in the simulator, but has not been tried on an iPhone.
- Desktop build tools: remove the `tar`, `minimatch` and `semver` overrides once electron-builder asks for fixed versions itself.
- Android: a video starts 0.4 s after the tap so its start sound isn't recorded. Check on a phone that this is enough.
- Lint: 37 warnings, no errors; most are newer library versions.
- Not tried on a phone yet: the Rust engine, HDR exposures, detail from low-resolution cameras, wide lenses and rotation
  (checks 8 to 11 in [TESTING](TESTING.md)). Processing time and memory on a phone are not measured.
- Automatic HDR (without the HDR setting) still uses one frame, so quick shots stay quick.
- Dual video is recorded upright only: the small picture is placed for an upright phone.
- Desktop: not tried with a real webcam, HDR and Pro above all. Not code-signed, so Windows shows a warning. No Portrait or
  Scan: both need an outside model or library.
- Android: fine texture that fills the whole picture is measured as noise and softened slightly in single-frame photos and
  in photos with recovered detail. Merged photos avoid this by comparing two frames.
