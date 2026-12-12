package io.github.linghanliu.player;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;

import java.io.*;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;

@androidx.media3.common.util.UnstableApi
public final class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static final Executor IO = Executors.newSingleThreadExecutor();
    private static final String[] MODES = {"Media3 默认", "ijkplayer", "Media3 异步"};
    private SurfaceView video;
    private TextView panel;
    private File clip;
    private ExoPlayer exo;
    private IjkMediaPlayer ijk;
    private boolean active, surfaceReady, prepared, paused, hidden;
    private int mode;
    private String decoder, error;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        video = new SurfaceView(this);
        root.addView(video);
        video.getHolder().addCallback(this);
        panel = new TextView(this);
        panel.setTextColor(Color.WHITE);
        panel.setTextSize(17);
        panel.setBackgroundColor(0xE00C192D);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        params.setMargins(pad * 2, pad * 2, 0, 0);
        root.addView(panel, params);
        setContentView(root);
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            int w = Math.min(r-l, (b-t)*16/9);
            if (w > 0 && (video.getLayoutParams().width != w || video.getLayoutParams().height != w*9/16))
                video.setLayoutParams(new FrameLayout.LayoutParams(w, w*9/16, Gravity.CENTER));
        });
        // Ijk 0.8.8 cannot reliably restrict an APK descriptor to a resource's byte range.
        // Both engines read the same extracted file, including after a mode switch.
        IO.execute(() -> {
            try {
                File target = new File(getCacheDir(), "uhd60-" + getPackageManager()
                        .getPackageInfo(getPackageName(), 0).lastUpdateTime + ".mp4");
                try (android.content.res.AssetFileDescriptor afd = getResources().openRawResourceFd(R.raw.uhd60)) {
                    if (target.length() != afd.getLength()) {
                        File temp = new File(getCacheDir(), "clip.part");
                        try (InputStream in = afd.createInputStream(); OutputStream out = new FileOutputStream(temp)) {
                            byte[] data = new byte[131072];
                            int n;
                            while ((n = in.read(data)) != -1) out.write(data, 0, n);
                        }
                        if (temp.length() != afd.getLength() || !temp.renameTo(target))
                            throw new IOException("无法写入测试片，请检查剩余空间");
                    }
                }
                runOnUiThread(() -> { clip = target; startIfReady(); });
            } catch (Exception e) {
                runOnUiThread(() -> fail(e.toString()));
            }
        });
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override protected void onStart() {
        super.onStart();
        active = true;
        startIfReady();
        tick.run();
    }

    @Override protected void onStop() {
        active = false;
        panel.removeCallbacks(tick);
        release();
        super.onStop();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startIfReady();
    }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        release();
    }

    private void startIfReady() {
        if (!active || !surfaceReady || clip == null || exo != null || ijk != null) return;
        error = null;
        decoder = "等待解码器";
        try {
            if (mode == 1) startIjk();
            else startExo();
            render();
        } catch (Exception | LinkageError e) {
            fail(e.toString());
        }
    }

    private void startExo() {
        DefaultRenderersFactory factory = new DefaultRenderersFactory(this);
        if (mode == 2) factory.forceEnableMediaCodecAsynchronousQueueing();
        ExoPlayer p = new ExoPlayer.Builder(this, factory).build();
        exo = p;
        p.addAnalyticsListener(new AnalyticsListener() {
            @Override public void onVideoDecoderInitialized(EventTime time, String name, long timestamp, long duration) {
                if (exo == p) decoder = name;
            }
        });
        p.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException e) {
                if (exo == p) fail(e.getErrorCodeName() + " " + e.getMessage());
            }
        });
        p.setVideoSurfaceView(video);
        p.setRepeatMode(Player.REPEAT_MODE_ONE);
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(clip)));
        p.setPlayWhenReady(!paused);
        p.prepare();
    }

    private void startIjk() throws IOException {
        IjkMediaPlayer p = new IjkMediaPlayer();
        ijk = p;
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
        p.setDisplay(video.getHolder());
        p.setDataSource(clip.getAbsolutePath());
        p.setLooping(true);
        p.setOnPreparedListener(mp -> {
            if (ijk != p) return;
            prepared = true;
            if (!paused) p.start();
        });
        p.setOnErrorListener((mp, what, extra) -> {
            if (ijk == p) fail("IJK " + what + " / " + extra);
            return true;
        });
        p.prepareAsync();
    }

    private void release() {
        ExoPlayer oldExo = exo;
        IjkMediaPlayer oldIjk = ijk;
        exo = null;
        ijk = null;
        prepared = false;
        if (oldExo != null) oldExo.release();
        if (oldIjk != null) oldIjk.release();
    }

    private void fail(String message) {
        Log.e("UHD60", MODES[mode] + " " + message);
        error = message;
        hidden = false;
        release();
        render();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            render();
            if (active) panel.postDelayed(this, 1000);
        }
    };

    private void render() {
        panel.setVisibility(hidden ? View.GONE : View.VISIBLE);
        if (hidden) return;
        String stats = "正在准备本地片源…";
        if (error != null) stats = "播放失败  " + error;
        else if (exo != null) {
            DecoderCounters c = exo.getVideoDecoderCounters();
            stats = decoder;
            if (c != null) {
                c.ensureUpdated();
                stats += "   累计渲染 " + c.renderedOutputBufferCount + "   丢帧 " + c.droppedBufferCount;
            }
        } else if (ijk != null && prepared) {
            int type = ijk.getVideoDecoder();
            String path = type == IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC ? "MediaCodec"
                    : type == IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC ? "FFmpeg 软解" : "等待解码器";
            stats = String.format(Locale.US, "%s   解码 %.1f   输出 %.1f fps", path,
                    ijk.getVideoDecodeFramesPerSecond(), ijk.getVideoOutputFramesPerSecond());
        }
        Display.Mode display = getWindowManager().getDefaultDisplay().getMode();
        panel.setText(MODES[mode] + (paused ? "   已暂停" : "") + "     |     HEVC   3840×2160   60p\n"
                + stats + "\n" + String.format(Locale.US, "系统显示模式   %d×%d   %.2f Hz",
                display.getPhysicalWidth(), display.getPhysicalHeight(), display.getRefreshRate())
                + "\n← → 切换模式     确认 播放/暂停     ↑ ↓ 信息");
    }

    @Override public boolean onKeyDown(int key, KeyEvent event) {
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (event.getRepeatCount() == 0) {
                    release();
                    mode = (mode + (key == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : MODES.length-1)) % MODES.length;
                    hidden = paused = false;
                    startIfReady();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MENU:
                if (event.getRepeatCount() == 0) { hidden = !hidden; render(); }
                return true;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0) {
                    if (error != null) { startIfReady(); return true; }
                    paused = !paused;
                    if (exo != null) exo.setPlayWhenReady(!paused);
                    if (ijk != null && prepared) {
                        if (paused) ijk.pause(); else ijk.start();
                    }
                    render();
                }
                return true;
            default: return super.onKeyDown(key, event);
        }
    }
}
