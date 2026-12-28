# Progress

STATUS: IN_PROGRESS (2026-12-23)

| Item | State | Evidence |
|---|---|---|
| Baseline | Verified | Original code: 7 unit tests passed |
| Grain filter, merging, sharpening | Verified in simulation | [TECHNICAL_ANALYSIS](../TECHNICAL_ANALYSIS.md) |
| Night exposure, dim-light frame rate | Unit tested | `NightExposureTest`, 6 tests |
| Still at the tap, smeared-still guard | Compiled; sharpness rule unit tested | Not run on a phone |
| Unit tests after the change | Passed | 18 tests, 0 failures |
| Debug APK | Built, signature verified | `app/build/outputs/apk/debug/app-debug.apk` |
| Release APK and lint | Passed: 0 lint errors, 37 warnings | Local `assembleRelease` and `lintRelease` |
| Published 1.1.1.0 | Android workflow passed; same signing certificate as 1.1.0.0, higher version code, no internet permission | Both release APKs downloaded and compared |
| iOS change | Not compiled | GitHub had no Mac runner, so the iOS job for `v1.1.1.0` never started |
| Phone test | Pending | Owner tests the published APK |
