# Vuya

A video player for Samsung phones in a Gear VR headset. It plays videos from your phone, an SD card, or other devices on your home network, and shows them in VR: regular flat video, 3D, 180° and 360°.

Vuya works out the video type for you. If it guesses wrong, change it in Settings while the video plays. It remembers your choice for that video.

## VISIT HERE FIRST

https://gearvr.net/

This tells you how to enable the gearvr on supportedd phones even though meta keeps trying to brick the device.

## Set up

You need these installed on your computer: the Android SDK (with NDK 28.2.13676358 and CMake 3.22.1), JDK 17 or newer, `meson` and `ninja`, and the Oculus Mobile SDK 1.26.0.

1. Build the video tools. This downloads what it needs and takes a few minutes:

   ```bash
   ./scripts/build-ffmpeg.sh
   ```

2. Create a file named `local.properties` in the Vuya folder that tells it where the SDKs are:

   ```properties
   sdk.dir=/home/you/Android/Sdk
   ovr.sdk.dir=/home/you/SDKs/ovr_sdk_mobile_1.26.0
   ```

3. Get your phone's ID by connecting it to your computer and running `adb shell getprop ro.serialno`. Generate a signature file for that ID on the Oculus developer site and put it in `app/src/main/assets/` (for example `app/src/main/assets/oculussig_0123456789abcdef`). Without it, Gear VR won't run Vuya unless developer mode is on in the Gear VR service.

4. Build the app. If your default JDK is older than 17, point `JAVA_HOME` at a newer one:

   ```bash
   JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew assembleDebug
   ```

5. Install it on the phone:

   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

## Start watching

1. Open Vuya on the phone. Allow storage access when asked. If you said no, turn it on under Settings > Apps > Vuya > Permissions > Storage.
2. Launch the app from the home screen.
3. In the left sidebar, pick "This phone" or an SD card to find videos stored there. Servers on your home network show up automatically.
4. Look at a video and tap the headset touchpad to play it (controller untested).

## Connecting to a computer or NAS

Servers on your network usually appear in the sidebar by themselves. If one asks you to sign in, choose "Sign in…" and fill in the form.

If a server doesn't appear, choose "Add SMB server" at the bottom of the sidebar. Type with the on-screen keyboard. For an NFS server, pick NFS at the top of the form and enter the host and the export path (for example `/volume1/video`). NFS servers are never found automatically, and the server has to allow connections from non-privileged ports and let anyone read the files.

Choose "Rescan network" in the sidebar after any change.

## Controls

You point by looking, or with the Gear VR Controller if you have one.

**Browsing**

- Tap the touchpad, or pull the trigger: open the item you're looking at
- Slide a finger on the touchpad: scroll
- Back: go up one folder

**While a video plays**

- Tap: show or hide the control bar (volume, audio and subtitles, play/pause, skip, seek bar, Settings)
- Swipe: jump forward or back 15 seconds
- Back: stop and return to the browser
- Recenter button: waits 2 seconds, then centers the view wherever you're facing

Vuya remembers where you stopped. Start the video again and it offers to continue from there.

## Good to know

- Very large videos, like 8K 360°, are too much for these phones.
- 4K AV1 video won't play on any Gear VR phone. 1080p AV1 works on the faster ones.

## Credits

Vuya is built on these projects. Thanks to everyone who works on them.

- [FFmpeg](https://ffmpeg.org/) 7.1.5 reads and decodes the videos, audio and subtitles, and makes the thumbnails. LGPL 2.1 or later. It is included as shared libraries, built from the unmodified source by `scripts/build-ffmpeg.sh`.
- [dav1d](https://code.videolan.org/videolan/dav1d) 1.5.4, by VideoLAN, decodes AV1 video on phones without an AV1 hardware decoder. BSD 2-clause.
- [KDE Breeze icons](https://invent.kde.org/frameworks/breeze-icons) provide every icon in the app. LGPL 3; see `app/src/main/assets/icons/COPYING-ICONS`.
- [jcifs-ng](https://github.com/AgNO3/jcifs-ng) connects to SMB (Windows and NAS) shares. LGPL 2.1.
- [nfs-client-java](https://github.com/EMCECS/nfs-client-java), by Dell EMC, connects to NFS servers. Apache 2.0. It brings [Netty](https://netty.io/) 3 (Apache 2.0), [Apache Commons Lang](https://commons.apache.org/proper/commons-lang/) (Apache 2.0) and [SLF4J](https://www.slf4j.org/) (MIT).
- The [Oculus Mobile SDK](https://developer.oculus.com/downloads/package/oculus-mobile-sdk/) 1.26.0 (VrApi) runs the VR display, head tracking and controller input. Oculus SDK License; not included here, download it yourself.
