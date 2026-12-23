package io.github.linghanliu.player.performance;

import android.content.Context;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;
import java.util.concurrent.atomic.AtomicLongArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class PlayerPerformanceMonitor implements AutoCloseable {
    public static final int NOTICE=0, ACQUIRE_ATTEMPT=1, ACQUIRE_OK=2, EGL_CREATE=3, EGL_DESTROY=4,
        DRAW=5, ACQUIRE_NS=6, IMPORT_NS=7, FINISH_NS=8, VERTEX_NS=9, SUBMIT_NS=10, UPDATE_NS=11,
        FENCE_POLL_NS=12, FENCE_FALLBACK=13, RING_FULL=14, FENCE_FALLBACK_NS=15, TEXTURE_CACHE_HIT=16, PRODUCER_FENCE_PENDING=17;
    private static final String[] LABELS={"frame_notifications","image_acquire_attempts","frames_latched",
        "egl_images_created","egl_images_destroyed","gl_draws","image_acquire","image_import","gl_finish",
        "vertex_update","gl_cpu_submit","surface_texture_update","fence_poll","fence_fallbacks","ring_full_waits",
        "fence_fallback","texture_cache_hits","producer_fence_pending"};
    public final boolean enabled;
    private final AtomicLongArray counts=new AtomicLongArray(LABELS.length);
    private final AtomicLongArray nanos=new AtomicLongArray(LABELS.length);
    private final AtomicLongArray maxima=new AtomicLongArray(LABELS.length);
    private final long[] oldCounts=new long[LABELS.length], oldNanos=new long[LABELS.length];
    private final PowerManager power;
    private HandlerThread thread;
    private Handler handler;
    private PerformanceReport report;
    private volatile boolean closed;
    private volatile long pts;
    private volatile int ownedImages=-1;
    private volatile int eglSamples=-1, eglSampleBuffers=-1;
    private volatile String input="unavailable", sync="unavailable", format="unavailable",
        engine="unavailable", decoder="unavailable", error;
    private volatile float engineDecodeFps=-1, engineOutputFps=-1, refresh=-1;
    private long lastNs,lastCpu;
    public PlayerPerformanceMonitor(Context c, boolean enabled) {
        this.enabled=enabled; power=(PowerManager)c.getSystemService(Context.POWER_SERVICE);
        if (!enabled) return;
        thread=new HandlerThread("performance-sampler");thread.start();
        handler=new Handler(thread.getLooper());
        report=new PerformanceReport(c.getFilesDir());
        handler.post(()->{report.reset();lastNs=System.nanoTime();lastCpu=Process.getElapsedCpuTime();});
        handler.postDelayed(sample,1000);
    }
    public long begin(){return enabled?System.nanoTime():0;}
    public void event(int i){if(enabled)counts.incrementAndGet(i);}
    public void timed(int i,long start){
        if(enabled && start!=0){
            long elapsed=System.nanoTime()-start; nanos.addAndGet(i,elapsed); counts.incrementAndGet(i);
            long m=maxima.get(i);while(elapsed>m&&!maxima.compareAndSet(i,m,elapsed))m=maxima.get(i);
        }
    }
    public void latched(long timestamp){if(enabled){pts=timestamp;event(ACQUIRE_OK);}}
    public void input(String name){if(enabled)input=name;}
    public void sync(String name){if(enabled)sync=name;}
    public void ownedImages(int n){if(enabled)ownedImages=n;}
    public void egl(int samples,int buffers){if(enabled){eglSamples=samples;eglSampleBuffers=buffers;}}
    private volatile String scaleMode="NONE",consumer="unavailable",imageSize="unavailable",crop="unavailable";
    private volatile int bufferWidth,bufferHeight,bufferFormat,nativeStride;
    private volatile String scaleStatus="unavailable",scaler="none";
    public void scaler(String name,String status){scaler=name;scaleStatus=status;}
    public void videoScale(String mode,int w,int h){scaleMode=mode;consumer=w+"x"+h;}
    public void buffer(String image,int w,int h,int f,String c,int stride,String status){
        imageSize=image;bufferWidth=w;bufferHeight=h;bufferFormat=f;crop=c;nativeStride=stride;
        if(!"RGA".equals(scaleMode))scaleStatus=status;
    }
    public void format(String info){if(enabled)format=info;}
    public void refresh(float hz){if(enabled)refresh=hz;}
    public void error(String e){if(enabled)error=e;}
    public void engine(String name,String codec,float decode,float output){
        if(enabled){engine=name;decoder=codec;engineDecodeFps=decode;engineOutputFps=output;}
    }
    private final Runnable sample=new Runnable(){ @Override public void run(){
        if(closed)return;
        long now=System.nanoTime(), cpu=Process.getElapsedCpuTime(), dt=now-lastNs; if(dt<=0)dt=1;
        try {
            JSONObject row=new JSONObject();
            row.put("elapsed_ns",now);row.put("window_ms",dt/1e6);row.put("process_cpu_one_core_pct",(cpu-lastCpu)*1e8/dt);
            row.put("java_heap_used_bytes",Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory());
            row.put("native_heap_bytes",Debug.getNativeHeapAllocatedSize());
            row.put("thermal_status",Build.VERSION.SDK_INT>=29&&power!=null?power.getCurrentThermalStatus():"unavailable");
            row.put("engine",engine);row.put("decoder",decoder);row.put("source_format",format);
            row.put("ijk_engine_decode_fps",engineDecodeFps>=0?engineDecodeFps:"unavailable");
            row.put("ijk_engine_output_fps",engineOutputFps>=0?engineOutputFps:"unavailable");
            row.put("scale_mode",scaleMode);row.put("consumer_requested_size",consumer);
            row.put("image_size",imageSize);row.put("crop",crop);
            row.put("hardware_buffer_width",bufferWidth>0?bufferWidth:"unavailable");
            row.put("hardware_buffer_height",bufferHeight>0?bufferHeight:"unavailable");
            row.put("hardware_buffer_format",bufferWidth>0?bufferFormat:"unavailable");
            row.put("native_stride",nativeStride>0?nativeStride:"unavailable");
            row.put("gpu_input_size",bufferWidth>0?bufferWidth+"x"+bufferHeight:"unavailable");
            row.put("scale_status",scaleStatus);row.put("scaler",scaler);
            row.put("rga_processing_ms","unavailable");
            row.put("input",input);row.put("sync",sync);row.put("last_latched_timestamp_ns",pts>0?pts:"unavailable");
            row.put("owned_images_not_queue_depth",ownedImages>=0?ownedImages:"unavailable");
            row.put("display_refresh_hz",refresh>0?refresh:"unavailable");
            row.put("egl_samples",eglSamples>=0?eglSamples:"unavailable");
            row.put("egl_sample_buffers",eglSampleBuffers>=0?eglSampleBuffers:"unavailable");
            if(error!=null)row.put("playback_error",error);
            for(String key:new String[]{"mediacodec_input_fps","mediacodec_output_fps","mediacodec_metrics",
                    "mediacodec_dropped_frames","producer_queue_depth","egl_swap_ms","gpu_execution_ms",
                    "gpu_utilization","cpu_gpu_frequency","actual_present_fps"})row.put(key,"unavailable");
            for(int i=0;i<LABELS.length;i++){
                long c=counts.get(i), n=nanos.get(i), max=maxima.getAndSet(i,0);
                long diff=c-oldCounts[i], delta=n-oldNanos[i];
                oldCounts[i]=c;oldNanos[i]=n;
                if(i<=DRAW||i==FENCE_FALLBACK||i==RING_FULL||i>=TEXTURE_CACHE_HIT) {
                    row.put(LABELS[i],diff);
                    if(i==DRAW||i==ACQUIRE_OK) row.put(LABELS[i]+"_per_sec",diff*1e9/dt);
                } else if(diff>0){row.put(LABELS[i]+"_avg_ms",delta/1e6/diff);row.put(LABELS[i]+"_max_ms",max/1e6);}
            }
            String line=row.toString();Log.i("PlayerPerformance",line);report.append(line);
        } catch (JSONException|RuntimeException e){Log.w("PlayerPerformance","sample unavailable",e);}
        lastNs=now;lastCpu=cpu;if(!closed)handler.postDelayed(this,1000);
    }};
    @Override public void close(){
        if(!enabled||closed)return;
        closed=true; handler.removeCallbacksAndMessages(null);thread.quitSafely();
    }
}
