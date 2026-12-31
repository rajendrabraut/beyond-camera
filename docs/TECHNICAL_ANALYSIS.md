# Why photos were unclear

| Cause | Where | Fix |
|---|---|---|
| Brightness grain was never removed, then shadows were lifted, so Night made grain about 29% stronger | `BurstEngine.finish` | Grain removal (`engine/src/finish.rs`), run before the tone curve |
| Noise was read from the centre only and underestimated, so most extra frames were rejected | `BurstEngine.process` | `engine/src/noise.rs`: noise per brightness level |
| In dark areas tile matching followed random noise and smeared texture | `BurstEngine.alignTiles` | Tiles follow the shared hand motion unless their own is clearly better |
| Sharpening threshold was set before brightening, so grain was sharpened | `BurstEngine.sharpen` | Threshold measured after the tone curve |
| The full-resolution still was requested only after the instant photo was encoded and saved | `CameraScreen.capturePhoto` | Requested at the tap |
| A blurred still always replaced the sharp instant photo | `PhotoProcessor.finish` | Heavily smeared stills are dropped |
| The smear check was skipped whenever extra frames were merged (HDR, dim light, small cameras), looked at 640 pixels and reacted only to a still with less than half the detail; nothing checked the finished photo | `PhotoProcessor.finish` | `Sharpness`: every version that replaces a photo (plain still, merge, finished photo) must keep 85% of its detail, compared at 3/4 of its size; else the next simpler one, else the first photo stays |
| HDR's brighter frame could be 1/20 s without stabilisation (1/10 s with), so its shadows smeared | `BracketPlan` | 1/30 s, and 1/15 s with stabilisation; smeared bracket frames are left out of the merge |
| Portrait scaled 12 MP photos down to 3264 pixels with a soft filter | `PhotoProcessor.decodeUpright` | Full size up to about 16 MP; above that halved by the decoder |
| Night used 3 ordinary auto exposures and never asked for optical stabilisation | `CameraEngine` | `NightExposure` plan, stabilisation in all photo modes |
| Dim light allowed the slowest frame rate offered (for example 7 fps, 1/7 s) | `CameraEngine.bind` | Ranges stopping at 15 fps or above are preferred |
| iOS asked for speed over quality, at the default photo size | `CameraController.swift` | Best quality and largest size |

## Measurements

The real engine code, run on a PC with simulated shots (known scene, photon and read noise, hand shake, JPEG 95).
"Clarity" is contrast between two dark patches divided by noise. Texture is correlation with the clean scene.

| Scene | Version | Dark noise | Clarity | Texture |
|---|---|---|---|---|
| Night, 3 frames | Camera JPEG | 9.4 | 0.99 | 0.26 |
| | Before | 12.2 | 1.12 | 0.21 |
| | After | 2.6 | 5.29 | 0.40 |
| Night, 6 frames with twice the light | After | 1.5 | 11.2 | 0.63 |
| Dim room, 3 frames | Before | 7.3 | 2.51 | 0.58 |
| | After | 2.0 | 8.76 | 0.67 |
| Daylight | Before | 0.84 | 18.7 | 0.878 |
| | After | 0.81 | 19.4 | 0.878 |

Low-resolution camera, handheld, 5 frames against one, finished the same way (`engine/examples/measure.rs`). Higher is better:

| Scene | Version | Error (dB) | Detail (0..1) |
|---|---|---|---|
| Daylight | One frame | 20.06 | 0.562 |
| | 5 frames, detail recovered | 21.84 | 0.619 |
| | Camera with 4 times the pixels, one frame | 24.37 | 0.824 |
| Indoors | One frame | 22.48 | 0.535 |
| | 5 frames, detail recovered | 24.39 | 0.618 |
| | Camera with 4 times the pixels, one frame | 26.03 | 0.758 |

So combining frames narrows the gap to a better camera but doesn't close it. On GitHub's build machine this takes 0.9 s for
five 2 MP frames and 2.2 s for five 5 MP frames; finishing one 12 MP frame takes 0.3 s. A phone is not measured yet.

Before and after use the same simulated shots. Simulation is not a phone: real results depend on the sensor and the maker's own processing.
