# X98K 4K60 V2: short-run measurements

All runs used the same 3840×2160/60 HEVC Main clip and 1920×1080/60 box output.
FPS is the SurfaceFlinger layer presentation rate. Black frames are not a playback pass.
A–I refer to the A/B matrix; the latest retests replace earlier rows. These runs do not certify 60 minutes.

| Case | Input | MSAA requested/actual | Synchronization | Moving video | Present fps | Interval P95 ms |
|---|---|---:|---|---|---:|---:|
| A (initial) | IMAGE_READER | 4/4 | GL_FINISH | yes | 26.574 | 66.693 |
| B (buffer-id) | IMAGE_READER | 4/4 | GL_FINISH | yes | 28.074 | 67.035 |
| C (final) | IMAGE_READER | 4/4 | EGL_FENCE | yes | 9.158 | 149.792 |
| D (initial) | SURFACE_TEXTURE | 0/0 | BUFFER_QUEUE | no | 59.947 | 17.398 |
| E (initial) | SURFACE_TEXTURE | 0/0 | BUFFER_QUEUE | no | 59.667 | 17.36 |
| F (initial) | SURFACE_TEXTURE | 2/0 | BUFFER_QUEUE | no | 59.86 | 17.071 |
| G (initial) | SURFACE_TEXTURE | 4/4 | BUFFER_QUEUE | no | 19.832 | 66.671 |
| H (initial) | IMAGE_READER | 0/0 | GL_FINISH_FALLBACK | yes | 28.387 | 66.683 |
| I (initial) | IMAGE_READER | 2/0 | GL_FINISH_FALLBACK | yes | 28.691 | 66.727 |
| J (final) | IMAGE_READER | 4/4 | EGL_FENCE | yes | 9.28 | 133.744 |
| K (buffer-id) | IMAGE_READER | 4/4 | GL_FINISH | yes | 29.025 | 66.617 |
| L (final) | IMAGE_READER | 0/0 | EGL_FENCE | yes | 24.189 | 83.128 |

## Findings

- No tested visible configuration reached the 4K60 goal. SurfaceTexture at 0× almost reaches 60 presents/s but has black video in screen validation. Requested 2× selected 0× on this unit.
- In the original ImageReader baseline, the median per-second averages for glFinish and import were about 19–20 ms and 10–12 ms. The buffer-ID cache created real hits but did not demonstrate repeatable end-to-end improvement. It stays opt-in.
- On the active EGL fence path there is no per-frame glFinish, but the visible frame rate fell, even after removing redundant glFlush. Leave fences disabled by default. This is an observed driver/pipeline regression, not proof of a specific internal GPU stall.
- Before further micro-optimization, test a hardware scaler producing GPU-readable 1080p buffers from the 4K hardware decode, and validate moving output plus exact timing. Do not count a source transcode as 4K input.

## Control regression

- pause_resume: yes
- edit_grid_saves_63_points: yes
- brightness_save: yes
- stop_then_restart: yes
- activity_restart_restores_grid: yes
- alternate_4k30_clip: yes
- production_grid_unchanged: yes

## Build and scope

- Offline :app:assembleDebug succeeded after source milestones. ARM64 only on this branch; tested on the X98K.
- V2 app is side-by-side; the production app and user grid were not modified.
- The 10/30/60-minute gate is separate from this short-run report.

## File categories

- Playback: PlayerActivity.java, PlaybackEngine.java, IjkLoopPolicy.java.
- Rendering: WarpGLView.java, WarpGrid.java, FusionConfigStore.java.
- Input and ownership: Rk3528VideoInput.java, HardwareBufferVideoInput.java, ImageRetirement.java, HardwareTextureCache.java, BufferId.java, input/*.java.
- Readout: performance/*.java and tools/benchmark_x98k.py, tools/smoke_x98k.py.
- Native/build: app/build.gradle, AndroidManifest.xml, app/src/main/cpp, app/src/main/jniLibs/arm64-v8a.
