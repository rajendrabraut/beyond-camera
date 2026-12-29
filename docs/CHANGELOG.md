# Changelog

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
