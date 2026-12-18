MetarMap for Android
  Final architecture is:
  - GitHub main → Android app source code only **(you are here)**
  - GitHub data → daily TFR auto-commits
  - Netlify → charts, airport DBs, big binary stuff

## Local Android builds

Android Studio's project-root `local.properties` may include the local SDK
path and the AviationStack credential:

```properties
aviationstack_api_key=your-aviationstack-key
```

The credential is optional for Gradle configuration, debug builds, and tests.
Release APK/AAB packaging requires it; without it, packaging fails with a
specific message instead of preventing unrelated Gradle tasks from running.
Do not commit `local.properties` or replace the separate Google Maps key in
`app/src/main/AndroidManifest.xml`.
