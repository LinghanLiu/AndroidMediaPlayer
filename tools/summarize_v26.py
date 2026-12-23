import json
import statistics
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
BASE=ROOT/'test-results'/'local'
OUT=ROOT/'V2.6-RESULTS.md'
SETS=['edge-matched','p0','p0-followup','soak/120s-3runs','soak/300s-1runs']
def read(p):
    try:return json.loads(p.read_text(encoding='utf8'))
    except (FileNotFoundError,ValueError):return {}
def num(x):
    return format(x,'.2f') if isinstance(x,(int,float)) else 'n/a'
out=["# AndroidMediaPlayer V2.6 / X98K benchmark",
     "",
     "Independent debug application io.github.linghanliu.player.v26; the production APK, calibration and firmware were not changed.",
     "Original 3840x2160 HEVC Main 60 file SHA-256 b87bfaa0280482cf640194d22d3ca8bf57572953c42defcc593816e9ca584e26; 1920x1080/60 mode; official 8x6 cells (63 points). T07 is a separate same-content 1080p HEVC diagnostic re-encode with visible crop 1920x1080; allocation dimensions may be padded.",
     "",
     "## How to read this report",
     "",
     "- Visible FPS below = SurfaceFlinger video layer timing with two post-timing moving-color observations and no lost timing windows. It is not physical HDMI unique-frame throughput. Static, solid-color and offscreen cases never qualify as playback. The source-PTS counters are GL-side, before composition; positive gaps can include intentional ImageReader skipping, and missing timestamps and loop boundaries are not counted.",
     "- The initial T02/T03/T04 used repeated opaque draws and a single glFinish per batch. Do not use their batch figures: the tiled driver could discard draws that are cleared before observable use. Follow-up drains each draw separately and reports serialized GL/driver service throughput, not true independent GPU time or physical output.",
     "- T08/T09 are drawing into an FBO in the same GLSurfaceView render thread, which still swaps a black window. Follow-up forces the diagnostic target to materialize with one blocking pixel read per draw. This is NOT a pure pbuffer/swap-isolation comparison, and its extra synchronization cannot be attributed to fill rate alone.",
     "- Cache percentage is cached binds divided by cached plus newly imported buffer binds. This is not a count of distinct buffer IDs or GPU execution time. P95/P99 app timings are upper bounds from time buckets.",
     "",
     "## Raw run index", ""]
for name in SETS:
    folder=BASE/name
    record=read(folder/'summary.json')
    restore=read(folder/'restore.json')
    if not record:
        out.extend([f"### {name}","Not yet recorded.",""]);continue
    out.extend([f"### {name}","",
      "| Case | Actual video allocation | Visible layer FPS | Raw layer FPS | Time P95 ms | Decode est. | New latches/s | Completed static draws/s | Import CPU ms avg | Cache hit | Render PTS new/repeat/gaps |",
      "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|"])
    for r in record.get("rows",[]):
        t=r.get("total",{}); m=r.get("med",{}); pr=r.get("present") or {}; rp=r.get("raw_present") or {}
        h=t.get("texture_cache_hits",0); i=t.get("egl_images_created",0)
        mode=r.get("case"); batch=None if name=="p0" else r.get("batch_completed_fps")
        c=str(round(100*h/(h+i),1))+"%" if h+i else "n/a"
        pts="/".join(str(t.get(k,"n/a")) for k in ("video_draw_new_pts","video_draw_repeat_pts","source_pts_gap_frames"))
        fs=[mode or "-",r.get("dimensions") or "n/a",num(pr.get("fps")),num(rp.get("fps")),num(pr.get("p95_ms")),
            num(m.get("ijk_engine_decode_fps")),num(m.get("frames_latched_per_sec")),num(batch),
            num(m.get("image_import_avg_ms")),c,pts]
        out.append("| "+" | ".join(fs)+" |")
    if name.startswith("soak"):
        out.extend(["","| Run | Window s | Valid app samples | Long gaps >=100 ms | Max gap ms | Thermal status (median) | Native heap (sample median) |","|---|---:|---:|---:|---:|---:|---:|"])
        for r in record.get("rows",[]):
            pr=r.get("present") or {}; m=r.get("med",{}); ct=r.get("controls",{})
            fs=[r.get("run"),num(ct.get("timed_span")),r.get("app_samples","n/a"),pr.get("ge100ms","n/a"),num(pr.get("max_ms")),m.get("thermal_status","n/a"),m.get("native_heap_bytes","n/a")]
            out.append("| "+" | ".join(str(x) for x in fs)+" |")
    out.extend(["", "Restoration: "+(str(restore) if restore else "not yet verified")+".", ""])
