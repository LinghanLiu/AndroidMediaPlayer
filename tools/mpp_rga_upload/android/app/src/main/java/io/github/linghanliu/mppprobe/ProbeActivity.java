package io.github.linghanliu.mppprobe;

import android.app.Activity;
import android.os.Bundle;
import android.opengl.EGL14;
import android.opengl.EGLDisplay;
import org.json.JSONObject;
import android.util.Log;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ProbeActivity extends Activity {
    private static final String SHA="b87bfaa0280482cf640194d22d3ca8bf57572953c42defcc593816e9ca584e26";
    private static final ExecutorService WORK=Executors.newSingleThreadExecutor();
    private static final AtomicBoolean ACTIVE=new AtomicBoolean();
    private static native String decodeOnly(String path);
    private static native void prepareRun(int phase);
    private static native void cancelRun();
    private Button start;
    private TextView result;
    private volatile boolean mine, cancelled;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout lp=new LinearLayout(this);lp.setOrientation(LinearLayout.VERTICAL);
        lp.setPadding(28,24,28,24);
        TextView title=new TextView(this);
        title.setText("MPP Decode Only • X98K RK3528"); title.setTextSize(23);lp.addView(title);
        start=new Button(this);start.setText(getIntent().getIntExtra("phase",0)==3?"Check EGL DMA-BUF support":getIntent().getIntExtra("phase",0)==2?"Run RGA 1080p scale check":getIntent().getIntExtra("phase",0)==1?"Run RGA FD import check":"Run one 4K60 HEVC decode");lp.addView(start);
        ScrollView scroll=new ScrollView(this);result=new TextView(this);
        result.setText("No render. No RGA. The test starts only after pressing Run.");
        scroll.addView(result);lp.addView(scroll,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1));
        setContentView(lp);start.setOnClickListener(v->begin());start.requestFocus();
    }

    private void begin() {
        if(!ACTIVE.compareAndSet(false,true)){result.setText("A previous run is still active. Wait for it to stop.");return;}
        final boolean eglOnly=getIntent().getIntExtra("phase",0)==3;
        try {
            if(!eglOnly){System.loadLibrary("amp_mpp_probe"); prepareRun(getIntent().getIntExtra("phase",0));}
        } catch (LinkageError e) {
            ACTIVE.set(false);result.setText("Library load failed: "+e);
            Log.e("MPP23","Library load failed",e);return;
        }
        mine=!eglOnly;cancelled=false;start.setEnabled(false);
        result.setText(eglOnly?"Querying EGL display extensions…":"Verifying the bundled compressed file…");
        WORK.execute(()->{
            String report;
            try {
                if(eglOnly) report=eglCapabilities();
                else {
                    File src=copyAndCheck();
                    if(cancelled)throw new InterruptedIOException("Cancelled before driver access");
                    report=decodeOnly(src.getAbsolutePath());
                }
                if(report==null)throw new IOException("Probe returned no result");
                File tmp=new File(getFilesDir(),"last_result.partial");
                try(FileOutputStream writer=new FileOutputStream(tmp)){
                    writer.write(report.getBytes(StandardCharsets.UTF_8));writer.getFD().sync();
                }
                if(!tmp.renameTo(new File(getFilesDir(),"last_result.json")))
                    Log.e("MPP23","Could not commit last_result.json");
            } catch(Exception|LinkageError e) {
                report="Probe failed: "+e;Log.e("MPP23","Probe stopped",e);
            } finally {
                mine=false;ACTIVE.set(false);
            }
            final String msg=report;
            runOnUiThread(()->{
                if(!isDestroyed()){result.setText(msg);start.setEnabled(true);}
            });
        });
    }
    private String eglCapabilities() throws Exception {
        EGLDisplay display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if(display==EGL14.EGL_NO_DISPLAY)throw new IOException("eglGetDisplay failed");
        int[] version=new int[2];
        if(!EGL14.eglInitialize(display,version,0,version,1))throw new IOException("eglInitialize failed: "+EGL14.eglGetError());
        try{
            String ext=EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS);
            java.util.Set<String> caps=new java.util.HashSet<>(java.util.Arrays.asList(ext==null?new String[0]:ext.split("\\s+")));
            JSONObject o=new JSONObject();
            o.put("status","completed");o.put("phase","app_egl_extensions");
            o.put("version",version[0]+"."+version[1]);
            o.put("vendor",EGL14.eglQueryString(display,EGL14.EGL_VENDOR));
            for(String required:new String[]{"EGL_EXT_image_dma_buf_import","EGL_EXT_image_dma_buf_import_modifiers",
                    "EGL_ANDROID_image_native_buffer","EGL_ANDROID_get_native_client_buffer","EGL_KHR_fence_sync","EGL_ANDROID_native_fence_sync"})
                o.put(required,caps.contains(required));
            o.put("extensions",ext);o.put("egl_import","NOT_RUN");
            String r=o.toString();Log.i("MPP23",r);return r;
        }finally{EGL14.eglTerminate(display);}
    }
    @Override protected void onStop() {
        if(mine){cancelled=true;cancelRun();}
        super.onStop();
    }
    private File copyAndCheck() throws Exception {
        File cached=new File(getCacheDir(),"original-4k60.mp4");
        if(cached.isFile()&&verify(cached,null).equals(SHA))return cached;
        File tmp=new File(getCacheDir(),"original-4k60.mp4.partial");
        try(FileOutputStream dest=new FileOutputStream(tmp)){
            if(!verify(null,dest).equals(SHA))throw new IOException("Bundled clip SHA-256 mismatch");
        }
        if(!tmp.renameTo(cached))throw new IOException("Could not commit verified compressed input");
        return cached;
    }
    private String verify(File local,OutputStream copy) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(InputStream in=local!=null?new FileInputStream(local):getAssets().open("uhd60.mp4")){
            byte[] buffer=new byte[131072];int count;
            while((count=in.read(buffer))!=-1) {
                if(cancelled)throw new InterruptedIOException("Cancelled during asset verification");
                digest.update(buffer,0,count);if(copy!=null)copy.write(buffer,0,count);
            }
        }
        StringBuilder hex=new StringBuilder(64);
        for(byte v:digest.digest()){int n=v&255;hex.append(Character.forDigit(n>>>4,16)).append(Character.forDigit(n&15,16));}
        return hex.toString();
    }
}
