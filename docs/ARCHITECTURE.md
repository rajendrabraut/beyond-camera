# Architecture

1. `CameraScreen` handles the shutter: saves an instant frame, requests full-resolution stills, queues the finish.
2. `camera/CameraEngine` owns the CameraX session, scene detection and exposure control.
   `camera/NightExposure` holds the exposure decisions as plain, unit-tested code.
3. `engine/ProcessingQueue` finishes photos one at a time, after captures are idle.
4. `camera/PhotoProcessor` picks the source frame, runs the engine and replaces the gallery item.
5. `engine/BurstEngine` aligns, merges and finishes; `engine/GrainFilter` measures and removes grain.

`ios/` is a separate native app without the burst engine.

`desktop/` is the Windows and Linux app: `main.js` (window, saving, offline and permission rules), `renderer/app.js`
(camera, shutter, video), `renderer/worker.js` (runs the engine off the interface thread) and `renderer/engine.js` (the
engine port). Change tuning in both `EngineTuning.kt` and `engine.js`.
