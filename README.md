# Jackfruit

Jackfruit is an Android remote for Sonora on the same local Wi-Fi network. Your PC plays the
music and holds the queue. Android shows the current song, play/pause state, upcoming songs, and
recent queue history. The Kotlin and Compose client refreshes desktop state about once per second
while open or streaming.

## Listen on your phone

Start playback on Sonora, then enable **Dengarkan juga di HP** in Jackfruit. The switch appears
when Sonora's built-in server has a local audio output. The standalone CLI bridge and older
servers support remote control only. Playback continues in the background with Android media
controls. Turn the switch off to stop phone audio while keeping the desktop playing.

Sonora sends live stereo PCM over the paired HTTPS connection. Phone audio trails the PC by
the network and playback buffer. Lower Sonora's volume to hear just the phone. Seeking, pausing
and changing songs affect both devices. Sonora must stay open.

## Pair with Sonora

Open **Sonora** on your PC, open the account menu and choose **Jackfruit** (or go to
**Settings → Playback → Jackfruit**), then click **Pair phone**. Sonora displays a single-use
pairing QR valid for five minutes. Keep the QR private while it is active.

If you prefer running a standalone CLI bridge instead of Sonora's built-in pairing UI, follow the
[CLI bridge setup](bridge/README.md).

## Build and pair Android

Use JDK 17 or newer and Android SDK Platform 36. The app supports Android 7.0 or newer.
Set `ANDROID_HOME` to your Android SDK location or open the repository in Android Studio.

```powershell
.\gradlew.bat :android:assembleDebug
adb install -r android/build/outputs/apk/debug/android-debug.apk
```

You can also install the debug APK directly on your phone. Open **Jackfruit**, tap
**Pindai QR**, and allow camera access. Scan the QR shown by Sonora (or the bridge) while both
devices are on the same Wi-Fi network.

Use a Sonora build with Jackfruit queue selection and seeking. Tap a song in either queue section
to play it, or use the previous, play/pause and next controls. Drag the progress bar to seek once
the duration is available. Use **Tambah** to queue the best
song match at the end of the queue or after the current song. Enable **Cari di koleksi lokal PC**
to search Sonora's local library. Changes made directly in Sonora appear on the phone on the next
refresh.

**Lepas** clears the pairing on Android. To revoke access from the PC and issue another
pairing QR, click **Disconnect** in Sonora (or stop and restart the bridge).
