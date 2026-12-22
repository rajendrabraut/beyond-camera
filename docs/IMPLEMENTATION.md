# Implementation notes

- Engine work is done in horizontal strips to keep memory low; `GrainFilter` carries 6 rows between strips.
- Night: `CameraEngine.beginNight` switches to the planned manual exposure, `endNight` restores automatic. Always pair them.
- Metering for the plan ignores manual frames and unsettled auto-exposure, so repeated Night shots don't drift brighter.