out.extend([
    "## Attribution and ship decision","",
    "- The matched 0x comparison keeps the exact same shader fringe and enables the cache on both paths. Java GL_FINISH achieved 26.84 and 27.36 FPS; NDK asynchronous release achieved 36.36 and 36.43 FPS. Both had 163/208 partially covered pixels by scanline sample on the original side. This attributes the improvement to the consumer/synchronization path as a package, not simply to the fringe or a fence in isolation.",
    "- Native per-frame import includes client-buffer lookup, EGLImage creation, bind, EGLImage destruction and possible GL texture create/delete/state setup. The 8-slot texture cache already exists; short matched native runs hit only about 5% even though a comparable Java cache hit about 28-32%. Native aggregate import was about 12.5 ms CPU-side; Java cached aggregate was about 8.8-9.0 ms, followed by about 23 ms in blocking glFinish. Add separate per-call and unique-ID measurements before deciding cache capacity; possible driver waiting is mixed into call times.",
    "- Fixed diagnostic draws/s: 1080p RGBA 150.30, 4K RGBA 91.39, one held 4K decoded OES buffer 47.30. The OES result is serial and still includes driver synchronization, so it cannot isolate YUV conversion, memory contention or GPU execution. The static RGBA result rules out the 63-point geometry by itself as the 36 FPS ceiling on this fixture.",
    "- T08/T09 fixed FBO latches/s: 32.84 at 720p and 26.50 at 1080p, both passed FBO readback. These values contain the forced readback wait and are diagnostic only. Full-quality window output was 36.08-36.91 FPS on the original 4K source. T07 with the 1080p source was 60.00 video-layer FPS with moving-color checks. The one-sample 4K test was 37.21; changing just that shader is not enough.",
    "- SurfaceTexture isolation: a synthetic RGB Canvas producer produced nonblack OES output in both post-test screenshots (same color signature, so do not count them as distinct pattern phases). The 1080p HEVC decoded source showed motion/color at 53.70 layer FPS; the original 4K source gave about 59.75 layer presents with black readback. The 4K codec-output/consumer/driver boundary is still suspect; exact allocation modifier or format mismatch is not proven. Do not promote that mode based on its timing.",
    "- Steady GL shader submission is not GPU execution time. No GLES disjoint timer query was exposed; EGL_ANDROID_get_frame_timestamps is advertised but per-surface event support and timing capture were not implemented here. Raw composition dumps, where present, are read-only snapshots, not proof that a particular video frame took a specific HWC composition path. EGL swap, DDR contention and YUV conversion are not individually quantified.",
    "- T05 is a basic OES sample without coverage/brightness multiplication, not a quality candidate. SOLID retains incoming video acquisition and import but removes texture sampling and does not show the video. T07 tests the smaller decoded source with the full shader, not the requested final 4K input route.",
    "- Keep original production unchanged. V2.6 keeps the V2.5 analytic-edge candidate as a reference; no new settings change, firmware change, pixel copy or filter downgrade is proposed for production. Do not claim stable 60 FPS on the 4K source or an absolute hardware ceiling. A numbered HEVC clip viewed/captured through the actual output is still needed to verify unique physical HDMI frames.",
    "",
    "## Quality and lifecycle boundaries",
    "",
    "- Verified fringe coverage of the tested slanted boundary and nonblack dynamic color, not perceptual equivalence for every grid. The video sampler remains GL_LINEAR. The optional highp adaptive filter is unavailable on this GPU; moving fine stripes or a checkerboard inside strongly compressed cells, brightness/black ramps, unusual folded/concave grids and color error against a reference remain unqualified.",
    "- T04 retains the acquired AImage until sampling stops and preserves its release fence; the same buffer is intentionally reused and is not playback. Native reuses the cached texture by AHardwareBuffer_getId, not FD; EGL-backed texture retains the backing allocation. Stable distinct buffer cardinality and immediate eviction at AImageReader buffer removal were not measured. If adding that listener, enqueue cache invalidation on the EGL owner thread, retain valid backing references, and unregister/drain callbacks on reader destruction. Check Seek, source/context changes, and fallback safety before adopting changes.",
    "- Five-minute run: the logcat ring no longer contained the startup shader marker when collected; the original JSON boolean denotes marker detection only. The same installed APK and explicit analytic-AA mode were used; each post-timing screenshot had 163/208 partially covered edge scanlines (the hard no-AA control measured 0/208). The updated long-run tool separately retains the startup log.",
    "- Foreground and package/grid checks are per-session; a long run is useful evidence but is not a resource-leak or physical display certification. Raw logs, medians, chroma signatures and presentation timestamps are kept locally by the benchmark tools.",
    "",
    "## Rebuild and reproduce",
    "",
    "From V2.6 use the Gradle wrapper 8.11.1 with JDK 17 and Android SDK 36: gradlew.bat --offline :app:assembleDebug. The APK is app/build/outputs/apk/debug/app-debug.apk. Native source and prebuilt NDK r27d library are included; see V2.5-GPU-RESULTS.md for the native compiler invocation.",
    "Run tools/benchmark_v26_edge_matched.py, tools/benchmark_v26_p0.py, then the selected P0 follow-up cases T02 T03 T04 T08 T09 ST_CANVAS. Long runs use tools/benchmark_v26_soak.py 120 3 and then 300 1. Scripts require explicit access to X98K and keep backups/hashes of the official APK and grid; do not run them concurrently.",
    "",
    "See V2.6-HARDWARE-DOWNSCALE.md for the MediaCodec / MPP / RGA gate."
])
OUT.write_text("\\n".join(out).replace("\\n","\n")+"\n",encoding="utf8")
