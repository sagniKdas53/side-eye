# Side Eye

An Android camera app that aims to take a 0.6x and a 1x picture at once and turn them into panoramas.

The first version is a test app. Android phones differ in whether they let an app use two rear cameras
together, so it tries each way on the phone in hand and reports what worked:

1. **Combined camera:** both lenses through the one camera that groups them. The two frames come from a single session.
2. **Two cameras:** both cameras open at once.
3. **Zoom switch:** one camera that changes lens when zoomed out, so the pictures are taken one after the other.
4. **Reopen:** one camera, then the other. This is the slowest fallback.

The report shows the time between the two pictures for each way that worked. The best pair is saved to
`Pictures/SideEye`. The app has no internet permission. The report leaves the phone only if you share it.

## Build

You need JDK 17 or newer and the Android SDK, with `ANDROID_HOME` set.

```
./gradlew testDebugUnitTest assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It needs Android 11 or newer.
