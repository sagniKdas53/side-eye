# Side Eye

An Android camera app that aims to take a 0.6x and a 1x picture at once and turn them into panoramas.

## Taking a panorama

Tap **Start panorama** and turn until the orange dot is in the ring. The app takes a picture with both cameras
when you hold still, then shows the next dot. Nineteen dots cover a whole sphere on a POCO F5, and you can
finish at any point. The app joins the shots on the phone and saves the result to `Pictures/SideEye`, marked as
a panorama so gallery apps can let you look around in it.

If there are people around, tick the box before you start. After the last dot, the app asks for a second look at
eye level: seven more dots for a sphere on a POCO F5. By then most people have moved, so it can see behind them.

If someone still hides part of the scene, the finished panorama offers to **take those places again**. Stay where
you are, wait until they move, and follow the new dots.

Next to each panorama, the app saves small copies of the shots and their directions as a zip file in
`Downloads`. **Share shots** sends that file, which is what is needed to work on a panorama that joined badly.

Choose the kind of panorama before you start:

- **Horizontal:** one row of dots around you.
- **Vertical:** one column of dots, from the ground to straight up. It is saved as a tall picture.
- **Sphere:** everything around, above and below you.

The ragged edges of a row or column are cut off, never filled in.

**Look around** shows the result from the inside. Drag to turn, pinch to zoom, and zoom all the way out to see the
sphere as a little planet. **Open a panorama** does the same for any saved panorama.

## Camera test

Android phones differ in whether they let an app use two rear cameras together, so **Camera test** tries each
way on the phone in hand and reports what worked:

1. **Combined camera:** both lenses through the one camera that groups them. On the POCO F5 this crops the 0.6x
   picture to the 1x view, so panoramas use the next way.
2. **Two cameras:** both cameras open at once.
3. **Zoom switch:** one camera that changes lens when zoomed out, so the pictures are taken one after the other.
4. **Reopen:** one camera, then the other. This is the slowest fallback.

The report shows the time between the two pictures for each way that worked. The best pair is saved to
`Pictures/SideEye`. The app has no internet permission. Reports and shots leave the phone only if you share them.

## Stitching

The `pano` module turns shots from both lenses into one picture that can grow wide and tall, up to a full
sphere. It is plain Kotlin, so it is tested without a phone.

- **Direction:** the motion sensor gives a rough direction for each shot, and matching detail corrects it.
- **Noise:** every shot is merged from a quick burst: 3 to 7 pictures from the 0.6x lens, depending on how dark it
  is. Anything that moves during the burst comes from its first picture alone.
- **Distortion:** the overlaps show how much each lens still bends straight lines, and drawing undoes it.
- **Near things:** a phone held in the hands swings around you, so near things shift against far ones. The app works
  out roughly how near each matched point is, and gently bends the shots so that these points meet.
- **Cuts:** the line where one shot takes over from the next runs where both look the same, not through a railing.
- **Lenses:** the 0.6x shots give reach. The 1x shots replace them wherever they add detail.
- **People:** where two shots from different moments disagree, one of them shows someone in front of the scene. A
  person ends sharply at their outline, while the scene behind them runs on, and that tells which shot to leave out.
  It works for people who walk, start or stop halfway, as long as one shot shows the scene without them.
  Someone who never leaves stays in, in one piece. So does anyone whose background was seen only in part.
- **Real scenes only:** every pixel comes from a real shot. Nothing is generated to fill a gap.

## Build

You need JDK 17 or newer and the Android SDK, with `ANDROID_HOME` set.

```
./gradlew test assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It needs Android 11 or newer.
