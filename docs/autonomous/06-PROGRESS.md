# Progress

STATUS: IN_PROGRESS (2026-12-22)

| Item | State | Evidence |
|---|---|---|
| Baseline | Verified | Original code: 7 unit tests passed |
| Grain filter, merging, sharpening | Verified in simulation | [TECHNICAL_ANALYSIS](../TECHNICAL_ANALYSIS.md) |
| Night exposure, dim-light frame rate | Unit tested | `NightExposureTest`, 6 tests |
| Still at the tap, smeared-still guard | Compiled; sharpness rule unit tested | Not run on a phone |
| Unit tests after the change | Passed | 18 tests, 0 failures |
| Debug APK | Built, signature verified | `app/build/outputs/apk/debug/app-debug.apk` |
| Release APK and lint | Run by the Android workflow for tag `v1.1.1.0` | GitHub Actions |
| iOS change | Compiled by the iOS workflow only | GitHub Actions; no iPhone test |
| Phone test | Pending | Owner tests the published APK |
