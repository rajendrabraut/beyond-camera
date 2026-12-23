# Remaining

- Phone checks in [TESTING](TESTING.md).
- iOS change has not been compiled: the iOS job for `v1.1.1.0` never got a Mac runner. A pull request into `main` runs it
  again. It then needs a check on an iPhone.
- `agent/clearer-photos` is not merged into `main`.
- Lint: 37 warnings, no errors; most are newer library versions.
- HDR still uses one frame.
- Processing time and memory on a phone are not measured; the grain filter and extra frames add background work.
