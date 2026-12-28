# Testing

`./gradlew :app:testDebugUnitTest` covers exposure planning, grain removal, sharpness checks, orientation and names.

Phone checklist (not yet done):

1. Photo in daylight, then lower the phone right after the tap: the saved photo is sharp and full resolution.
2. Photo in a dim room: badge shows low light; the finished photo is cleaner than the first version.
3. Night, handheld, with a street lamp in view: bright, little grain, no bands under lamps. Take three in a row; brightness matches.
4. Night with a person walking: no ghost trail.
5. Night, then switch to Photo: the preview returns to normal speed and brightness.
6. Night with flash on still fires the flash.
7. Sounds: a click at the tap; start and stop sounds for video and time-lapse. Play the video: the start sound isn't in it.
   With "Camera sounds" off in Settings, all are silent. Also check the video sounds on an iPhone.
Desktop: `npm test` covers the engine. `npm run smoke` drives the real app with a simulated webcam; CI runs it on the
installed Windows and Linux packages. Still to do with a real webcam: Photo, Night in a dark room, a video with sound,
unplugging the camera, and a camera that another app is using.
