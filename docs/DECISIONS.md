# Decisions

- **2026-12-22** Own grain filter in plain Kotlin instead of an image library: no new dependency, unit testable.
- **2026-12-22** Prefer 15 fps over slower ranges in dim light: a darker frame can be brightened, a smeared one can't be fixed.
- **2026-12-22** Released as 1.1.1.0, code 11001000. The documented formula used b*100000, but 1.1.0.0 shipped as
  11000000, so following it would have produced codes that phones reject as downgrades. It is now b*1000000.
- **2026-12-28** The desktop app uses Electron: CameraX and AVFoundation don't run on a PC, and Chromium handles webcams and
  recording the same way on Windows and Linux. The engine is a JavaScript port with no runtime dependencies.
- **2026-12-28** `android.yml` calls `desktop.yml`, so one tag publishes one release and nothing ships if a desktop package fails.
- **2026-12-28** On desktop, grain is also measured between two frames of the burst, because texture that fills a picture
  looks like noise in a single frame.
- **2026-12-29** One image engine in Rust for Android (native library) and desktop (WebAssembly) replaces the Kotlin engine
  and its JavaScript port, so a fix reaches both. It has no dependencies. iOS can use it later.
- **2026-12-29** Desktop time-lapse writes its own small WebM file: the browser's recorder only records in real time, and a
  library would have been the app's first dependency.
- **2026-12-31** A finished photo replaces the first one only if it keeps 85% of its detail (gradient energy over
  contrast, noise taken off), compared at 3/4 of the first photo's size: at its full size the preview stream's own edge
  enhancement made steady stills measure softer. Simulated: steady stills 0.91 to 1.08, a 5-pixel smear 0.83. Keeping
  the smaller first photo is better than a blurred large one.
- **2026-12-31** A camera still is no longer held to the instant photo's detail, only checked for smear: how crisp a
  preview frame looks is the phone's own edge enhancement, and with a moderate amount (0.5) a steady still kept only 0.5
  to 0.8 of it, so the 1600 x 1200 preview frame stayed. A smear is detail lost along the movement and kept across it,
  so the still must keep about as much in each direction as at right angles to it (70%). Simulated: steady stills 0.78 to
  1.0 whatever the preview's processing, a 24-pixel smear 0.04 to 0.46, a 9-pixel one 0.11 to 0.68. A smaller or
  diagonal smear can pass; a finished photo still keeps 85% of the frame it was made from.
