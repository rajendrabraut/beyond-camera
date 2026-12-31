# Handoff

Release 1.5.0.0 (pull request 37) makes Android HDR merge cleanly with phone JPEGs, takes HDR frames straight on the sensor,
uses the phone maker's HDR when HDR is switched on, adds real HDR to high-contrast Photo scenes, finishes each photo for its
own light, and lets the thumbnail open while a photo is still being taken. None of it was tried on a phone before release.

Release 1.4.0.0 adds the Rust image engine, HDR from three exposures, more detail from low-resolution cameras, separate wide
lenses, upright photos (pull request 26), and the desktop modes HDR, Pro, Time-lapse and Dual. None of it was tried on a
phone or a real webcam before the release.

Release 1.3.0.0 adds photo and video sounds (pull request 23) and a safer `tar` for desktop packaging (pull request 24).
Before it: 1.2.0.0 (adds the desktop app) and 1.1.1.0 (clearer photos).

Next steps:

1. Go through the phone checklist in [TESTING](TESTING.md).
2. See [REMAINING](REMAINING.md).

Don't install a locally built release APK over the published app: without the release key the signatures differ,
and uninstalling the published app would lose its settings.
