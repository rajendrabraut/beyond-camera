# Handoff

Releases 1.1.1.0 (clearer photos) and 1.2.0.0 (adds the desktop app) come from branch `agent/clearer-photos`, based on
`23a0b0c`. Pull request 22 merges it into `main`.

Next steps:

1. Go through the phone checklist in [TESTING](TESTING.md).
2. Merge pull request 22 once its builds pass. The iOS build hasn't compiled the iOS change yet.
3. See [REMAINING](REMAINING.md).

Don't install a locally built release APK over the published app: without the release key the signatures differ,
and uninstalling the published app would lose its settings.
