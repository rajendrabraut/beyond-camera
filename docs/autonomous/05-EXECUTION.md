# Execution

Needs JDK 17 and an Android SDK with platform 36 (`JAVA_HOME`, `ANDROID_HOME`).

```bash
./gradlew :app:testDebugUnitTest      # unit tests
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease :app:lintRelease
```

CI (`.github/workflows/android.yml`) runs all of these plus the bundle and signature checks. A version tag publishes.
On an 8 GB PC run one Gradle build at a time.
Desktop (Node 24): `cd desktop && npm ci && npm test && npm run smoke`; `npm run dist` builds packages for this system.
