# AndroidMediaPlayer V1 c04 integration candidate

This Windows checkout is independent of c02, c03 localhost, c03 TLS and the official Android app. C04 package ID is `io.github.linghanliu.player.v1httpc04`, code 5, ARM64 and Android API 26+. No hardware activation feature is provisioned in this candidate. No automatic playback or network listener starts on application launch.

## Changes tested separately from deployment

- Player settings own the four repeat modes (list, single, returnFirst, custom) and customNext rules. Playlist stores stable entry IDs, media IDs and order only. They use independent optimistic revisions; after a successful write, the playback owner reconciles native single-item mode. Natural EOF reads an atomic playlist/settings snapshot and refuses stale old-player callbacks. A temporary local file selected outside the playlist plays once unless the device setting is single, and never launches an unrelated playlist entry.
- A MediaHold keeps a managed file protected through IJK runtime ownership and ends after actual native release or a cancelled/failed opening. Removing a playlist reference is not authorization to delete the active source. Storage figures are reported by the media store for the actual app filesystem and do not measure a different user drive. Uploads do not add media to the playlist.
- Browser preview requests are authorized and opt-in on the browser. A valid request schedules at most one actual PixelCopy operation per second and does not make a periodic Android render loop. It samples only the foreground SurfaceView's video, only during active rendered playback, and sends JPEG quality 65 with longest side no more than 640px. Encoding runs off the UI thread. In-flight protection covers PixelCopy and encoding. Blank/paused/seek-pending/stopped playback, a stale generation, a detached Surface, near-black unverified samples, and frames older than two seconds do not produce a verified image. A deliberately black video may consequently show no verified preview. No sound, MediaProjection, raw screen capture, project GL, or claim of real-time/HDMI transport.
- For HTTPS, use the operator-provisioned PKCS#12 workflow inherited from c03 TLS (explicit exact private peer, exact DNS/IP SAN, TLS 1.2/1.3, password and file not persisted). The independent disposable HTTP lab option only binds and accepts loopback. Actual trusted HTTPS and PixelCopy output require Android device acceptance; compile or desktop simulations do not prove them.

## Build

Use JDK 17, Android SDK platform 36 and Gradle 8.11.1. Set JAVA_HOME and ANDROID_HOME, then run:

    .\gradlew.bat --offline :app:assembleDebug

In an authorized later X98K session, use a known visibly moving 1080p test sample. After logging in, verify preview off at first, enable it, observe genuine distinct images and timing, then confirm pause, blank, seek, stop, background and switching sources do not display stale images. Check returnFirst and a genuinely nonsequential custom edge. Compare library storage and actual hold conflict. Do not infer a working physical HDMI or sound path from an HTTP image.
