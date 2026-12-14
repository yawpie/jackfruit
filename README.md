# Maple Connect

Maple Connect is an Android remote for Maple Desktop on the same local network. Your PC plays the
music and holds the queue. Android shows the current song, play/pause state, upcoming songs, and
recent queue history. While the remote is open, it refreshes the desktop state about once per second.

## Start the bridge

Open Maple Desktop and follow the [bridge setup](bridge/README.md). The bridge prints a pairing QR.
Scan it within five minutes. If you restart the bridge, pair again with the new QR.

## Build and pair Android

Use JDK 17 or newer and Android SDK Platform 36. The app supports Android 7.0 or newer.
Set `ANDROID_HOME` to your Android SDK location or open the repository in Android Studio.

```powershell
.\gradlew.bat :android:assembleDebug
adb install -r android/build/outputs/apk/debug/android-debug.apk
```

You can also install the debug APK directly on your phone. Open **Maple Connect**, tap
**Pindai QR**, and allow camera access. Scan the code shown by the bridge while both devices
are on the same network.

Tap **Putar**, **Jeda**, or **Berikutnya** to control the desktop. Use **Tambah** to queue the
best song match at the end of the queue or after the current song. Enable **Cari di koleksi lokal PC**
to search the desktop's local library. Changes made directly in Maple Desktop appear on the phone
on the next refresh.

**Lepas perangkat** clears the pairing on Android. To revoke access at the PC and issue another
pairing QR, stop and restart the bridge.
