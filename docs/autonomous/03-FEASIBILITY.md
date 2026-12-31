# Feasibility

- CameraX hands the app finished 8-bit JPEGs, so detail the phone's own processing already removed can't be recovered.
- Manual Night exposure needs the `MANUAL_SENSOR` capability. Phones without it merge 5 automatic frames.
- Handheld limits used for Night: 1/10 s with optical stabilisation, 1/20 s without. Both are whole multiples of 50 Hz
  and 60 Hz lamp flicker. HDR's brighter frame stops at 1/15 s and 1/30 s, as phones keep handheld frames.
- Phones whose maker offers a CameraX Night extension keep using it; the app's own engine is not involved there.
- More frames or longer exposures give cleaner photos but a longer hold-still time; 4 to 6 frames is the compromise.
