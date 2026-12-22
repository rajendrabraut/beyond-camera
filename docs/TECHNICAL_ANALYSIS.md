# Why photos were unclear

| Cause | Where | Fix |
|---|---|---|
| Brightness grain was never removed, then shadows were lifted, so Night made grain about 29% stronger | `BurstEngine.finish` | `GrainFilter`, run before the tone curve |
| Noise was read from the centre only and underestimated, so most extra frames were rejected | `BurstEngine.process` | `NoiseModel`: noise per brightness level |
| In dark areas tile matching followed random noise and smeared texture | `BurstEngine.alignTiles` | Tiles follow the shared hand motion unless their own is clearly better |
| Sharpening threshold was set before brightening, so grain was sharpened | `BurstEngine.sharpen` | Threshold measured after the tone curve |
| The full-resolution still was requested only after the instant photo was encoded and saved | `CameraScreen.capturePhoto` | Requested at the tap |
| A blurred still always replaced the sharp instant photo | `PhotoProcessor.finish` | Heavily smeared stills are dropped |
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

Before and after use the same simulated shots. Simulation is not a phone: real results depend on the sensor and the maker's own processing.
