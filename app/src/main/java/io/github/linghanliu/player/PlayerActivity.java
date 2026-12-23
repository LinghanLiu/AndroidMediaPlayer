package io.github.linghanliu.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.text.Editable;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import java.util.Arrays;
import android.widget.EditText;
import android.graphics.Color;
import android.net.Uri;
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
    private static final int PICK_TLS = 1402;
    private PlaybackController playback;
    private V1SurfacePreview preview;
    private V1Crossfade crossfade;
    private V1HttpHost lan;
    private TextView status;
    private View blankLayer;
    private LinearLayout controls;

    public PlaybackController getPlaybackController() { return playback; }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        playback=new PlaybackController(this);
        preview=new V1SurfacePreview(playback);
        lan=new V1HttpHost(this,playback,preview);
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surface=new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        // Scale only the platform-composited video layer. Its Surface/producer/buffer
        // dimensions do not change when the setting is toggled. The black root backs it.
        final boolean[] fillVideo={false};
        final double[] videoRatio={0d};
        Runnable layoutVideo=() -> {
            int w=surface.getWidth(),h=surface.getHeight();
            if(w<1 || h<1) return;
            DisplayGeometry.Bounds b=DisplayGeometry.fit(w,h,videoRatio[0],fillVideo[0]);
            surface.setPivotX(w*0.5f);
            surface.setPivotY(h*0.5f);
            float sx=b.width/(float)w,sy=b.height/(float)h;
            if(surface.getScaleX()!=sx) surface.setScaleX(sx);
            if(surface.getScaleY()!=sy) surface.setScaleY(sy);
            preview.setVideoAspect(fillVideo[0],videoRatio[0]);
        };
        surface.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> layoutVideo.run());
        playback.setVideoGeometryListener((fill,ratio) -> {
            fillVideo[0]=fill;videoRatio[0]=ratio;layoutVideo.run();
        });
        V1StillSurface stillSurface=new V1StillSurface(this);
        root.addView(stillSurface,new FrameLayout.LayoutParams(-1,-1));
        playback.setStillSurface(stillSurface,visible -> surface.setVisibility(visible?View.INVISIBLE:View.VISIBLE));
        preview.setStillView(stillSurface);
        stillSurface.setSurfaceChanged(preview::stillSurfaceChanged);
        // SurfaceView may retain the last hardware frame after native release.
        // This noninteractive ordinary View blacks playback only, with controls above it.
        View stoppedCurtain=new View(this);
        stoppedCurtain.setBackgroundColor(Color.BLACK);
        stoppedCurtain.setVisibility(View.GONE);
        root.addView(stoppedCurtain,new FrameLayout.LayoutParams(-1,-1));
        V1MediaReveal mediaReveal=new V1MediaReveal(this);
        root.addView(mediaReveal,new FrameLayout.LayoutParams(-1,-1));
        crossfade=new V1Crossfade(this,stillSurface,preview,stoppedCurtain,mediaReveal);
        root.addView(crossfade.plane,new FrameLayout.LayoutParams(-1,-1));
        playback.setSwitchEffects(crossfade);
        blankLayer=new View(this);
        blankLayer.setBackgroundColor(Color.BLACK);
        blankLayer.setVisibility(View.GONE);

        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { preview.setSurfaceView(surface); playback.setSurface(holder.getSurface()); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { preview.setSurfaceView(surface); }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { preview.setSurfaceView(null); playback.setSurface(null); }
        });

        controls=new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        status=new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0xc0000000);
        status.setPadding(16, 8, 16, 8);
        status.setText("V1 C21.2 Dev · Web control is off · Select a local sample");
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
        button("Web account", row, this::showWebManagement);
        controls.addView(row, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams placement=new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(controls, placement);
        root.addView(blankLayer, new FrameLayout.LayoutParams(-1, -1));
        blankLayer.setClickable(true);
        blankLayer.setOnClickListener(v -> playback.setBlank(false));
        setContentView(root);
        choose.requestFocus();
        lan.startPrivateIpFixture(status::setText);

        playback.addListener(event -> {
            blankLayer.setVisibility(event.snapshot.blank ? View.VISIBLE : View.GONE);
            if(event.type==PlaybackController.EventType.STOPPED) {
                stoppedCurtain.setVisibility(View.VISIBLE);
            } else if(event.snapshot.phase==PlaybackController.Phase.PLAYING &&
                      (event.snapshot.videoOutputReady || event.snapshot.imageOutputReady)) {
                // Never reveal a still-cached screen during preparation or an audio-only run.
                stoppedCurtain.setVisibility(View.GONE);
            }
            crossfade.observe(event);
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

    private void showWebManagement() {
        String[] alternatives={"Set or change the local account", "Import server PKCS#12 for HTTPS", "Start Windows localhost control", "Stop the web listener"};
        new AlertDialog.Builder(this).setTitle("Web management")
            .setItems(alternatives,(dialog,which) -> {
                if(which==0) showAccountSetup();
                else if(which==1) selectServerIdentity();
                else if(which==2) new AlertDialog.Builder(this)
                    .setTitle("Windows localhost only")
                    .setMessage("Open the normal web controls only at http://127.0.0.1:8083 via the authorized Windows loopback bridge. Nothing opens on LAN. The local listener stops when this app closes.")
                    .setPositiveButton("Start local controls",(d,w) -> {
                        status.setText("Starting Windows localhost control...");
                        lan.startLocalTest(status::setText);
                    })
                    .setNegativeButton("Cancel",null).show();
                else lan.disable(status::setText);
            }).setNegativeButton("Close",null).show();
    }

    private void selectServerIdentity() {
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*"); // Kiosk document providers can label .p12 as octet-stream.
        try { startActivityForResult(intent,PICK_TLS); }
        catch (android.content.ActivityNotFoundException absent) { status.setText("No Android document picker is installed."); }
    }

    private void showTlsSetup(Uri document) {
        LinearLayout fields=new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(24,8,24,8);
        TextView note=new TextView(this);
        note.setText("Use the provisioned PKCS#12 and trust its issuing chain on the authorized client before browsing. No certificate or password is stored; re-import at the next launch.");
        fields.addView(note);
        EditText binding=inputField("This device's assigned private IPv4");
        EditText peer=inputField("Exact management client IPv4");
        EditText host=inputField("Exact certificate DNS name or IPv4 (SAN)");
        EditText pass=maskedField("PKCS#12 passphrase");
        fields.addView(binding);
        fields.addView(peer);
        fields.addView(host);
        fields.addView(pass);
        TextView feedback=new TextView(this);
        feedback.setTextColor(Color.rgb(180,32,32));
        fields.addView(feedback);
        AlertDialog dialog=new AlertDialog.Builder(this)
            .setTitle("Provisioned HTTPS listener")
            .setView(fields).setPositiveButton("Start HTTPS",null)
            .setNegativeButton("Cancel",null).create();
        dialog.setOnDismissListener(d -> pass.getText().clear());
        dialog.show();
        if(dialog.getWindow()!=null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if(binding.length()==0 || peer.length()==0 || host.length()==0 || pass.length()==0 || pass.length()>256) {
                feedback.setText("All four fields are required. The passphrase may have at most 256 characters.");
                return;
            }
            char[] secret=readChars(pass.getText());
            status.setText("Checking the supplied HTTPS server identity…");
            lan.startProvisionedTls(document,binding.getText().toString(),peer.getText().toString(),
                                     host.getText().toString(),secret,status::setText);
            dialog.dismiss();
        });
    }

    private EditText inputField(String label) {
        EditText field=new EditText(this);
        field.setHint(label);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }

    private void showAccountSetup() {
        LinearLayout fields=new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(24,8,24,8);
        TextView note=new TextView(this);
        note.setText("Choose a username and a unique password of 12–128 characters. Saving a custom account is optional for localhost and required for HTTPS LAN. It closes the active web listener and sessions; it does not start networking.");
        fields.addView(note);

        EditText username=new EditText(this);
        username.setHint("Management username");
        username.setSingleLine(true);
        username.setSaveEnabled(false);
        username.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        username.setText(V1LanConfig.savedUsername(this));
        fields.addView(username);
        EditText password=maskedField("New password");
        EditText confirmation=maskedField("Confirm password");
        fields.addView(password);
        fields.addView(confirmation);
        TextView feedback=new TextView(this);
        feedback.setTextColor(Color.rgb(180,32,32));
        fields.addView(feedback);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Local web account")
            .setView(fields).setPositiveButton("Save account",null)
            .setNegativeButton("Cancel",null).create();
        dialog.setOnDismissListener(d -> {password.getText().clear(); confirmation.getText().clear();});
        dialog.show();
        if(dialog.getWindow()!=null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name=username.getText().toString();
            if(!V1LanConfig.validUsername(name)) {
                feedback.setText("Username: 1–64 letters/digits plus . _ @ -; first character must be a letter or digit.");
                return;
            }
            int length=password.length();
            if(length<12 || length>128 || confirmation.length()!=length) {
                feedback.setText("Enter the same password twice (12–128 characters).");
                return;
            }
            char[] proposed=readChars(password.getText());
            char[] repeat=readChars(confirmation.getText());
            boolean transfer=false;
            try {
                if(!Arrays.equals(proposed,repeat)) {
                    feedback.setText("The passwords do not match.");
                    return;
                }
                status.setText("Saving the management account…");
                transfer=true;
                lan.provision(name,proposed,status::setText);
                dialog.dismiss();
            } finally {
                Arrays.fill(repeat,'\0');
                if(!transfer) Arrays.fill(proposed,'\0');
            }
        });
    }

    private EditText maskedField(String label) {
        EditText field=new EditText(this);
        field.setHint(label);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setTransformationMethod(PasswordTransformationMethod.getInstance());
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        return field;
    }

    private static char[] readChars(Editable value) {
        char[] result=new char[value.length()];
        value.getChars(0,result.length,result,0);
        return result;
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
            lan.operatorOpen(data.getData().toString());
        if (request == PICK_TLS && result == RESULT_OK && data != null && data.getData() != null)
            showTlsSetup(data.getData());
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

    @Override protected void onResume() {
        super.onResume();
        if(preview!=null) preview.setForeground(true);
        if(crossfade!=null) crossfade.setForeground(true);
    }

    @Override protected void onPause() {
        if(crossfade!=null) crossfade.setForeground(false);
        if(preview!=null) preview.setForeground(false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        if(crossfade!=null) crossfade.close();
        if(preview!=null) preview.close();
        if (lan != null) lan.close();
        if (playback != null) playback.close();
        super.onDestroy();
    }
}








