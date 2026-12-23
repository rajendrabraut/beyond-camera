# Plan

**Goal:** clear photos of everything, including at night.

| # | Requirement | Acceptance check | Status |
|---|---|---|---|
| 1 | Night processing must not add grain | Simulated night scene: dark-area noise below the camera JPEG's | Verified in simulation |
| 2 | Merging keeps detail and leaves no ghosts | Texture score above the camera JPEG's; moving block leaves no trail | Verified in simulation |
| 3 | Daylight photos unchanged | Daylight scores within 2% of the previous engine, or better | Verified in simulation |
| 4 | Night gathers more light without hand blur | `NightExposureTest` | Unit tested; phone check pending |
| 5 | Full-resolution still matches the tap | Still requested before encoding and saving | Built; phone check pending |
| 6 | iOS uses best photo quality and size | iOS CI build, then a device photo | Not compiled yet: the iOS job never started |

Next candidates: true multi-exposure HDR (HDR is single-frame today), RAW capture for Night, parallel merging.
