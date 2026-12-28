# Handoff

Releases 1.1.1.0 (clearer photos) and 1.2.0.0 (adds the desktop app) are merged into `main` (pull request 22).
Branch `agent/camera-sounds` adds photo and video sounds and fixes empty desktop videos when a recording is stopped
right after it starts. It is not released.

Next steps:

1. Go through the phone checklist in [TESTING](TESTING.md).
2. Open a pull request for `agent/camera-sounds`; its builds also compile the iOS sounds.
3. See [REMAINING](REMAINING.md).

Don't install a locally built release APK over the published app: without the release key the signatures differ,
and uninstalling the published app would lose its settings.
