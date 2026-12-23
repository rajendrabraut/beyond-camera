# Handoff

Release 1.1.1.0 is on branch `agent/clearer-photos`, based on `23a0b0c`, published by tag `v1.1.1.0`.

Next steps:

1. Go through the phone checklist in [TESTING](TESTING.md).
2. Open a pull request from `agent/clearer-photos` into `main`. It runs the iOS build, which hasn't compiled this change
   yet. Merge once it passes, so later work includes this fix.
3. See [REMAINING](REMAINING.md).

Don't install a locally built release APK over the published app: without the release key the signatures differ,
and uninstalling the published app would lose its settings.
