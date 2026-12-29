# Architecture

1. `CameraScreen` handles the shutter: saves an instant frame, requests full-resolution stills, queues the finish.
2. `camera/CameraEngine` owns the CameraX session, scene detection and exposure control.
   `camera/NightExposure` holds the exposure decisions as plain, unit-tested code.
3. `engine/ProcessingQueue` finishes photos one at a time, after captures are idle.
4. `camera/PhotoProcessor` picks the source frame, runs the engine and replaces the gallery item.
5. `engine/BurstEngine` decodes the frames and hands them to the Rust engine in the top-level `engine/` folder, which aligns,
   merges (also HDR exposures), recovers detail and finishes. `src/android.rs` and `RustEngine.kt` are the two ends of the link.
6. `camera/Lenses` picks a separate wide lens; `camera/PhoneTurn` tells the camera how the phone is held.

`ios/` is a separate native app without the burst engine.

`desktop/` is the Windows and Linux app: `main.js` (window, saving, offline and permission rules), `renderer/app.js`
(camera, shutter, video), `renderer/worker.js` (runs the engine off the interface thread), `renderer/engine.js` (loads
`engine.wasm`, built from `engine/` by `npm run engine`) and `renderer/webm.js` (time-lapse files). Change tuning in both `EngineTuning.kt` and `engine.js`.
