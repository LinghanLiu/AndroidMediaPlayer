# AndroidMediaPlayer V1 HTTP Demo: direct playback base

This debug project has its own app ID, `io.github.linghanliu.player.v1httpdemo`, and never replaces another AndroidMediaPlayer package. The initial base is ARM64. It includes the three IJK native libraries byte-for-byte from the earlier FFmpeg 9.1 direct probe, not the old project APK's FFmpeg 3.4 or the probe's unused graphics-core library.

## Build

Use JDK 17, Android SDK platform 36, Android build tools 35.0.0 and Gradle wrapper 8.11.1. On Windows set JAVA_HOME and ANDROID_HOME to those installations, then run:

    .\gradlew.bat :app:assembleDebug

Add --offline if the dependencies are already cached. The output is app/build/outputs/apk/debug/app-debug.apk. Build output is not a device test.

## Local format entry

Open the app and select "Open local file" with the Android document picker. Selection is not restricted to MP4. Content URIs are copied to the app's private cache because this FFmpeg build exposes the file protocol only; large samples need sufficient free cache storage. For an app-readable local filesystem file, call the playback adapter with the absolute path or a file URI. Movie URLs are not accepted. The picker may be missing on some kiosk firmware.

Use the UI, keyboard/remote, or the adapter to test pause/continue and stop. B toggles black; Back clears black if active. Blank is an opaque view over the screen while playback keeps running. The app does not add a mesh, warp, filters, shader or GL draw. SurfaceView is fed through IJK, preferably by the system hardware decoder. "PLAYING" records the IJK rendering-start callback, not actual HDMI output or measured frame rate.

## Adapter seam

`PlayerActivity.getPlaybackController()` supplies the adapter to the host assembly. Commands `play(pathOrUri, LoopMode)`, `pause()`, `resume()`, `stop()`, `seek(positionMs)`, `setVolume(0..1)`, and `setBlank(boolean)` return a command ID immediately and are serialized on the main thread. The ID means queued, not completed. `getState()` returns an immutable snapshot. Listener events include command ID and snapshot and are delivered on the main thread. An HTTP callback must not block that main thread. Invalid or mode-incompatible commands emit ERROR with the command ID without overwriting the active player's phase.

Natural completion for a playlist entry requires `LoopMode.NONE` and is signaled by `COMPLETED`. Let the playlist policy own what happens next. A local single-file entry defaults to `CONTINUOUS`. An embedded IJK continuous-loop optimization is used only for the previously verified 12-second byte-identical sample; other single-file input gets a truthful standard loop fallback reported in `effectiveLoop` and the prepared callback. This is not a promise of seamless audio/video.

## Target checks

Start with MP4/HEVC Main 8-bit 1080p60 plus AAC stereo, then MP4/H.264, same video/audio remuxed to MOV, MKV, and TS, and HEVC Main10 as a separate case. Check visible motion and audible sync at HDMI, named hardware or software path, seek, pause/resume, natural EOF, 3 repeat boundaries, and looping fallback. Use a WebM VP9/Opus or MOV/ProRes negative fixture. This package's compile-time demux/decoder registration alone is not proof of successful playback.

## Cold boot remains a device deployment gate

The base starts manually from its TV launcher icon. It does not register a BOOT_COMPLETED receiver, silently become the default launcher, or autoplay on boot. On stock X98K Android 13, Android still restricts an ordinary background app from bringing a playback Activity forward; a firmware-specific supported startup option or an explicitly approved managed kiosk launch is needed for unattended startup and must be tested on the actual firmware. Do not change the default Home app during this demo.

For a later Android 15+ deployment targeting API 35+, a BOOT_COMPLETED receiver cannot launch a mediaPlayback foreground service. The proposed production route is a managed device launcher or a manufacturer-supported startup mechanism, not an overlay or bypass. Cold-start acceptance: power-cycle with no operator, verify the app is visible and its configured control endpoint is ready, verify no media was started on its own, then remotely start a 1080p60 test clip and verify HDMI motion and audio. Also power-cycle with LAN initially absent and verify the product's documented manual recovery or reconnect behavior without autostarting media.

Official platform references:
- https://developer.android.com/guide/components/activities/secure-bal
- https://developer.android.com/about/versions/15/behavior-changes-15#fgs-boot-completed
- https://developer.android.com/work/dpc/dedicated-devices/cookbook

## Provisioned HTTP mode and loopback lab

The integrated APK adds the INTERNET permission and requires Android API 24+ for HTTP; the X98K's Android 13 is within that range. Default is off. No public or wildcard bind is available.

1. On the device, open AndroidMediaPlayer V1, then **LAN setup**.
2. Local lab only: enter the exact value 127.0.0.1 in both **This device private IPv4** and **Allowed management client IPv4**. In an isolated real deployment, enter the device's assigned private IPv4 and the exact authorized management computer's private IPv4, respectively.
3. Select **Show sign-in token** only when needed. The randomly generated token is displayed locally, never logged, copied into the APK, or passed in a query string. Hide it when done, and select **Start**.
4. For an authorized test with exactly one selected ADB device, forward host port 8080 to device port 8080. Open http://127.0.0.1:8080/ in the host browser and type the token privately. For the second page, use /playlist. Host port and host spelling must match the exact configured origin: do not use localhost or an alternate host port with a 127.0.0.1:8080 device listener.
5. After the lab, remove that specific ADB forward and use **LAN setup > Disable** if the service should not relaunch next time the app is opened. Do not use the HTTP demo on an untrusted or Internet-exposed network; this build does not provision TLS.

HTTP playlist uploads are only evidence that a file was stored. This V1 renderer supports no still image playback. Uploaded/configured stills return a clear attempted-play failure; video format/codec limits remain those of this FFmpeg+RK3528 path. A removed current entry is not forcibly interrupted; its repeat is disabled and it finishes without jumping automatically to another entry for a stale ID.
