package io.github.linghanliu.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public final class PlayerActivity extends Activity implements PlaybackEngine.Listener {
    private static final Executor IO = Executors.newSingleThreadExecutor();
    private static final String[] MODES = {
            "ExoPlayer（Media3 默认）", "IJKPlayer", "ExoPlayer（Media3 强制异步）", "SystemPlayer（Android MediaPlayer）"
    };
    private static final String[] PRESETS = {"自由/规则", "梯形", "桶形", "枕形", "波浪"};
    private WarpGLView output;
    private boolean p0Direct;
    private io.github.linghanliu.player.performance.PlayerPerformanceMonitor metrics;
    private TextView panel;
    private File clip;
    private boolean continuousLoopVerifiedAsset;
    private Surface decoderSurface;
    private PlaybackEngine engine;
    private FusionConfigStore configStore;
    private WarpGrid grid;
    private int displayWidth, displayHeight, mode, selectedPoint;
    private int preset;
    private float volume = 1f;
    private long pendingSeek = -1;
    private boolean active, surfaceReady, paused, hidden, editor, gridVisible = true, dragging;
    private String error;
    private final Runnable statsTick = new Runnable() {
        @Override public void run() { if(metrics.enabled && engine!=null) engine.samplePerformance(metrics); render(); if(active && panel!=null) panel.postDelayed(this,1000); }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Display display = getWindowManager().getDefaultDisplay();
        Display.Mode dm = display.getMode();
        metrics = new io.github.linghanliu.player.performance.PlayerPerformanceMonitor(this, getIntent().getBooleanExtra("performance",false));
        metrics.refresh(dm.getRefreshRate());
        displayWidth = Math.max(1, dm.getPhysicalWidth());
        displayHeight = Math.max(1, dm.getPhysicalHeight());
        configStore = new FusionConfigStore(this, display, displayWidth, displayHeight);
        grid = configStore.loadOrCreate(displayWidth, displayHeight);
        selectedPoint = grid.index(grid.columns / 2, grid.rows / 2);
        mode = getPreferences(MODE_PRIVATE).getInt("playerMode", 0);
        if((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0
                && getIntent().getBooleanExtra("test_ijk",false)) mode=1;

        if (getIntent().getBooleanExtra("benchmark",false)) { mode=1; hidden=true; gridVisible=false; }
        FrameLayout root = new FrameLayout(this);
        String v26 = getIntent().getBooleanExtra("benchmark",false)?getIntent().getStringExtra("p0_case"):null;
        p0Direct="T01".equals(v26);
        if(p0Direct){
            android.view.SurfaceView view=new android.view.SurfaceView(this);
            root.addView(view,new FrameLayout.LayoutParams(-1,-1));
            view.getHolder().addCallback(new android.view.SurfaceHolder.Callback(){
                public void surfaceCreated(android.view.SurfaceHolder h){decoderSurface=h.getSurface();surfaceReady=true;startIfReady();}
                public void surfaceChanged(android.view.SurfaceHolder h,int format,int w,int height){}
                public void surfaceDestroyed(android.view.SurfaceHolder h){surfaceReady=false;decoderSurface=null;release();}
            });
            metrics.input("IJK_SURFACEVIEW_DIRECT");
        }else{
        output = new WarpGLView(this, displayWidth, displayHeight, grid, metrics, getIntent().getStringExtra("video_input"),getIntent().getStringExtra("video_scale"),
                getIntent().getBooleanExtra("benchmark",false)&&getIntent().getBooleanExtra("test_unqualified_surface",false),getIntent().getBooleanExtra("gpu_fence",false),getIntent().getBooleanExtra("texture_cache",false),
                getIntent().getIntExtra("msaa",4),getIntent().getBooleanExtra("benchmark",false)&&getIntent().getBooleanExtra("mesh_bypass",false), v26, (surface, closePrevious) -> runOnUiThread(() -> {
            long position = engine != null ? engine.getPosition() : 0;
            try { if (engine != null) release(); }
            finally { closePrevious.run(); }
            if (isFinishing() || isDestroyed()) return;
            if (position > 0) pendingSeek = position;
            decoderSurface = surface;
            surfaceReady = surface != null;
            startIfReady();
        }));
        root.addView(output, new FrameLayout.LayoutParams(-1, -1));
        output.setOnTouchListener(this::onMeshTouch);
        }

        panel = new TextView(this);
        panel.setTextColor(Color.WHITE);
        panel.setTextSize(16);
        panel.setBackgroundColor(0xE00C192D);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        params.setMargins(pad, pad, 0, 0);
        root.addView(panel, params);
        setContentView(root);
        if(output!=null){output.setEditor(editor, selectedPoint);output.setGridVisible(gridVisible);}

        if("T02".equals(v26)||"T03".equals(v26))return;
        IO.execute(() -> {
            if("T01".equals(v26)&&android.os.Build.VERSION.SDK_INT>=31){
                try{
                    android.media.MediaCodec c=android.media.MediaCodec.createByCodecName("c2.rk.hevc.decoder");
                    try{
                        java.util.List<String> vendorParams=c.getSupportedVendorParameters();
                        android.util.Log.i("AmpP0","HEVC vendor parameter count="+vendorParams.size());
                        for(String param:vendorParams){
                            android.media.MediaCodec.ParameterDescriptor descriptor=c.getParameterDescriptor(param);
                            android.util.Log.i("AmpP0","HEVC vendor parameter "+param+" type="+(descriptor==null?-1:descriptor.getType()));
                        }
                    }finally{c.release();}
                }catch(Exception e){android.util.Log.w("AmpP0","Vendor parameter query failed",e);}
            }
            try {
                String fixture=(getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0
                        ?getIntent().getStringExtra("test_clip"):null;
                if(fixture!=null) {
                    if(!fixture.matches("[A-Za-z0-9_-]{1,40}\\.mp4")) throw new IOException("Invalid local test fixture name");
                    File requested=new File(new File(getFilesDir(),"testclips"),fixture);
                    if(!requested.isFile())throw new IOException("Local test fixture not found");
                    if(metrics.enabled)probeFormat(requested);
                    runOnUiThread(()->{clip=requested;continuousLoopVerifiedAsset=false;startIfReady();render();});
                    return;
                }
                File target = new File(getCacheDir(), "uhd60-" + getPackageManager()
                        .getPackageInfo(getPackageName(), 0).lastUpdateTime + ".mp4");
                try (android.content.res.AssetFileDescriptor afd = getResources().openRawResourceFd(R.raw.uhd60)) {
                    if (target.length() != afd.getLength()) {
                        File temp = new File(getCacheDir(), "clip.part");
                        try (InputStream in = afd.createInputStream(); OutputStream out = new FileOutputStream(temp)) {
                            byte[] data = new byte[131072]; int n;
                            while ((n = in.read(data)) != -1) out.write(data, 0, n);
                        }
                        if (temp.length() != afd.getLength() || !temp.renameTo(target))
                            throw new IOException("无法写入测试片，请检查剩余空间");
                    }
                }
                if(metrics.enabled) probeFormat(target);
                boolean verified;
                try { verified = IjkLoopPolicy.isVerifiedAsset(target); }
                catch (java.io.IOException ignored) { verified = false; }
                final boolean allowContinuousLoop = verified;
                runOnUiThread(() -> { clip = target; continuousLoopVerifiedAsset = allowContinuousLoop; startIfReady(); render(); });
            } catch (Exception e) { runOnUiThread(() -> fail(e.toString())); }
        });
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override protected void onStart() { super.onStart(); if(output!=null)output.onResume(); active = true; startIfReady(); statsTick.run(); }
    @Override protected void onStop() { active = false; if(panel!=null)panel.removeCallbacks(statsTick); release(); if(output!=null)output.onPause(); super.onStop(); }

    @Override protected void onDestroy() { metrics.close(); super.onDestroy(); }

    private void probeFormat(File file) {
        android.media.MediaExtractor x=new android.media.MediaExtractor();
        try {
            x.setDataSource(file.getAbsolutePath());
            for(int i=0;i<x.getTrackCount();i++) {
                android.media.MediaFormat f=x.getTrackFormat(i);
                String mime=f.getString(android.media.MediaFormat.KEY_MIME);
                if(mime!=null&&mime.startsWith("video/")) {
                    StringBuilder info=new StringBuilder(mime);
                    for(String key:new String[]{"width","height","frame-rate","profile","level","bitrate"})
                        if(f.containsKey(key)) info.append(" ").append(key).append("=").append(f.getInteger(key));
                    metrics.format(info.toString());break;
                }
            }
        } catch (Exception ignored) { metrics.format("unavailable"); } finally {x.release();}
    }

    private void startIfReady() {
        if (!active || !surfaceReady || decoderSurface == null || clip == null || engine != null) return;
        error = null;
        engine = PlaybackEngine.create(this, mode, this, continuousLoopVerifiedAsset);
        try { engine.setVolume(volume); engine.prepare(clip, decoderSurface, !paused); render(); }
        catch (Exception | LinkageError e) { fail(e.toString()); }
    }

    private void release() { if (engine != null) { engine.release(); engine = null; } }
    private void fail(String message) { metrics.error(message); error = message; hidden = false; release(); render(); }
    @Override public void onReady() { runOnUiThread(() -> {
        if(pendingSeek>=0 && engine!=null){engine.seekTo(pendingSeek);pendingSeek=-1;}
        render();
    }); }
    @Override public void onError(String message) { runOnUiThread(() -> fail(message)); }
    @Override public void onDecoder(String name) { runOnUiThread(this::render); }

    private boolean onMeshTouch(View view, MotionEvent event) {
        float sx = displayWidth / (float)Math.max(1, view.getWidth());
        float sy = displayHeight / (float)Math.max(1, view.getHeight());
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            selectedPoint = nearestPoint(event.getX()*sx, event.getY()*sy);
            editor = true; dragging = true; output.setEditor(true, selectedPoint); render(); return true;
        }
        if (event.getAction() == MotionEvent.ACTION_MOVE && dragging) {
            WarpGrid.Point p = grid.points[selectedPoint]; p.x = event.getX()*sx; p.y = event.getY()*sy;
            publishGrid(); return true;
        }
        if (event.getAction() == MotionEvent.ACTION_UP && dragging) {
            dragging = false; saveGrid(); output.performClick(); render(); return true;
        }
        return true;
    }

    private int nearestPoint(float x, float y) {
        int nearest = 0; float best = Float.MAX_VALUE;
        for (int i = 0; i < grid.points.length; i++) {
            WarpGrid.Point p = grid.points[i]; float dx=p.x-x, dy=p.y-y; float d=dx*dx+dy*dy;
            if(d<best){best=d;nearest=i;}
        }
        return nearest;
    }

    private void publishGrid() { output.updateGrid(grid); render(); }
    private void saveGrid() { try { configStore.save(grid); } catch (RuntimeException e) { error=e.getMessage(); } }

    private void setPreset(int value) {
        preset = Math.max(0, Math.min(PRESETS.length-1, value));
        grid.preset(preset);
        editor = preset == 0;
        selectedPoint = grid.index(grid.columns / 2, grid.rows / 2);
        gridVisible = true;
        output.setGridVisible(true); output.setEditor(editor, selectedPoint);
        publishGrid(); saveGrid();
    }

    private void editSelectedPoint() {
        WarpGrid.Point p = grid.points[selectedPoint];
        EditText input = new EditText(this);
        input.setSingleLine(true); input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(String.format(Locale.US, "%.1f,%.1f,%.5f,%.5f,%.3f", p.x,p.y,p.u,p.v,p.brightness));
        new AlertDialog.Builder(this).setTitle("Position X,Y；UV U,V；Brightness")
                .setMessage("输入：x,y,u,v,brightness\nPosition 使用输出像素，UV 范围 0–1，亮度范围 0–2")
                .setView(input).setPositiveButton("应用", (d,w) -> {
                    try {
                        String[] a=input.getText().toString().trim().split("[,， ]+");
                        if(a.length!=5)throw new IllegalArgumentException("需要 5 个数值");
                        p.x=Float.parseFloat(a[0]);p.y=Float.parseFloat(a[1]);p.u=Float.parseFloat(a[2]);p.v=Float.parseFloat(a[3]);p.brightness=Float.parseFloat(a[4]);
                        if(!grid.valid())throw new IllegalArgumentException("UV 需在 0–1，亮度需在 0–2");
                        publishGrid();saveGrid();
                    } catch(Exception e) { error="控制点无效："+e.getMessage();render(); }
                }).setNegativeButton("取消", null).show();
    }

    private void editGridSize() {
        EditText input = new EditText(this);
        input.setSingleLine(true); input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(grid.columns + "," + grid.rows);
        new AlertDialog.Builder(this).setTitle("网格横向、纵向细分")
                .setMessage("输入列数,行数（2–32）。重建网格会把控制点和 UV 恢复为规则初始值。")
                .setView(input).setPositiveButton("重建", (d,w) -> {
                    try {
                        String[] a=input.getText().toString().trim().split("[,， ]+");
                        if(a.length!=2)throw new IllegalArgumentException("需要两个整数");
                        int columns=Integer.parseInt(a[0]), rows=Integer.parseInt(a[1]);
                        grid=new WarpGrid(displayWidth,displayHeight,columns,rows);
                        selectedPoint=grid.index(columns/2,rows/2);preset=0;editor=true;gridVisible=true;
                        output.setEditor(true,selectedPoint);output.setGridVisible(true);publishGrid();saveGrid();
                    } catch(Exception e) { error="网格设置无效："+e.getMessage();render(); }
                }).setNegativeButton("取消", null).show();
    }

    private void moveSelected(int dx, int dy) {
        WarpGrid.Point p=grid.points[selectedPoint];
        p.x=Math.max(-displayWidth,Math.min(2f*displayWidth,p.x+dx));
        p.y=Math.max(-displayHeight,Math.min(2f*displayHeight,p.y+dy));
        publishGrid(); saveGrid();
    }

    private void render() {
        if(panel==null)return;
        panel.setVisibility(hidden?View.GONE:View.VISIBLE); if(hidden)return;
        String name=engine==null?MODES[mode]:engine.getModeName();
        String stats=error==null?(engine==null?"正在准备本地片源…":engine.getStats()):"播放失败  "+error;
        String selection=editor?"编辑点 "+(selectedPoint%(grid.columns+1))+","+(selectedPoint/(grid.columns+1)):"编辑关闭";
        panel.setText(name+"     |     "+displayWidth+"×"+displayHeight+" 输出\n"+stats
                +"\n融合网格 "+grid.columns+"×"+grid.rows+"  "+PRESETS[preset]+"  "+selection
                +"\n左右切播放器  1梯形 2桶形 3枕形 4波浪 5自由  F2编辑/F1网格/F3细分"
                +"\n确认播放/暂停  快进/快退寻址  音量键调音量  媒体停止归零");
    }

    private void switchMode(int direction) {
        release(); mode=(mode+direction+MODES.length)%MODES.length;
        getPreferences(MODE_PRIVATE).edit().putInt("playerMode",mode).apply();
        paused=false; error=null; startIfReady(); render();
    }

    private void togglePause() {
        if(error!=null){error=null;startIfReady();return;}
        paused=!paused;
        if(engine!=null){if(paused)engine.pause();else engine.play();}
        render();
    }

    @Override public boolean onKeyDown(int key, KeyEvent event) {
        if(event.getRepeatCount()!=0)return true;
        switch(key){
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if(editor){moveSelected(key==KeyEvent.KEYCODE_DPAD_LEFT?-Math.max(1,displayWidth/100):Math.max(1,displayWidth/100),0);return true;}
                switchMode(key==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1);return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if(editor){moveSelected(0,key==KeyEvent.KEYCODE_DPAD_UP?-Math.max(1,displayHeight/100):Math.max(1,displayHeight/100));return true;}
                hidden=!hidden;render();return true;
            case KeyEvent.KEYCODE_F1:
                gridVisible=!gridVisible;output.setGridVisible(gridVisible);render();return true;
            case KeyEvent.KEYCODE_F2:
                editor=!editor;output.setEditor(editor,selectedPoint);render();return true;
            case KeyEvent.KEYCODE_F3:
                editGridSize();return true;
            case KeyEvent.KEYCODE_1:setPreset(1);return true;
            case KeyEvent.KEYCODE_2:setPreset(2);return true;
            case KeyEvent.KEYCODE_3:setPreset(3);return true;
            case KeyEvent.KEYCODE_4:setPreset(4);return true;
            case KeyEvent.KEYCODE_5:setPreset(0);return true;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if(editor){editSelectedPoint();return true;}togglePause();return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if(engine!=null)engine.seekTo(Math.max(0,engine.getPosition()-10000));return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if(engine!=null)engine.seekTo(engine.getPosition()+10000);return true;
            case KeyEvent.KEYCODE_VOLUME_UP:
                volume=Math.min(1f,volume+.1f);if(engine!=null)engine.setVolume(volume);return true;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                volume=Math.max(0f,volume-.1f);if(engine!=null)engine.setVolume(volume);return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                paused=true;if(engine!=null)engine.stop();render();return true;
            case KeyEvent.KEYCODE_MENU:
                hidden=!hidden;render();return true;
            default:return super.onKeyDown(key,event);
        }
    }
}
