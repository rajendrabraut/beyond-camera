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
- **2026-12-31** A camera still is no longer held to 85% of the instant photo's detail: how crisp a preview frame looks
  is the phone's own edge enhancement, and with a moderate amount (0.5) a steady still kept only 0.5 to 0.8 of it, so
  the 1600 x 1200 preview frame stayed. Against a preview frame the still must instead pass three checks. Steady: a
  smear is detail lost along the movement and kept across it, so the still must keep about as much in each direction
  as at right angles to it (70%), over the whole frame and each ninth of it (a turned phone smears each part its own
  way), counting only cells with detail both ways (smeared blinds or print keep their look and hid the smear). Where
  too little shows detail both ways (stripes alone) it can't judge, and the still must keep 85% as before. A floor of
  45% of the detail: steady stills kept 48% to 146%, the least against a strongly sharpened preview with heavy grain.
  Crisp edges: an even blur (out of focus, the phone moving in a circle or trembling) keeps the balance and, against a
  soft preview, up to 57% of the detail, so the still's own edges are measured where the preview's are crisp (energy
  two pixels apart over one apart, at most 3.1). Simulated at 1600 x 1200 (discs, print, blinds; untouched, noise
  reduced and sharpened previews; grain of 4 and 12): steady stills balance 0.85 to 0.99 and edges 1.8 to 2.5 (3.0 with
  a soft lens); a 24-pixel smear balances 0.01 to 0.43; a 6-pixel circle, tremor or defocus has edges 3.3 to 5.4; a
  2-degree turn balances 0.04 to 0.35. A blur of 3 pixels can pass; a finished photo still keeps 85% of the frame it was
  made from. Further simulated scenes (a face on a plain background, a skyline, grain of 30 in very low light, a 16:9
  still against a 4:3 preview frame) let blurs through, so: where a noise-reduced preview has too few crisp edges
  (a face), edges up to 3.5 pick the cells instead of none; the edges' limit is 2.85, not 3.1 (steady stills 1.8 to
  2.54, smears of 9 pixels and slight even blurs 2.95 to 3.1; a soft lens blurring by 1.5 pixels now fails); with grain
  beyond what is taken off (told from texture by halving the picture: grain's energy quarters, texture's doesn't) the
  two must also pass at half size, where the edges are judged; and only the part of the scene both show is compared.
  Blurs passing out of 410 per scene (5 previews each): face 63 to 0, skyline 11 to 2, blinds 17 to 0, print 1 to 1,
  discs 0; with grain of 30, face 381 to 41 and blinds 88 to 37 (9-pixel smears and a 2-degree turn remain); 16:9, a
  9-pixel smear at 9 of 12 angles to none. Every steady still that passed before still passes.
