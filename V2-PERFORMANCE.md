
# X98K: 4K60 warp performance branch

This worktree builds separate package io.github.linghanliu.player.v2.
It never overwrites io.github.linghanliu.player (the installed 1080p app).
The bundled reference file is a 720-frame HEVC Main 3840×2160/60 clip;
the box is tested at 1920×1080/60 output. The ARM64 IJK libraries bundle
FFmpeg 9.1; Gradle consumes them as build inputs rather than recompiling FFmpeg.
The optional tiny buffer-ID bridge is in app/src/main/cpp/buffer_id.c.
The packaged ARM64 library was built with Android NDK r27d, target
aarch64-linux-android31; no new dependency is used. The source can be
rebuilt using the NDK CMake toolchain or directly with:

    aarch64-linux-android31-clang -fPIC -shared -O2 -Wl,--no-undefined -Wl,-soname,libamp_bufferid.so buffer_id.c -landroid -o libamp_bufferid.so

Put the rebuilt library in app/src/main/jniLibs/arm64-v8a. If unavailable,
the traditional EGLImage import still works. The Java HardwareBuffer.getId
is absent on this Android 13 image; the supported NDK entry point supplies
the cache identity instead.

## Architecture audit

- IJK configures MediaCodec natively using the existing prepare/Surface path.
  ExoPlayer and the platform player remain available. The verified reference
  file retains the existing IJK repeat-one timestamp policy; arbitrary debug
  clips use normal looping.
- On RK3528, ImageReader uses PRIVATE buffers and video-encode/GPU sampling
  flags to select GPU-readable output. Image acquisition and the EGLImage
  import run on the GL thread. Java holds the previous Image until GPU
  sampling completes; texture or EGLImage release alone does not prove safety.
- Optional EGL fence retirement polls without blocking, caps the pending
  queue at two, and falls back to glFinish on error/timeout. Optional
  Android 13 texture reuse additionally checks the producer fence.
- SurfaceTexture uses Android BufferQueue synchronization and provides the
  UV transform and timestamp. A high notification or present rate does not
  mean nonblack video.
- Both inputs use the same external OES shader. VBO/IBO are cached; the
  normal grid remains 8×6 with 63 points and 96 triangles. FusionConfigStore
  and edit controls are unchanged. Benchmark-only mesh bypass is not the
  same operation as hiding the overlay. No extra FBO or render pass was added.
- EGL picks exact 0/2/4 samples with safe fallback; measured sample count,
  not the request, is reported.

## Build and test

On Windows with SDK 36, JDK 17 and cached dependencies:

    .\gradlew.bat :app:assembleDebug --offline

Use --ez performance true on the test Activity for PlayerPerformance
Logcat and app-private files/player-performance.jsonl. Select
--es video_input IMAGE_READER or SURFACE_TEXTURE. The --ez gpu_fence true,
--ez texture_cache true and --ei msaa 0|2|4 controls are independent.
--ez benchmark true selects IJK and hides overlays; --ez mesh_bypass true
is only active in benchmark mode. Debug-only --ez test_ijk true selects
IJK with normal controls. --es test_clip alternate.mp4 selects a fixture
already under the test package's private files/testclips directory.

    python tools/benchmark_x98k.py --adb ADB_EXE --serial SERIAL --output test-results/local/ab --cases ABCDEFGHI --seconds 20

A/B/C compare bypass/grid/fence at requested 4× on ImageReader. D/E/F/G
compare SurfaceTexture bypass/grid and MSAA 0/2/4 requests. H/I use
ImageReader fences at 0/2. J/K/L are texture reuse experiments. The host
records moving color checks, requested/actual MSAA, presentation timestamps,
gaps and resource samples. Use the actual display mode, including 59.94 Hz
when applicable, rather than assuming that its refresh rate is exactly 60.

For a continuous run select a single validated case with --seconds 3600
--checkpoints 600,1800,3600. The test records each milestone and restores the
production app after normal completion. If a user switches away, the run
stops instead of reclaiming foreground. The separate smoke test covers
pause/resume, stop/restart, grid edits, activity restart and a second local clip.

## Metrics and limitations

CPU submission time includes driver stalls; it is not GPU execution time.
IJK engine FPS counters do not identify separate MediaCodec enqueue/dequeue
timings. The packaged IJK library does not expose per-frame codec callbacks
or MediaCodec.getMetrics to Java. The number of owned Images is not the
producer queue depth. Unavailable raw codec, GPU timer/utilization, clock
and direct SwapBuffers metrics are labeled as such. Presentation FPS is
measured with SurfaceFlinger timestamps, and captured motion is a compositor
check, not an HDMI capture. An 18–20 second run is not a stability pass.
