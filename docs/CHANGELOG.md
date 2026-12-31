# Changelog

## 1.5.1.0

- Android: the full-size photo now replaces the quick first photo. Before, it was checked against the phone's own preview
  picture, which phones sharpen or smooth their own way, so steady photos often failed and the gallery kept a
  1600 x 1200 preview picture in Photo, Portrait and HDR. A photo blurred by the phone moving is still kept out.
- Android: photos of moving people no longer get squares of another object's colour; frames are now compared on all
  three colours before they are combined.
- Android: finished photos are no longer softer than the picture they were made from (grain removal kept 41% of fine
  texture before; merges took smeared frames; HDR flattened mid-tone texture), and Portrait keeps full size up to 17 MP.
- Android: photos are saved upright in their pixels, so they no longer turn sideways when shared.
- Android diagnostics build: each photo logs whether the full-size photo replaced the quick one, and why not.

## 1.5.0.0

- Android HDR: each frame's own tone curve is measured from the frames, so a phone's JPEG merges without bands where one
  frame hands over to the next (a test ramp jumped up to 48 levels before, 1 now). Recovered highlights keep their
  detail (stripes in a bright window: under 2 levels apart before, 13 now) and areas blown out in every frame stay
  white instead of turning grey.
- Android HDR: the darker and brighter frames are set straight on the sensor where the phone allows it, a few frames
  instead of waiting for auto-exposure, and only the frames the scene needs are taken. A frame that comes back with
  the old exposure is taken again.
- Android HDR switched on uses the phone maker's own HDR where the phone has it (many Samsung and Pixel models).
- Android Photo: high-contrast scenes now get real HDR frames automatically, not only the HDR look on one frame.
- Android: Photo, Portrait, Night and zoomed photos are finished for their own light: backlight lifts the dark parts and
  holds the bright ones, dim and flat light get a lift, and grainy photos get less sharpening and more cleanup.
- Android: the thumbnail can be tapped while a photo is still being taken; the viewer opens as soon as the camera has
  the frames, shows the photo at once and says "Enhancing" until the finished version replaces it, without a blank frame.
- Android: the camera starts loading when the app opens, and switching modes fades from the last picture into the new
  live view instead of going black.

## 1.4.0.0

- Android: the image engine is now written in Rust and uses all processor cores.
- Android: HDR combines a normal, a darker and a brighter picture instead of one.
- Android: low-resolution cameras, front and back, take five pictures and combine them into one with more detail.
- Android: zooming out uses a separate wide lens when the phone has one, front or back.
- Android: photos and videos are upright however the phone is held. Before, they could be saved sideways.
- Android: when a photo can't be finished, for example because memory is short, the full-resolution picture is kept instead
  of the smaller instant one.
- Desktop: new HDR, Pro, Time-lapse and Dual (two cameras) modes, and the same Rust image engine as Android.
- Desktop build tools: fixed versions of `minimatch` and `semver` (7 moderate known vulnerabilities, none in the app itself).

## 1.3.0.0

- Photo and video sounds: loaded ahead of time on Android and added to time-lapse, new on desktop, video sounds on iOS.
- Desktop: a recording stopped almost at once is no longer empty, and a photo finishing while a video starts can no longer
  lose the video.
- Newer `tar` in the desktop build tools (security fixes); Gradle's download is checked against its fingerprint.

## 1.2.0.0

- New desktop app for Windows and Linux: Photo, Night and Video from a webcam, using a port of the image engine.
- GitHub Actions builds, installs and tests the desktop packages, and publishes them with the Android files.

## 1.1.1.0

- Night and dim-light photos: far less grain, more texture, better merging.
- Night takes 4 to 6 longer exposures with optical stabilisation where the phone allows it.
- Full-resolution photos are taken at the tap; badly blurred ones no longer replace a sharp instant photo.
- Dim light no longer uses very slow frame rates when a faster one is available.
- iOS: best photo quality and largest photo size.
- Corrected the documented version-code formula to match the released builds.

Earlier releases: [docs/releases](releases).
