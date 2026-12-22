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

## Stitching

The `pano` module turns shots from both lenses into one picture that can grow wide and tall, up to a full
sphere. The app does not use it yet. It is plain Kotlin, so it is tested without a phone.

- **Direction:** the motion sensor gives a rough direction for each shot, and matching detail corrects it.
- **Lenses:** the 0.6x shots give reach. The 1x shots replace them wherever they add detail.
- **People:** where most shots agree on what is in a direction, the ones that show someone passing are not
  used. This needs three or more shots of the same spot from different moments. Where the shots cannot settle
  it, the result lists the directions that need another shot.
- **Real scenes only:** every pixel comes from a real shot. Nothing is generated to fill a gap.

## Build

You need JDK 17 or newer and the Android SDK, with `ANDROID_HOME` set.

```
./gradlew test assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It needs Android 11 or newer.
