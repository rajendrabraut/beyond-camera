# Implementation notes

- The Rust engine merges large photos in bands of 512 rows to keep memory low. Cameras up to 5.5 MP are handled whole, and
  only when enough memory is free, because the result has four times the pixels.
- HDR frames are taken in the order normal, darker, brighter. `takeHdrStills` always returns the camera to normal exposure.
- The screen is locked to portrait, so `CameraEngine.turned` must reach every use case that saves pictures.
- Night: `CameraEngine.beginNight` switches to the planned manual exposure, `endNight` restores automatic. Always pair them.
- Metering for the plan ignores manual frames and unsettled auto-exposure, so repeated Night shots don't drift brighter.
