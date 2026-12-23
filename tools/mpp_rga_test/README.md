# X98K MPP Decode Only probe

Standalone Android ARM64 test; not linked into the AndroidMediaPlayer app.
Use the V2.3 worktree's Gradle wrapper with local SDK 36 / JDK 17:

    .\gradlew.bat -p tools/mpp_rga_test/android :app:assembleDebug --offline

A launch by itself does not start MPP. After the operator authorizes using
the X98K, install the separate APK and press Run, then inspect log tag MPP23
and its private files/last_result.json. Leaving the activity requests a stop.
The app does not submit RGA, use EGL, draw decoded frames, or copy them via CPU.
Only the original compressed asset is copied to its own cache and verified.

For native rebuild see scripts/build-native.sh: Linux with CMake, GNU Make,
Android NDK r27d, pinned [MPP source (Apache-2.0)](https://github.com/rockchip-linux/mpp/tree/9b56348cc61393c84662e6d6dd78feae67773a36)
and [FFmpeg 9.1 source/archive](https://ffmpeg.org/releases/ffmpeg-9.1.tar.xz).
The FFmpeg static build is configured LGPL without enabled GPL or nonfree components;
preserve these source references and provide the applicable license and relinking
materials before redistributing the test binaries. Do not copy vendor private libraries.
No device calls are performed by the build script.


Device build diagnostic modes (phase extra, defaults to Decode Only): 1 imports and releases RGA handles;
2 additionally scales NV12 to 1920x1080 (limited pixel checks); 3 only queries EGL extensions.
All require tapping Run. No mode replaces or starts the official player. The supplied ARM64 JNI
binary was linked with the static Rockchip AndroidNdk librga from airockchip/librga commit
2b32edcb97b601b25683e2941d888c8515da6d55, archive SHA-256
93571910e829873cfe9821a7e9172d584b2ecae7665a92d8d206e3a1ada18bc2.
Supply that SDK as the optional fifth argument to scripts/build-native.sh to reproduce RGA modes.
