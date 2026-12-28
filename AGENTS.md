# Beyond Camera: notes for agents

- Kotlin, Jetpack Compose, CameraX. JDK 17, compileSdk 36. Commands: [docs/autonomous/05-EXECUTION.md](docs/autonomous/05-EXECUTION.md).
- `desktop/` is an Electron app (Windows, Linux) with a port of the engine. Its version must match `versionName`.
- The release apps must stay offline: never add `INTERNET` or `ACCESS_NETWORK_STATE`, or loosen the request block in `desktop/main.js`.
- Image quality claims need a measurement or a phone photo, not a guess. See [docs/TECHNICAL_ANALYSIS.md](docs/TECHNICAL_ANALYSIS.md).
- Never commit keystores or `keystore.properties`. Pushing, tagging and releasing are the owner's call.
- State: [docs/HANDOFF.md](docs/HANDOFF.md), [docs/REMAINING.md](docs/REMAINING.md).
