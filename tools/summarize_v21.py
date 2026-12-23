from pathlib import Path
import json
ROOT=Path(__file__).resolve().parents[1]
DATA=ROOT/'test-results/local/device'
def js(p):
    try:return json.loads(p.read_text(encoding='utf8'))
    except (OSError,ValueError):return {}
reports=[(label,js(DATA/dir/'summary.json').get('results',[])) for label,dir in [
    ('short','short'),('qualification','rga-app'),('300-second target','five-minutes')]]
lines=['# V2.1 X98K hardware-downscale results','',
'## Verdict','',
'No pre-GPU 1080p hardware resize path qualified on this stock unit. The original HEVC Main 3840x2160/60 asset, the IJK primary decoder, 1080p60 display mode, and the existing grid / 4x MSAA were kept. No file transcode or software resize was substituted.','',
'## Device and codec','',
'- Device Tree: rockchip,rk3528-evb1-ddr4-v10 / rockchip,rk3528; X98K, arm64. Android 13, BSP build eng.xml.20250227.213336, Linux 5.10.157.',
'- Observed IJK FFmpeg 9.1 with Rockchip c2.rk.hevc.decoder. In the existing IJK native path the framework MediaCodec is configured on the consumer Surface; V2.1 did not create a second codec.',
'- Existing IJK uses the Android default SCALE_TO_FIT. This specifies Surface rendering behavior, not allocation size; [MediaCodec](https://developer.android.com/reference/android/media/MediaCodec.html#setVideoScalingMode(int)). Video producers can override [SurfaceTexture default buffer size](https://developer.android.com/reference/android/graphics/SurfaceTexture#setDefaultBufferSize(int,int)).','',
'## True buffers, image and RGA','',
'- ImageReader requesting 1920x1080 still acquired an Image and HardwareBuffer at 3840x2160; crop covered the full frame. Measured native stride was 3840 pixels in a sample of the corresponding 4K hardware output, buffer format code 0x15. Private Image planes are not exposed; no UV byte stride or proven memory modifier is inferred.',
'- SurfaceTexture received frames and updateTexImage progressed on the GL thread, but two compositor samples were black even after requesting 1920x1080. Public SurfaceTexture API did not expose the actual producer allocation. Incompatible decoder/gralloc output is a lead; the exact modifier and root cause were not established. On RK3528 this mode now requires an explicit benchmark-only opt-in or falls back to ImageReader.',
'- /dev/rga exists and app code could open it; driver v1.2.25. Both vendor ABIs export librga 1.9.2, including AHardwareBuffer import/wrap. A normal APK cannot dlopen that vendor library in its classloader namespace on this firmware. The [official Android NDK SDK binary](https://github.com/airockchip/librga/tree/2b32edcb97b601b25683e2941d888c8515da6d55/libs/AndroidNdk) has fd import, but does not export the AHardwareBuffer import/wrap functions. No supported end-to-end import was established; no RGA blit was performed and the optional probe safely retained original GPU input.',
'- Vendor app/HAL/service integration exposing a supported buffer-sharing bridge is a future path, not a validated feature. The independent RGA node/library presence alone is not a performance result.','',
'## Benchmarks','',
'All visible cases use the same 4K60 input and 1080p60 mode. B bypasses warp but keeps the same GL input and 4x MSAA. C requests the smaller consumer and still samples a 4K allocation. D is black and gets no playback FPS credit. E is only namespace qualification with a fallback, not RGA performance.','',
'| run | case | consumer request | measured GPU input | moving color | presented FPS | P95 ms | median app CPU (% of one core) |',
'|---|---|---|---|---|---:|---:|---:|']
for label,rows in reports:
  for row in rows:
    fr=row['surface_flinger']; b=row['buffer']
    size=b.get('gpu_input_size') or (str(b['hardware_buffer_width'])+'x'+str(b['hardware_buffer_height']) if isinstance(b.get('hardware_buffer_width'),int) else 'unavailable')
    lines.append('| {} | {} | {} | {} | {} | {} | {} | {} |'.format(label,row['case'],row.get('consumer'),size,row['screen_visible'],fr.get('fps','unavailable'),fr.get('p95_ms','unavailable'),row.get('process_cpu_pct_one_core_median','unavailable')))
end=js(DATA/'five-minutes/finished.json')
smoke=js(DATA/'smoke-v21.json')
lines+=['','App CPU availability is as shown; GPU utilization, actual swap call time, per-buffer codec output/metrics, and RGA processing time are unavailable. IJK engine FPS and SurfaceFlinger presentation FPS are not interchangeable.']
lines+=['','Timed comparison process: '+(str(end) if end else 'in progress or not yet recorded')+'.',
        'A 30-minute candidate run was not warranted: none demonstrated GPU-readable hardware-scaled 1080p.',
        'Control regression: '+(str(smoke) if smoke else 'not yet recorded')+'.','',
        '## Build and modified files','',
        'Offline Gradle assembleDebug succeeds. APK: app/build/outputs/apk/debug/app-debug.apk. Test package io.github.linghanliu.player.v21 is isolated from V2 and production.',
        'Changes: app/build.gradle and AndroidManifest (unique test build); PlayerActivity / WarpGLView (request routing only); Rk3528VideoInput / HardwareBufferVideoInput (consumer request and measured dimensions); PlayerPerformanceMonitor (readout); DownscaleNative, app/src/main/cpp and ARM64 probe (public NDK stride / app access); tools/benchmark_v21.py, tools/smoke_v21.py and this report generator.',
        'WarpGrid, shaders, production APK and production grid data were not changed. Experiments are selected on Activity restart, not hot-switched in a running decoder.']
(ROOT/'V2.1-HARDWARE-DOWNSCALE-RESULTS.md').write_text('\n'.join(lines)+'\n',encoding='utf8')
