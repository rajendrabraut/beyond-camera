# Testing

`./gradlew :app:testDebugUnitTest` covers exposure planning, lens choice, phone rotation, sharpness checks and names.
`cargo test --profile quick` in `engine/` covers the image engine; add `cargo run --profile quick --example measure` for detail and speed.

Phone checklist (not yet done):

1. Photo in daylight, then lower the phone right after the tap: the saved photo is sharp and full resolution.
2. Photo in a dim room: badge shows low light; the finished photo is cleaner than the first version.
3. Night, handheld, with a street lamp in view: bright, little grain, no bands under lamps. Take three in a row; brightness matches.
4. Night with a person walking: no ghost trail.
5. Night, then switch to Photo: the preview returns to normal speed and brightness.
6. Night with flash on still fires the flash.
7. Sounds: a click at the tap; start and stop sounds for video and time-lapse. Play the video: the start sound isn't in it.
   With "Camera sounds" off in Settings, all are silent. Also check the video sounds on an iPhone.
8. Hold the phone upright, turned left, turned right and upside down; take a photo and a video each way, front and back. All show upright.
9. HDR on, a room with a bright window: detail both outside and in the room, no double edges. The next photo has normal brightness.
10. Low-resolution camera (often the front one), daylight, handheld: compare with the phone's own camera app at the same size on screen.
    Time how long the finished photo takes.
11. Zoom out below 1x, front and back, on a phone with a separate wide lens; zoom back in; take a photo at each.
12. HDR on, on a Samsung or Pixel with the phone maker's HDR: the photo is saved without the app's own brackets. On a phone
    without it: time from the tap until the next photo can be taken (target: under half a second).
13. Photo, smart processing on, facing a bright window: the badge shows high contrast, and the photo has detail outside.
14. Take a photo and tap the thumbnail at once: the viewer opens within a second, shows "Enhancing", then the finished
    photo replaces it without a blank frame.
15. Switch Photo, Video and Portrait quickly: the last picture fades into the new live view; no black flash.
16. A backlit person and a dim, flat room: shadows lifted, faces not dark, no bright halo around the person.

Sharpness when the finished photo replaces the first version (best on a low-end phone without optical
stabilisation). Hold the phone by hand, aim at text or leaves, take the photo, tap the thumbnail at once and zoom
in to 100 % while "Enhancing" shows; keep the zoom until it goes. The finished photo must be as sharp or sharper,
never softer. Then repeat while lowering the phone right after the tap: the photo stays sharp (it may stay the
smaller first version).

17. Photo, daylight and indoors.
18. HDR on, a room with a bright window: also the shadows (from the brighter frame) show no double or smeared edges.
19. Portrait with a person: the person is as sharp as in the first version; a 12 to 16 MP photo keeps its full size
    (photo details in the gallery).
20. Photo in a dim room (low-light badge): the finished photo is cleaner and as sharp.
21. Night, handheld: the finished photo is as sharp as the first one saved.
22. Photo held upright, then shared to WhatsApp and to a Windows PC by cable: the finished photo stands upright in both, not on its side.

Full-size photo replacing the first version, on a phone that sharpens its preview (Samsung Galaxy M33, POCO C3). Use
the diagnostics build: logcat (tag CaptureDiagnostics) and the diagnostics site get a "finish" line per photo with how
the still was judged and the photo's size afterwards.

23. Photo, held steady, people walking by: the photo in the gallery has the full size (photo details: e.g. 4080 x 3060,
    not 1600 x 1200) and the people are as crisp as in the phone's own camera. Diagnostics: "still steady", "replaced".
24. The same in Portrait (with a person) and with HDR on (bright window; on the POCO C3, which has no maker HDR): full size, with the HDR look and the blurred
    background. Diagnostics: "still steady", "replaced".
25. Photo, lowering the phone fast right after the tap: the first version stays (diagnostics: "still smeared", "first
    version kept"); it is not replaced by a smeared photo.
26. Ten photos tapped as fast as possible: every one ends at full size, or the diagnostics say why not ("no
    full-resolution still ..." or "full-resolution still failed ...").

Desktop: `npm test` covers the engine. `npm run smoke` drives the real app with a simulated webcam; CI runs it on the
installed Windows and Linux packages. Still to do with a real webcam: Photo, HDR with a bright window, each Pro control,
a long time-lapse, Dual with two webcams, Night in a dark room, a video with sound,
unplugging the camera, and a camera that another app is using.
