package io.github.linghanliu.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.EditText;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Direct SurfaceView demo and an on-device local-format test entry. */
public final class PlayerActivity extends Activity {
    private static final int PICK_MEDIA = 1401;
    private PlaybackController playback;
    private V1HttpHost lan;
    private TextView status;
    private View blankLayer;
    private LinearLayout controls;
    private PlaybackController.LoopMode mode=PlaybackController.LoopMode.CONTINUOUS;

    public PlaybackController getPlaybackController() { return playback; }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        playback=new PlaybackController(this);
        lan=new V1HttpHost(this,playback);
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surface=new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        blankLayer=new View(this);
        blankLayer.setBackgroundColor(Color.BLACK);
        blankLayer.setVisibility(View.GONE);

        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { playback.setSurface(holder.getSurface()); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { playback.setSurface(null); }
        });

        controls=new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        status=new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0xc0000000);
        status.setPadding(16, 8, 16, 8);
        status.setText("V1 · SurfaceView / IJK FFmpeg 9.1 · Select a local sample");
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row=new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        Button choose=button("Open local file", row, () -> {
            Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            // Include raw streams and samples whose document provider labels them octet-stream.
            intent.setType("*/*");
            try { startActivityForResult(intent, PICK_MEDIA); }
            catch (android.content.ActivityNotFoundException noPicker) { status.setText("No Android document picker is installed."); }
        });
        button("Pause / resume", row, this::togglePause);
        button("Stop", row, lan::operatorStop);
        button("Blank", row, () -> playback.setBlank(!playback.getState().blank));
        Button loop=button("Loop: continuous", row, () -> {
            switch (mode) {
                case CONTINUOUS: mode=PlaybackController.LoopMode.STANDARD; break;
                case STANDARD: mode=PlaybackController.LoopMode.NONE; break;
                default: mode=PlaybackController.LoopMode.CONTINUOUS;
            }
            for (int i=0; i<row.getChildCount(); i++) {
                View v=row.getChildAt(i);
                if ("loop".equals(v.getTag()))
                    ((Button)v).setText("Loop: " + mode.name().toLowerCase(java.util.Locale.ROOT));
            }
            status.setText("Loop setting applies when opening the next source.");
        });
        loop.setTag("loop");
        button("LAN setup", row, this::showLanSetup);
        controls.addView(row, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams placement=new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(controls, placement);
        root.addView(blankLayer, new FrameLayout.LayoutParams(-1, -1));
        blankLayer.setClickable(true);
        blankLayer.setOnClickListener(v -> playback.setBlank(false));
        setContentView(root);
        choose.requestFocus();
        lan.restore(status::setText);

        playback.addListener(event -> {
            blankLayer.setVisibility(event.snapshot.blank ? View.VISIBLE : View.GONE);
            if (event.type == PlaybackController.EventType.ACCEPTED) return;
            String loopStatus=event.snapshot.requestedLoop == PlaybackController.LoopMode.CONTINUOUS
                && event.snapshot.effectiveLoop == PlaybackController.LoopMode.STANDARD
                    ? " · standard loop fallback" : "";
            // Avoid replacing a useful operator message with the full input path/URI.
            status.setText("V1 · " + event.snapshot.phase + " · " + event.type
                + (event.snapshot.videoDecoder.isEmpty() ? "" : " · " + event.snapshot.videoDecoder)
                + loopStatus + (event.detail == null ? "" : " · " + event.detail));
        });
    }

    private void showLanSetup() {
        SharedPreferences prefs=V1LanConfig.prefs(this);
        String saved=prefs.getString("token","");
        final String token=saved.matches("[A-Za-z0-9_-]{43}") ? saved : V1LanConfig.newToken();
        LinearLayout layout=new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(24, 8, 24, 8);
        TextView note=new TextView(this);
        note.setText("Use only an isolated private management network. One exact client IP may connect. Port: 8080.");
        layout.addView(note);
        EditText binding=new EditText(this);
        binding.setHint("This device private IPv4");
        binding.setSingleLine(true);
        binding.setText(prefs.getString("binding",""));
        layout.addView(binding);
        EditText peer=new EditText(this);
        peer.setHint("Allowed management client IPv4");
        peer.setSingleLine(true);
        peer.setText(prefs.getString("peer",""));
        layout.addView(peer);
        Button showToken=new Button(this);
        showToken.setText("Show sign-in token");
        TextView tokenValue=new TextView(this);
        tokenValue.setVisibility(View.GONE);
        layout.addView(showToken);
        layout.addView(tokenValue);
        showToken.setOnClickListener(v -> {
            boolean show=tokenValue.getVisibility()!=View.VISIBLE;
            tokenValue.setText(show?token:"");
            tokenValue.setVisibility(show?View.VISIBLE:View.GONE);
            showToken.setText(show?"Hide sign-in token":"Show sign-in token");
        });
        AlertDialog dialog=new AlertDialog.Builder(this)
            .setTitle("LAN control setup")
            .setView(layout)
            .setPositiveButton("Start", (d,w) -> lan.start(binding.getText().toString(),peer.getText().toString(),
                token,status::setText))
            .setNeutralButton("Disable", (d,w) -> lan.disable(status::setText))
            .setNegativeButton("Cancel",null)
            .create();

        dialog.show();
        if(dialog.getWindow()!=null)
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private static Button button(String title, LinearLayout row, Runnable callback) {
        Button b=new Button(row.getContext());
        b.setText(title);
        b.setOnClickListener(v -> callback.run());
        row.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        return b;
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_MEDIA && result == RESULT_OK && data != null && data.getData() != null)
            lan.operatorOpen(data.getData().toString(), mode);
    }

    private void togglePause() {
        switch (playback.getState().phase) {
            case PLAYING: case STARTING: playback.pause(); break;
            case PAUSED: case PREPARED: playback.resume(); break;
            default: break;
        }
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_B:
                playback.setBlank(!playback.getState().blank);
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (playback.getState().blank) { playback.setBlank(false); return true; }
                return super.onKeyUp(keyCode, event);
            case KeyEvent.KEYCODE_MENU:
                controls.setVisibility(controls.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: togglePause(); return true;
            case KeyEvent.KEYCODE_MEDIA_STOP: lan.operatorStop(); return true;
            default: return super.onKeyUp(keyCode, event);
        }
    }

    @Override protected void onDestroy() {
        if (lan != null) lan.close();
        if (playback != null) playback.close();
        super.onDestroy();
    }
}



