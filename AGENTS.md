# Beyond Camera: notes for agents

- Kotlin, Jetpack Compose, CameraX. JDK 17, compileSdk 36. Commands: [docs/autonomous/05-EXECUTION.md](docs/autonomous/05-EXECUTION.md).
- `desktop/` is an Electron app (Windows, Linux) that runs the Rust engine (`engine/`) as WebAssembly. Its version must match `versionName`.
- The release apps must stay offline: never add `INTERNET` or `ACCESS_NETWORK_STATE`, or loosen the request block in `desktop/main.js`.
- Image quality claims need a measurement or a phone photo, not a guess. See [docs/TECHNICAL_ANALYSIS.md](docs/TECHNICAL_ANALYSIS.md).
- Never commit keystores or `keystore.properties`.
- Do routine Git and GitHub work yourself, without asking: commit, pull, push a branch, open a pull request, and merge it
  into `main` once its builds pass. Then tell the owner in a line what was done.
- Ask the owner first only for tags and releases, force pushes, rewriting history, deleting branches or files, and
  changes to repository settings, access or secrets.
- Search the web and read GitHub or other code without asking. Reading is fine; before using anything from outside (a
  repository, package, action, download or link), check it for security risks to the project and the owner's PC: who
  publishes it, known vulnerabilities, install scripts, hidden downloads or network use, and permissions it wants.
  Don't run it before that check. Fix or avoid any risk you find, tell the owner what it was and what was done, and
  let them decide whether to proceed. Ask before installing anything new on the PC.
- State: [docs/HANDOFF.md](docs/HANDOFF.md), [docs/REMAINING.md](docs/REMAINING.md).
