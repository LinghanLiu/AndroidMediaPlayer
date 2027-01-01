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
    private PlaybackController playback;
    private V1SurfacePreview preview;
    private V1Crossfade crossfade;
    private V1HttpHost lan;
    private OsdMenuOverlay osdMenu;
    private AlertDialog webControlDialog;
    private String webActionMessage="";
    private View blankLayer;
    private BootWebRuntime managedBoot;
    private final Object screenToken=new Object();
    private PlaybackController.Listener screenListener;
    private SurfaceView attachedVideo;
    private V1StillSurface attachedStill;
    private ProjectionGlView projectionGl;
    private View stoppedCurtainView;
    private boolean projectionEnabled;
    private volatile boolean fbcDisabledRequested;
    private volatile int lastAppliedSystemRotation = -1;
    private boolean screenResumed, screenWasReady;

    private boolean ownsScreen() {return managedBoot==null || managedBoot.isScreen(screenToken);}
    private void refreshDisplay() {
        if(managedBoot==null || !ownsScreen())return;
        // Hold screen readiness across the existing video/still SurfaceView exchange.
        if(screenResumed && (attachedVideo!=null && attachedVideo.getHolder().getSurface().isValid() ||
                            attachedStill!=null && attachedStill.getHolder().getSurface().isValid() ||
                            projectionGl!=null && projectionGl.currentVideoSurface()!=null && projectionGl.currentVideoSurface().isValid()))
            screenWasReady=true;
        managedBoot.displayReady(screenToken,screenResumed && screenWasReady);
    }

    public PlaybackController getPlaybackController() { return playback; }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(BootWebRuntime.supported(this)) {
            managedBoot=BootWebRuntime.attachScreen(this,screenToken);
            playback=managedBoot.playback; preview=managedBoot.preview; lan=managedBoot.lan;
        } else {
            playback=new PlaybackController(this);
            preview=new V1SurfacePreview(playback);
            lan=new V1HttpHost(this,playback,preview);
        }
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        SurfaceView surface=new SurfaceView(this);
        attachedVideo=surface;
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        final boolean[] fillVideo={false};
        final double[] videoRatio={0d};
        Runnable layoutVideo=() -> {
            if(!ownsScreen())return;
            int w=surface.getWidth(),h=surface.getHeight();
            if(w<1 || h<1) return;
            DisplayGeometry.Bounds b=DisplayGeometry.fit(w,h,videoRatio[0],fillVideo[0]);
            surface.setPivotX(w*0.5f);
            surface.setPivotY(h*0.5f);
            float sx=b.width/(float)w,sy=b.height/(float)h;
            if(surface.getScaleX()!=sx) surface.setScaleX(sx);
            if(surface.getScaleY()!=sy) surface.setScaleY(sy);
            preview.setVideoAspect(fillVideo[0],videoRatio[0]);
            if(crossfade!=null) crossfade.setVideoAspect(fillVideo[0],videoRatio[0]);
        };
        surface.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> layoutVideo.run());
        playback.setVideoGeometryListener((fill,ratio) -> {
            fillVideo[0]=fill;videoRatio[0]=ratio;layoutVideo.run();
            if (projectionGl != null) projectionGl.setVideoAspect(fill, ratio);
        });
        playback.setVideoRotationListener(deg -> {
            if (projectionGl != null) projectionGl.setVideoRotation(deg);
        });
        playback.setGlSurfaceResetCallback(() -> {
            if (projectionEnabled && projectionGl != null) {
                projectionGl.resetVideoSurface();
            } else if (!projectionEnabled && attachedVideo != null) {
                // Force Android to recreate SurfaceView's BLASTBufferQueue after RGA2 ANativeWindow_lock
                // so the next hardware MediaCodec does not fail with nativeWindowConnect (-22).
                attachedVideo.setVisibility(View.GONE);
                attachedVideo.post(() -> {
                    if (!projectionEnabled && attachedVideo != null) {
                        attachedVideo.setVisibility(View.VISIBLE);
                    }
                });
            }
        });
        V1StillSurface stillSurface=new V1StillSurface(this);
        attachedStill=stillSurface;
        root.addView(stillSurface,new FrameLayout.LayoutParams(-1,-1));
        playback.setStillSurface(stillSurface,visible -> {
            if (projectionEnabled && projectionGl != null) {
                // Only lock GL into still mode when a still becomes visible.
                // When hiding a still during session teardown, wait for PLAYING/onFrameAvailable
                // rather than prematurely exposing an unlatched/stale OES video texture.
                if (visible) projectionGl.setVideoActive(false);
            } else {
                surface.setVisibility(visible?View.INVISIBLE:View.VISIBLE);
            }
        });
        stillSurface.setBitmapMirror(bmp -> {
            if (projectionGl != null) projectionGl.presentStill(bmp);
        });
        stillSurface.setFillMirror(fill -> {
            if (projectionGl != null) projectionGl.setStillFill(fill);
        });
        preview.setStillView(stillSurface);
        stillSurface.setSurfaceChanged(() -> {
            if(ownsScreen()){preview.stillSurfaceChanged();refreshDisplay();}
        });

        // Add projectionGl BEFORE stoppedCurtain and ndiPlaceholder so those overlay views
        // (black stop curtain & NDI connecting placeholder) render cleanly ABOVE the GL surface!
        projectionGl = new ProjectionGlView(this, new ProjectionGlView.SurfaceListener() {
            @Override public void onVideoSurfaceReady(android.view.Surface glSurface) {
                if (ownsScreen() && projectionEnabled && glSurface != null && glSurface.isValid()) {
                    playback.setSurface(glSurface);
                    refreshDisplay();
                }
            }
            @Override public void onVideoSurfaceDestroyed() {
                if (ownsScreen() && projectionEnabled) {
                    playback.setSurface(null);
                }
            }
        });
        projectionGl.setZOrderMediaOverlay(true);
        projectionGl.setVisibility(View.GONE);
        root.addView(projectionGl, new FrameLayout.LayoutParams(-1, -1));
        // SurfaceView may retain the last hardware frame after native release.
        // This noninteractive ordinary View blacks playback only, with controls above it.
        View stoppedCurtain=new View(this);
        stoppedCurtainView = stoppedCurtain;
        stoppedCurtain.setBackgroundColor(Color.BLACK);
        stoppedCurtain.setVisibility(View.GONE);
        root.addView(stoppedCurtain,new FrameLayout.LayoutParams(-1,-1));

        final android.widget.LinearLayout ndiPlaceholder = new android.widget.LinearLayout(this);
        ndiPlaceholder.setOrientation(android.widget.LinearLayout.VERTICAL);
        ndiPlaceholder.setGravity(android.view.Gravity.CENTER);
        ndiPlaceholder.setBackgroundColor(0xFF0A0F18);
        ndiPlaceholder.setVisibility(View.GONE);
        float dp = getResources().getDisplayMetrics().density;
        android.widget.TextView ndiBadge = new android.widget.TextView(this);
        ndiBadge.setText("NDI LIVE");
        ndiBadge.setTextColor(0xFF34D399);
        ndiBadge.setTextSize(16f);
        ndiBadge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        ndiBadge.setLetterSpacing(0.18f);
        android.graphics.drawable.GradientDrawable badgeBg = new android.graphics.drawable.GradientDrawable();
        badgeBg.setColor(0x2610B981);
        badgeBg.setStroke(Math.max(1, (int) (1.5f * dp)), 0x9934D399);
        badgeBg.setCornerRadius(999f);
        ndiBadge.setBackground(badgeBg);
        ndiBadge.setPadding((int) (22 * dp), (int) (8 * dp), (int) (22 * dp), (int) (8 * dp));
        android.widget.LinearLayout.LayoutParams badgeLp = new android.widget.LinearLayout.LayoutParams(-2, -2);
        badgeLp.bottomMargin = (int) (22 * dp);
        ndiPlaceholder.addView(ndiBadge, badgeLp);

        android.widget.TextView ndiTitle = new android.widget.TextView(this);
        ndiTitle.setText("正在接入 NDI 实时信号…");
        ndiTitle.setTextColor(0xFFF1F5F9);
        ndiTitle.setTextSize(28f);
        ndiTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        android.widget.LinearLayout.LayoutParams titleLp = new android.widget.LinearLayout.LayoutParams(-2, -2);
        titleLp.bottomMargin = (int) (10 * dp);
        ndiPlaceholder.addView(ndiTitle, titleLp);

        final android.widget.TextView ndiSourceLabel = new android.widget.TextView(this);
        ndiSourceLabel.setText("");
        ndiSourceLabel.setTextColor(0xFF94A3B8);
        ndiSourceLabel.setTextSize(16f);
        ndiPlaceholder.addView(ndiSourceLabel, new android.widget.LinearLayout.LayoutParams(-2, -2));
        root.addView(ndiPlaceholder, new FrameLayout.LayoutParams(-1, -1));
        V1MediaReveal mediaReveal=new V1MediaReveal(this);
        root.addView(mediaReveal,new FrameLayout.LayoutParams(-1,-1));
        crossfade=new V1Crossfade(this,surface,stillSurface,preview,stoppedCurtain,mediaReveal);
        crossfade.setVideoAspect(fillVideo[0],videoRatio[0]);
        root.addView(crossfade.plane,new FrameLayout.LayoutParams(-1,-1));
        playback.setSwitchEffects(crossfade);
        blankLayer=new View(this);
        blankLayer.setBackgroundColor(Color.BLACK);
        blankLayer.setVisibility(View.GONE);

        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                if(ownsScreen()){
                    preview.setSurfaceView(surface);
                    if (!projectionEnabled) playback.setSurface(holder.getSurface());
                    refreshDisplay();
                }
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if(ownsScreen()){preview.setSurfaceView(surface);refreshDisplay();}
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if(ownsScreen()){
                    preview.setSurfaceView(null);
                    if (!projectionEnabled) playback.setSurface(null);
                    refreshDisplay();
                }
            }
        });

        root.addView(blankLayer, new FrameLayout.LayoutParams(-1, -1));
        blankLayer.setClickable(true);
        blankLayer.setOnClickListener(v -> playback.setBlank(false));

        osdMenu = new OsdMenuOverlay(this, new OsdMenuOverlay.Actions() {
            @Override public PlaybackController.Snapshot snapshot() { return playback.getState(); }
            @Override public String webStatus() { return lan.managementStatus(); }
            @Override public MultiBoxSync.Status syncStatus() { return lan.syncStatus(); }
            @Override public void cycleSyncRole() { lan.cycleSyncRole(() -> { if (osdMenu != null) osdMenu.refreshState(); }); }
            @Override public void openNetworkSetup() { showNetworkSetupDialog(); }
            @Override public void openLocalFile() { launchLocalFilePicker(); }
            @Override public void showDeviceDetails() { showWebManagement(); }
            @Override public void openFactoryLauncher() { launchFactoryLauncher(); }
        });
        root.addView(osdMenu, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        root.requestFocus();
        NetworkSetupManager.ensureDualNicLocalRoutesAsync();
        lan.observe(message -> {
            if (osdMenu != null && osdMenu.isOpen()) osdMenu.refreshState();
            updateWebControlDialog();
        });
        lan.observeScalableLut(lut -> {
            if (projectionGl != null) projectionGl.setScalableLut(lut);
        });
        lan.observeProjectionMask(mask -> {
            if (projectionGl != null) projectionGl.setUserMask(mask);
        });
        lan.observeSourcePreSliced(preSliced -> {
            if (projectionGl != null) projectionGl.setSourcePreSliced(Boolean.TRUE.equals(preSliced));
        });
        lan.setGlFpsSupplier(() -> projectionGl != null ? projectionGl.measuredFps() : 0f);
        lan.observeProjection(this::applyProjectionConfig);

        screenListener=event -> {
            if(!ownsScreen())return;
            blankLayer.setVisibility(event.snapshot.blank ? View.VISIBLE : View.GONE);
            if(event.type==PlaybackController.EventType.STOPPED) {
                stoppedCurtain.setVisibility(projectionEnabled ? View.GONE : View.VISIBLE);
                ndiPlaceholder.setVisibility(View.GONE);
                if (projectionGl != null) {
                    projectionGl.clearNdiPlaceholder(false);
                    projectionGl.setVideoSuppressed(true);
                }
            } else if(event.type==PlaybackController.EventType.PREPARING && "ndi".equals(event.snapshot.mediaKind)) {
                String srcName = event.snapshot.source != null ? event.snapshot.source : "";
                ndiSourceLabel.setText(srcName);
                ndiSourceLabel.setVisibility(srcName.isEmpty() ? View.GONE : View.VISIBLE);
                if (projectionEnabled && projectionGl != null) {
                    stoppedCurtain.setVisibility(View.GONE);
                    ndiPlaceholder.setVisibility(View.GONE);
                    projectionGl.showNdiPlaceholder(srcName);
                } else {
                    stoppedCurtain.setVisibility(View.VISIBLE);
                    ndiPlaceholder.setVisibility(View.VISIBLE);
                    if (projectionGl != null) projectionGl.setVideoSuppressed(true);
                }
            } else if(event.type==PlaybackController.EventType.PREPARING || event.type==PlaybackController.EventType.ERROR) {
                ndiPlaceholder.setVisibility(View.GONE);
                if (projectionGl != null) {
                    projectionGl.clearNdiPlaceholder(false);
                    // Suppress trailing/unlatched OES video frames while preparing a new source or on error.
                    projectionGl.setVideoSuppressed(true);
                }
            } else if(event.snapshot.phase==PlaybackController.Phase.PLAYING &&
                      (event.snapshot.videoOutputReady || event.snapshot.imageOutputReady)) {
                // Never reveal a still-cached screen during preparation or an audio-only run.
                stoppedCurtain.setVisibility(View.GONE);
                ndiPlaceholder.setVisibility(View.GONE);
                if (projectionGl != null) {
                    boolean isStill = "image".equals(event.snapshot.mediaKind) || "welcome".equals(event.snapshot.mediaKind);
                    projectionGl.clearNdiPlaceholder(!isStill);
                    projectionGl.setVideoSuppressed(false);
                    projectionGl.setVideoActive(!isStill);
                }
            }
            crossfade.observe(event);
            if (event.type == PlaybackController.EventType.ACCEPTED) return;
            if (osdMenu != null && osdMenu.isOpen()) osdMenu.refreshState();
        };
        playback.addListener(screenListener);
    }

    private void launchFactoryLauncher() {
        Intent home = new Intent(Intent.ACTION_MAIN);
        home.addCategory(Intent.CATEGORY_HOME);
        java.util.List<android.content.pm.ResolveInfo> candidates = getPackageManager().queryIntentActivities(home, 0);
        android.content.ComponentName chosen = null;
        for (android.content.pm.ResolveInfo ri : candidates) {
            if (ri.activityInfo == null || getPackageName().equals(ri.activityInfo.packageName)) continue;
            android.content.ComponentName cn = new android.content.ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
            if ("com.hisight.mslauncher".equals(ri.activityInfo.packageName)) {
                chosen = cn;
                break;
            }
            if (chosen == null) chosen = cn;
        }
        try {
            if (chosen != null) {
                Intent launch = new Intent(Intent.ACTION_MAIN);
                launch.addCategory(Intent.CATEGORY_HOME);
                launch.setComponent(chosen);
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            } else {
                startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        } catch (RuntimeException e) {
            android.widget.Toast.makeText(this, "无法打开原厂桌面", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void launchLocalFilePicker() {
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Include raw streams and samples whose document provider labels them octet-stream.
        intent.setType("*/*");
        try { startActivityForResult(intent, PICK_MEDIA); }
        catch (android.content.ActivityNotFoundException noPicker) {
            android.widget.Toast.makeText(this, "当前系统未安装文件选择器", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void showWebManagement() {
        AlertDialog.Builder web=new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("智播系统 · 后台与设备详情")
            .setMessage(webControlMessage())
            .setNegativeButton("关闭", null);
        webControlDialog=web.create();
        AlertDialog showing=webControlDialog;
        showing.setOnDismissListener(d -> { if(webControlDialog==showing) webControlDialog=null; });
        showing.show();
    }

    private static android.graphics.drawable.GradientDrawable makePillBg(int fill, int stroke, float radiusPx, int strokePx) {
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0) gd.setStroke(strokePx, stroke);
        return gd;
    }

    private static android.graphics.drawable.StateListDrawable makeActionBtnBg(int normalFill, int focusFill, int stroke, float radiusPx, float dp) {
        android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
        int sw = Math.max(1, (int)(1.5f * dp));
        sld.addState(new int[]{ android.R.attr.state_focused }, makePillBg(focusFill, 0xFF38BDF8, radiusPx, Math.max(2, (int)(2 * dp))));
        sld.addState(new int[]{ android.R.attr.state_pressed }, makePillBg(focusFill, 0xFF38BDF8, radiusPx, sw));
        sld.addState(new int[]{}, makePillBg(normalFill, stroke, radiusPx, sw));
        return sld;
    }

    private void showNetworkSetupDialog() {
        lan.probeCluster();
        float dp = getResources().getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(makePillBg(0xF50F172A, 0xFF334155, 18 * dp, Math.max(1, (int)(1.2f * dp))));
        root.setPadding((int)(22 * dp), (int)(18 * dp), (int)(22 * dp), (int)(18 * dp));

        // 1. Header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView brandPill = new TextView(this);
        brandPill.setText("智播系统");
        brandPill.setTextColor(0xFF042F2E);
        brandPill.setTextSize(12f);
        brandPill.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        brandPill.setBackground(makePillBg(0xFF2DD4BF, 0, 999 * dp, 0));
        brandPill.setPadding((int)(10 * dp), (int)(3 * dp), (int)(10 * dp), (int)(3 * dp));
        header.addView(brandPill, new LinearLayout.LayoutParams(-2, -2));

        TextView titleView = new TextView(this);
        titleView.setText("网络设置与无线配网");
        titleView.setTextColor(0xFFF8FAFC);
        titleView.setTextSize(18f);
        titleView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, -2, 1f);
        titleLp.leftMargin = (int)(10 * dp);
        header.addView(titleView, titleLp);

        final TextView peerBadge = new TextView(this);
        peerBadge.setTextColor(0xFF94A3B8);
        peerBadge.setTextSize(12f);
        peerBadge.setBackground(makePillBg(0xFF1E293B, 0xFF334155, 999 * dp, Math.max(1, (int) dp)));
        peerBadge.setPadding((int)(10 * dp), (int)(3 * dp), (int)(10 * dp), (int)(3 * dp));
        header.addView(peerBadge, new LinearLayout.LayoutParams(-2, -2));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // 2. Two-column NIC status cards (eth0 | wlan0)
        LinearLayout cardsRow = new LinearLayout(this);
        cardsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams cardsLp = new LinearLayout.LayoutParams(-1, -2);
        cardsLp.topMargin = (int)(14 * dp);

        LinearLayout ethCard = new LinearLayout(this);
        ethCard.setOrientation(LinearLayout.HORIZONTAL);
        ethCard.setGravity(android.view.Gravity.CENTER_VERTICAL);
        ethCard.setBackground(makePillBg(0xFF162033, 0xFF273549, 12 * dp, Math.max(1, (int) dp)));
        ethCard.setPadding((int)(14 * dp), (int)(10 * dp), (int)(12 * dp), (int)(10 * dp));
        LinearLayout ethTextCol = new LinearLayout(this);
        ethTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView ethTitle = new TextView(this);
        ethTitle.setText("有线网络 · eth0");
        ethTitle.setTextColor(0xFF94A3B8);
        ethTitle.setTextSize(11.5f);
        final TextView ethValue = new TextView(this);
        ethValue.setTextColor(0xFFF1F5F9);
        ethValue.setTextSize(13.5f);
        ethValue.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        ethValue.setSingleLine(true);
        ethValue.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ethTextCol.addView(ethTitle);
        ethTextCol.addView(ethValue);
        ethCard.addView(ethTextCol, new LinearLayout.LayoutParams(0, -2, 1f));
        final Button ethToggleBtn = new Button(this);
        ethToggleBtn.setText("关闭有线");
        ethToggleBtn.setAllCaps(false);
        ethToggleBtn.setTextColor(0xFFE2E8F0);
        ethToggleBtn.setTextSize(11.5f);
        ethToggleBtn.setMinWidth(0);
        ethToggleBtn.setMinimumWidth(0);
        ethToggleBtn.setMinHeight(0);
        ethToggleBtn.setMinimumHeight(0);
        ethToggleBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 8 * dp, dp));
        ethToggleBtn.setPadding((int)(10 * dp), (int)(6 * dp), (int)(10 * dp), (int)(6 * dp));
        LinearLayout.LayoutParams ethBtnLp = new LinearLayout.LayoutParams(-2, -2);
        ethBtnLp.leftMargin = (int)(8 * dp);
        ethCard.addView(ethToggleBtn, ethBtnLp);
        LinearLayout.LayoutParams ethLp = new LinearLayout.LayoutParams(0, -2, 1f);
        ethLp.rightMargin = (int)(6 * dp);
        cardsRow.addView(ethCard, ethLp);

        LinearLayout wifiCard = new LinearLayout(this);
        wifiCard.setOrientation(LinearLayout.HORIZONTAL);
        wifiCard.setGravity(android.view.Gravity.CENTER_VERTICAL);
        wifiCard.setBackground(makePillBg(0xFF162033, 0xFF273549, 12 * dp, Math.max(1, (int) dp)));
        wifiCard.setPadding((int)(14 * dp), (int)(10 * dp), (int)(12 * dp), (int)(10 * dp));
        LinearLayout wifiTextCol = new LinearLayout(this);
        wifiTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView wifiTitle = new TextView(this);
        wifiTitle.setText("无线网络 · wlan0");
        wifiTitle.setTextColor(0xFF94A3B8);
        wifiTitle.setTextSize(11.5f);
        final TextView wifiValue = new TextView(this);
        wifiValue.setTextColor(0xFFF1F5F9);
        wifiValue.setTextSize(13.5f);
        wifiValue.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        wifiValue.setSingleLine(true);
        wifiValue.setEllipsize(android.text.TextUtils.TruncateAt.END);
        wifiTextCol.addView(wifiTitle);
        wifiTextCol.addView(wifiValue);
        wifiCard.addView(wifiTextCol, new LinearLayout.LayoutParams(0, -2, 1f));
        final Button wifiDisconnectBtn = new Button(this);
        wifiDisconnectBtn.setText("断开");
        wifiDisconnectBtn.setAllCaps(false);
        wifiDisconnectBtn.setTextColor(0xFFFECACA);
        wifiDisconnectBtn.setTextSize(11.5f);
        wifiDisconnectBtn.setMinWidth(0);
        wifiDisconnectBtn.setMinimumWidth(0);
        wifiDisconnectBtn.setMinHeight(0);
        wifiDisconnectBtn.setMinimumHeight(0);
        wifiDisconnectBtn.setBackground(makeActionBtnBg(0x667F1D1D, 0x99991B1B, 0xFFEF4444, 8 * dp, dp));
        wifiDisconnectBtn.setPadding((int)(10 * dp), (int)(6 * dp), (int)(10 * dp), (int)(6 * dp));
        wifiDisconnectBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams wdLp = new LinearLayout.LayoutParams(-2, -2);
        wdLp.leftMargin = (int)(6 * dp);
        wifiCard.addView(wifiDisconnectBtn, wdLp);
        final Button wifiToggleBtn = new Button(this);
        wifiToggleBtn.setText("关闭Wi-Fi");
        wifiToggleBtn.setAllCaps(false);
        wifiToggleBtn.setTextColor(0xFFE2E8F0);
        wifiToggleBtn.setTextSize(11.5f);
        wifiToggleBtn.setMinWidth(0);
        wifiToggleBtn.setMinimumWidth(0);
        wifiToggleBtn.setMinHeight(0);
        wifiToggleBtn.setMinimumHeight(0);
        wifiToggleBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 8 * dp, dp));
        wifiToggleBtn.setPadding((int)(10 * dp), (int)(6 * dp), (int)(10 * dp), (int)(6 * dp));
        LinearLayout.LayoutParams wtLp = new LinearLayout.LayoutParams(-2, -2);
        wtLp.leftMargin = (int)(6 * dp);
        wifiCard.addView(wifiToggleBtn, wtLp);
        LinearLayout.LayoutParams wifiLp = new LinearLayout.LayoutParams(0, -2, 1.15f);
        wifiLp.leftMargin = (int)(6 * dp);
        cardsRow.addView(wifiCard, wifiLp);
        root.addView(cardsRow, cardsLp);

        // 3. Compact AP + LAN info strip
        final TextView extraInfo = new TextView(this);
        extraInfo.setTextColor(0xFF94A3B8);
        extraInfo.setTextSize(12f);
        extraInfo.setLineSpacing(3 * dp, 1f);
        extraInfo.setBackground(makePillBg(0xCC0B1220, 0xFF1E293B, 10 * dp, Math.max(1, (int) dp)));
        extraInfo.setPadding((int)(12 * dp), (int)(8 * dp), (int)(12 * dp), (int)(8 * dp));
        LinearLayout.LayoutParams extraLp = new LinearLayout.LayoutParams(-1, -2);
        extraLp.topMargin = (int)(8 * dp);
        root.addView(extraInfo, extraLp);

        // 4. Live feedback banner
        final TextView feedbackView = new TextView(this);
        feedbackView.setTextColor(0xFF7DD3FC);
        feedbackView.setTextSize(12.5f);
        feedbackView.setBackground(makePillBg(0x660C4A6E, 0x8038BDF8, 10 * dp, Math.max(1, (int) dp)));
        feedbackView.setPadding((int)(12 * dp), (int)(7 * dp), (int)(12 * dp), (int)(7 * dp));
        feedbackView.setText("遥控器 ↑↓ 选择 Wi-Fi，按 OK 键输入密码连接");
        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(-1, -2);
        fbLp.topMargin = (int)(10 * dp);
        root.addView(feedbackView, fbLp);

        // 5. Styled Wi-Fi list
        final java.util.List<NetworkSetupManager.WifiEntry> wifiItems = new java.util.ArrayList<>();
        final android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return Math.max(1, wifiItems.size()); }
            @Override public Object getItem(int pos) { return pos < wifiItems.size() ? wifiItems.get(pos) : null; }
            @Override public long getItemId(int pos) { return pos; }
            @Override public View getView(int pos, View convertView, android.view.ViewGroup parent) {
                LinearLayout row = new LinearLayout(PlayerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding((int)(12 * dp), (int)(10 * dp), (int)(12 * dp), (int)(10 * dp));
                android.graphics.drawable.StateListDrawable rowBg = new android.graphics.drawable.StateListDrawable();
                rowBg.addState(new int[]{ android.R.attr.state_selected }, makePillBg(0xFF12344D, 0xFF38BDF8, 10 * dp, Math.max(2, (int)(1.8f * dp))));
                rowBg.addState(new int[]{ android.R.attr.state_pressed }, makePillBg(0xFF12344D, 0xFF38BDF8, 10 * dp, Math.max(2, (int)(1.5f * dp))));
                rowBg.addState(new int[]{}, makePillBg(0xFF162033, 0xFF233044, 10 * dp, Math.max(1, (int) dp)));
                row.setBackground(rowBg);

                if (wifiItems.isEmpty()) {
                    TextView empty = new TextView(PlayerActivity.this);
                    boolean wifiOn = NetworkSetupManager.currentSummary(PlayerActivity.this).wifiEnabled;
                    empty.setText(wifiOn ? "未扫描到附近 Wi-Fi（请点击「重新扫描」重试）" : "无线网络已关闭（点击上方「开启Wi-Fi」重新启用）");
                    empty.setTextColor(0xFF94A3B8);
                    empty.setTextSize(13.5f);
                    row.addView(empty);
                    return row;
                }
                NetworkSetupManager.WifiEntry w = wifiItems.get(pos);
                int bars = w.signalBars();
                String sigTxt = bars >= 4 ? "强" : bars == 3 ? "良" : bars == 2 ? "中" : "弱";
                int sigBg = bars >= 4 ? 0x3310B981 : bars == 3 ? 0x3338BDF8 : bars == 2 ? 0x33F59E0B : 0x33F43F5E;
                int sigFg = bars >= 4 ? 0xFF34D399 : bars == 3 ? 0xFF7DD3FC : bars == 2 ? 0xFFFBBF24 : 0xFFFB7185;

                TextView sigPill = new TextView(PlayerActivity.this);
                sigPill.setText(sigTxt);
                sigPill.setTextColor(sigFg);
                sigPill.setTextSize(11.5f);
                sigPill.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                sigPill.setGravity(android.view.Gravity.CENTER);
                sigPill.setBackground(makePillBg(sigBg, sigFg & 0x66FFFFFF, 6 * dp, Math.max(1, (int) dp)));
                sigPill.setPadding((int)(8 * dp), (int)(3 * dp), (int)(8 * dp), (int)(3 * dp));
                row.addView(sigPill, new LinearLayout.LayoutParams(-2, -2));

                TextView ssidTv = new TextView(PlayerActivity.this);
                ssidTv.setText(w.ssid);
                ssidTv.setTextColor(w.connected ? 0xFF5EEAD4 : 0xFFF1F5F9);
                ssidTv.setTextSize(14.5f);
                ssidTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                ssidTv.setSingleLine(true);
                ssidTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, -2, 1f);
                sLp.leftMargin = (int)(10 * dp);
                sLp.rightMargin = (int)(8 * dp);
                row.addView(ssidTv, sLp);

                TextView bandPill = new TextView(PlayerActivity.this);
                bandPill.setText(w.is5Ghz() ? "5G" : "2.4G");
                bandPill.setTextColor(w.is5Ghz() ? 0xFF38BDF8 : 0xFF94A3B8);
                bandPill.setTextSize(11f);
                bandPill.setBackground(makePillBg(0xFF0F172A, 0xFF334155, 6 * dp, Math.max(1, (int) dp)));
                bandPill.setPadding((int)(7 * dp), (int)(2 * dp), (int)(7 * dp), (int)(2 * dp));
                row.addView(bandPill, new LinearLayout.LayoutParams(-2, -2));

                TextView statePill = new TextView(PlayerActivity.this);
                if (w.connected) {
                    statePill.setText("已连接");
                    statePill.setTextColor(0xFF34D399);
                    statePill.setBackground(makePillBg(0x2E10B981, 0x8034D399, 6 * dp, Math.max(1, (int) dp)));
                } else {
                    statePill.setText("OPEN".equals(w.security) ? "开放" : "加密");
                    statePill.setTextColor(0xFFCBD5E1);
                    statePill.setBackground(makePillBg(0xFF1E293B, 0xFF334155, 6 * dp, Math.max(1, (int) dp)));
                }
                statePill.setTextSize(11f);
                statePill.setPadding((int)(8 * dp), (int)(2 * dp), (int)(8 * dp), (int)(2 * dp));
                LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-2, -2);
                stLp.leftMargin = (int)(6 * dp);
                row.addView(statePill, stLp);
                return row;
            }
        };

        final android.widget.ListView listView = new android.widget.ListView(this);
        listView.setAdapter(adapter);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        listView.setDividerHeight((int)(6 * dp));
        listView.setSelector(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        listView.setFocusable(true);
        listView.setItemsCanFocus(false);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(-1, (int)(250 * dp));
        listLp.topMargin = (int)(10 * dp);
        root.addView(listView, listLp);

        // 6. Styled footer action buttons
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(-1, -2);
        footLp.topMargin = (int)(14 * dp);

        final Button rescanBtn = new Button(this);
        rescanBtn.setText("重新扫描");
        rescanBtn.setAllCaps(false);
        rescanBtn.setTextColor(0xFFFFFFFF);
        rescanBtn.setTextSize(13.5f);
        rescanBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        rescanBtn.setBackground(makeActionBtnBg(0xFF0284C7, 0xFF0369A1, 0xFF38BDF8, 10 * dp, dp));
        rescanBtn.setPadding((int)(18 * dp), (int)(9 * dp), (int)(18 * dp), (int)(9 * dp));
        footer.addView(rescanBtn, new LinearLayout.LayoutParams(-2, -2));

        EmergencyApManager apInit = lan.emergencyAp();
        final Button apBtn = new Button(this);
        apBtn.setText((apInit != null && apInit.isApActive()) ? "关闭应急热点" : "开启应急热点");
        apBtn.setAllCaps(false);
        apBtn.setTextColor(0xFFE2E8F0);
        apBtn.setTextSize(13.5f);
        apBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 10 * dp, dp));
        apBtn.setPadding((int)(16 * dp), (int)(9 * dp), (int)(16 * dp), (int)(9 * dp));
        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(-2, -2);
        apLp.leftMargin = (int)(10 * dp);
        footer.addView(apBtn, apLp);

        View spacer = new View(this);
        footer.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        final Button closeBtn = new Button(this);
        closeBtn.setText("关闭");
        closeBtn.setAllCaps(false);
        closeBtn.setTextColor(0xFFCBD5E1);
        closeBtn.setTextSize(13.5f);
        closeBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 10 * dp, dp));
        closeBtn.setPadding((int)(18 * dp), (int)(9 * dp), (int)(18 * dp), (int)(9 * dp));
        footer.addView(closeBtn, new LinearLayout.LayoutParams(-2, -2));
        root.addView(footer, footLp);

        final NetworkSetupManager.NetSummary[] latestSummary = { NetworkSetupManager.currentSummary(this) };
        final Runnable refreshAll = () -> {
            NetworkSetupManager.NetSummary sum = NetworkSetupManager.currentSummary(this);
            latestSummary[0] = sum;
            java.util.List<LanDiscoveryManager.Peer> peers = lan.discoveredPeers();
            peerBadge.setText("局域网设备 " + peers.size() + " 台");
            ethToggleBtn.setText(sum.ethEnabled ? "关闭有线" : "开启有线");
            if (!sum.ethIp.isEmpty()) {
                ethValue.setText("●  " + sum.ethIp);
                ethValue.setTextColor(0xFF34D399);
            } else {
                ethValue.setText(sum.ethEnabled ? "○  未连接" : "○  已关闭");
                ethValue.setTextColor(0xFF64748B);
            }
            wifiToggleBtn.setText(sum.wifiEnabled ? "关闭Wi-Fi" : "开启Wi-Fi");
            boolean hasWifiConn = sum.wifiEnabled && (!sum.wifiIp.isEmpty() || !sum.wifiSsid.isEmpty());
            wifiDisconnectBtn.setVisibility(hasWifiConn ? View.VISIBLE : View.GONE);
            if (!sum.wifiIp.isEmpty()) {
                String sName = sum.wifiSsid.isEmpty() ? "已连接" : sum.wifiSsid;
                wifiValue.setText("●  " + sName + " · " + sum.wifiIp);
                wifiValue.setTextColor(0xFF38BDF8);
            } else {
                wifiValue.setText(sum.wifiEnabled ? "○  未连接" : "○  已关闭");
                wifiValue.setTextColor(0xFF64748B);
            }
            StringBuilder sb = new StringBuilder();
            EmergencyApManager ap = lan.emergencyAp();
            if (ap != null) {
                sb.append("应急热点：");
                if (ap.isApActive()) {
                    String apIp = ap.getApIp();
                    sb.append("已开启 · ").append(ap.getSsid()).append(" / 密码 ").append(ap.getPassword());
                    if (!apIp.isEmpty()) sb.append(" · http://").append(apIp).append("/");
                } else {
                    sb.append(ap.isAutoEnabled() ? "待命（无网 45 秒自动开启）" : "已关闭");
                }
            }
            if (!peers.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append("本机/集群：");
                for (int i = 0; i < Math.min(peers.size(), 3); i++) {
                    LanDiscoveryManager.Peer p = peers.get(i);
                    if (i > 0) sb.append("   |   ");
                    sb.append(p.name).append(p.self ? "[本机] " : " ")
                      .append(p.webUrl().isEmpty() ? p.primaryIp : p.webUrl());
                }
            }
            extraInfo.setText(sb.toString());
        };

        final Runnable scanWifiAsync = () -> {
            if (!NetworkSetupManager.currentSummary(this).wifiEnabled) {
                wifiItems.clear();
                adapter.notifyDataSetChanged();
                refreshAll.run();
                feedbackView.setText("无线网络已关闭，点击上方「开启Wi-Fi」可重新启用");
                return;
            }
            feedbackView.setText("正在扫描附近 Wi-Fi 与局域网设备…");
            lan.probeCluster();
            new Thread(() -> {
                java.util.List<NetworkSetupManager.WifiEntry> scanned = NetworkSetupManager.scanWifi(this, true);
                try { Thread.sleep(400L); } catch (InterruptedException ignored) { }
                if (scanned.isEmpty()) scanned = NetworkSetupManager.scanWifi(this, false);
                final java.util.List<NetworkSetupManager.WifiEntry> finalList = scanned;
                runOnUiThread(() -> {
                    wifiItems.clear();
                    wifiItems.addAll(finalList);
                    adapter.notifyDataSetChanged();
                    refreshAll.run();
                    feedbackView.setText("扫描完成：共发现 " + finalList.size() + " 个 Wi-Fi，按 OK 选择连接或断开");
                });
            }, "AMP-wifi-scan").start();
        };

        ethToggleBtn.setOnClickListener(v -> {
            boolean targetEnable = !latestSummary[0].ethEnabled;
            feedbackView.setText(targetEnable ? "正在开启有线网络 (eth0)…" : "正在关闭有线网络 (eth0)…");
            new Thread(() -> {
                String msg = NetworkSetupManager.setEthernetEnabled(targetEnable);
                runOnUiThread(() -> {
                    feedbackView.setText(msg);
                    refreshAll.run();
                });
            }, "AMP-eth-toggle").start();
        });

        wifiToggleBtn.setOnClickListener(v -> {
            boolean targetEnable = !latestSummary[0].wifiEnabled;
            feedbackView.setText(targetEnable ? "正在开启无线网络 (Wi-Fi)…" : "正在关闭无线网络 (Wi-Fi)…");
            new Thread(() -> {
                String msg = NetworkSetupManager.setWifiEnabled(this, targetEnable);
                runOnUiThread(() -> {
                    feedbackView.setText(msg);
                    refreshAll.run();
                    if (targetEnable) scanWifiAsync.run();
                    else { wifiItems.clear(); adapter.notifyDataSetChanged(); }
                });
            }, "AMP-wifi-toggle").start();
        });

        wifiDisconnectBtn.setOnClickListener(v -> {
            feedbackView.setText("正在断开当前 Wi-Fi 连接…");
            new Thread(() -> {
                String msg = NetworkSetupManager.disconnectWifi(this, true);
                runOnUiThread(() -> {
                    feedbackView.setText(msg);
                    refreshAll.run();
                    scanWifiAsync.run();
                });
            }, "AMP-wifi-disc").start();
        });

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= wifiItems.size()) return;
            NetworkSetupManager.WifiEntry entry = wifiItems.get(position);
            if (entry.connected) {
                showConnectedWifiActionDialog(entry, feedbackView, () -> {
                    refreshAll.run();
                    scanWifiAsync.run();
                });
                return;
            }
            if ("OPEN".equals(entry.security)) {
                feedbackView.setText("正在连接开放网络 " + entry.ssid + "…");
                new Thread(() -> {
                    EmergencyApManager ap = lan.emergencyAp();
                    if (ap != null && ap.isApActive()) ap.stopAp();
                    String msg = NetworkSetupManager.connectWifi(this, entry.ssid, entry.security, "");
                    runOnUiThread(() -> {
                        feedbackView.setText(msg);
                        refreshAll.run();
                        scanWifiAsync.run();
                    });
                }, "AMP-wifi-conn").start();
            } else {
                showWifiPasswordDialog(entry, feedbackView, () -> {
                    refreshAll.run();
                    scanWifiAsync.run();
                });
            }
        });

        AlertDialog dialog = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setView(root)
            .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        dialog.show();
        if (dialog.getWindow() != null) {
            int maxW = Math.min((int)(760 * dp), (int)(getResources().getDisplayMetrics().widthPixels * 0.88f));
            dialog.getWindow().setLayout(maxW, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
        }

        rescanBtn.setOnClickListener(v -> scanWifiAsync.run());
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        apBtn.setOnClickListener(v -> {
            EmergencyApManager ap = lan.emergencyAp();
            if (ap == null) return;
            boolean turnOn = !ap.isApActive();
            feedbackView.setText(turnOn ? "正在开启无网应急热点…" : "正在关闭应急热点…");
            new Thread(() -> {
                if (turnOn) ap.startAp(); else ap.stopAp();
                runOnUiThread(() -> {
                    apBtn.setText(ap.isApActive() ? "关闭应急热点" : "开启应急热点");
                    feedbackView.setText(ap.isApActive()
                            ? ("应急热点已开启：" + ap.getSsid() + " / 密码 " + ap.getPassword())
                            : "应急热点已关闭");
                    refreshAll.run();
                });
            }, "AMP-ap-toggle").start();
        });
        refreshAll.run();
        scanWifiAsync.run();
    }

    private void showConnectedWifiActionDialog(NetworkSetupManager.WifiEntry entry, TextView feedbackView, Runnable onDone) {
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackground(makePillBg(0xF80F172A, 0xFF334155, 16 * dp, Math.max(1, (int)(1.2f * dp))));
        wrap.setPadding((int)(22 * dp), (int)(18 * dp), (int)(22 * dp), (int)(18 * dp));

        TextView title = new TextView(this);
        title.setText("已连接 · " + entry.ssid);
        title.setTextColor(0xFFF8FAFC);
        title.setTextSize(17f);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        wrap.addView(title);

        TextView sub = new TextView(this);
        sub.setText("断开连接会同时忘记该网络，避免盒子自动重连");
        sub.setTextColor(0xFF94A3B8);
        sub.setTextSize(12.5f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
        subLp.topMargin = (int)(6 * dp);
        wrap.addView(sub, subLp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(android.view.Gravity.END);
        LinearLayout.LayoutParams bRowLp = new LinearLayout.LayoutParams(-1, -2);
        bRowLp.topMargin = (int)(18 * dp);

        Button cancelBtn = new Button(this);
        cancelBtn.setText("取消");
        cancelBtn.setAllCaps(false);
        cancelBtn.setTextColor(0xFFCBD5E1);
        cancelBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 10 * dp, dp));
        cancelBtn.setPadding((int)(16 * dp), (int)(8 * dp), (int)(16 * dp), (int)(8 * dp));
        btns.addView(cancelBtn, new LinearLayout.LayoutParams(-2, -2));

        Button reauthBtn = new Button(this);
        reauthBtn.setText("重输密码");
        reauthBtn.setAllCaps(false);
        reauthBtn.setTextColor(0xFFE2E8F0);
        reauthBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 10 * dp, dp));
        reauthBtn.setPadding((int)(16 * dp), (int)(8 * dp), (int)(16 * dp), (int)(8 * dp));
        LinearLayout.LayoutParams reLp = new LinearLayout.LayoutParams(-2, -2);
        reLp.leftMargin = (int)(8 * dp);
        if (!"OPEN".equals(entry.security)) btns.addView(reauthBtn, reLp);

        Button discBtn = new Button(this);
        discBtn.setText("断开连接");
        discBtn.setAllCaps(false);
        discBtn.setTextColor(0xFFFFFFFF);
        discBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        discBtn.setBackground(makeActionBtnBg(0xFFB91C1C, 0xFF991B1B, 0xFFF87171, 10 * dp, dp));
        discBtn.setPadding((int)(18 * dp), (int)(8 * dp), (int)(18 * dp), (int)(8 * dp));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(-2, -2);
        dLp.leftMargin = (int)(8 * dp);
        btns.addView(discBtn, dLp);
        wrap.addView(btns, bRowLp);

        AlertDialog actDlg = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setView(wrap)
            .create();
        if (actDlg.getWindow() != null) {
            actDlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        cancelBtn.setOnClickListener(v -> actDlg.dismiss());
        reauthBtn.setOnClickListener(v -> {
            actDlg.dismiss();
            showWifiPasswordDialog(entry, feedbackView, onDone);
        });
        discBtn.setOnClickListener(v -> {
            actDlg.dismiss();
            feedbackView.setText("正在断开 " + entry.ssid + "…");
            new Thread(() -> {
                String msg = NetworkSetupManager.disconnectWifi(this, true);
                runOnUiThread(() -> {
                    feedbackView.setText(msg);
                    onDone.run();
                });
            }, "AMP-wifi-disc").start();
        });
        actDlg.show();
        if (actDlg.getWindow() != null) {
            int maxW = Math.min((int)(460 * dp), (int)(getResources().getDisplayMetrics().widthPixels * 0.74f));
            actDlg.getWindow().setLayout(maxW, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private void showWifiPasswordDialog(NetworkSetupManager.WifiEntry entry, TextView feedbackView, Runnable onDone) {
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackground(makePillBg(0xF80F172A, 0xFF334155, 16 * dp, Math.max(1, (int)(1.2f * dp))));
        wrap.setPadding((int)(22 * dp), (int)(18 * dp), (int)(22 * dp), (int)(18 * dp));

        TextView title = new TextView(this);
        title.setText("连接 Wi-Fi · " + entry.ssid);
        title.setTextColor(0xFFF8FAFC);
        title.setTextSize(17f);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        wrap.addView(title);

        TextView sub = new TextView(this);
        sub.setText((entry.is5Ghz() ? "5GHz 频段" : "2.4GHz 频段") + " · WPA/WPA2 加密");
        sub.setTextColor(0xFF94A3B8);
        sub.setTextSize(12f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
        subLp.topMargin = (int)(4 * dp);
        wrap.addView(sub, subLp);

        EditText pwdInput = new EditText(this);
        pwdInput.setHint("请输入 Wi-Fi 密码（不少于 8 位）");
        pwdInput.setHintTextColor(0xFF64748B);
        pwdInput.setTextColor(0xFFF8FAFC);
        pwdInput.setTextSize(15f);
        pwdInput.setSingleLine(true);
        pwdInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        pwdInput.setBackground(makePillBg(0xFF1E293B, 0xFF38BDF8, 10 * dp, Math.max(1, (int)(1.2f * dp))));
        pwdInput.setPadding((int)(14 * dp), (int)(10 * dp), (int)(14 * dp), (int)(10 * dp));
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(-1, -2);
        inLp.topMargin = (int)(14 * dp);
        wrap.addView(pwdInput, inLp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(android.view.Gravity.END);
        LinearLayout.LayoutParams bRowLp = new LinearLayout.LayoutParams(-1, -2);
        bRowLp.topMargin = (int)(16 * dp);

        Button cancelBtn = new Button(this);
        cancelBtn.setText("取消");
        cancelBtn.setAllCaps(false);
        cancelBtn.setTextColor(0xFFCBD5E1);
        cancelBtn.setBackground(makeActionBtnBg(0xFF1E293B, 0xFF334155, 0xFF475569, 10 * dp, dp));
        cancelBtn.setPadding((int)(18 * dp), (int)(8 * dp), (int)(18 * dp), (int)(8 * dp));
        btns.addView(cancelBtn, new LinearLayout.LayoutParams(-2, -2));

        Button okBtn = new Button(this);
        okBtn.setText("立即连接");
        okBtn.setAllCaps(false);
        okBtn.setTextColor(0xFFFFFFFF);
        okBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        okBtn.setBackground(makeActionBtnBg(0xFF0284C7, 0xFF0369A1, 0xFF38BDF8, 10 * dp, dp));
        okBtn.setPadding((int)(20 * dp), (int)(8 * dp), (int)(20 * dp), (int)(8 * dp));
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(-2, -2);
        okLp.leftMargin = (int)(10 * dp);
        btns.addView(okBtn, okLp);
        wrap.addView(btns, bRowLp);

        AlertDialog pwdDlg = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setView(wrap)
            .create();
        if (pwdDlg.getWindow() != null) {
            pwdDlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        cancelBtn.setOnClickListener(v -> pwdDlg.dismiss());
        okBtn.setOnClickListener(v -> {
            String pwd = pwdInput.getText() == null ? "" : pwdInput.getText().toString();
            pwdDlg.dismiss();
            feedbackView.setText("正在连接 " + entry.ssid + "，请稍候…");
            new Thread(() -> {
                EmergencyApManager ap = lan.emergencyAp();
                if (ap != null && ap.isApActive()) ap.stopAp();
                String msg = NetworkSetupManager.connectWifi(this, entry.ssid, entry.security, pwd);
                runOnUiThread(() -> {
                    feedbackView.setText(msg);
                    onDone.run();
                });
            }, "AMP-wifi-conn").start();
        });
        pwdDlg.show();
        if (pwdDlg.getWindow() != null) {
            int maxW = Math.min((int)(460 * dp), (int)(getResources().getDisplayMetrics().widthPixels * 0.72f));
            pwdDlg.getWindow().setLayout(maxW, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private String webControlMessage() {
        StringBuilder sb = new StringBuilder();
        sb.append("网页后台：").append(lan.managementStatus().replaceFirst("^Web control:\\s*", ""));
        PlaybackController.Snapshot snap = playback.getState();
        if (snap != null) {
            sb.append("\n播放状态：").append(snap.phase);
            if (snap.videoDecoder != null && !snap.videoDecoder.isEmpty()) {
                sb.append("\n当前解码：").append(snap.videoDecoder);
                if (snap.outputFps > 0.1f) sb.append(String.format(java.util.Locale.US, " (%.1f fps)", snap.outputFps));
            }
            if (snap.error != null && !snap.error.isEmpty()) sb.append("\n最近错误：").append(snap.error);
        }
        MultiBoxSync.Status sync = lan.syncStatus();
        if (sync != null) {
            sb.append("\n多机同步：").append(sync.role).append(" · 组 #").append(sync.groupId);
            if ("slave".equals(sync.role)) {
                sb.append(sync.clockSynced ? (" · 已同步 (" + sync.driftMs + "ms, RTT " + sync.rttMs + "ms)") : " · 等待主机");
            } else if ("master".equals(sync.role)) {
                sb.append(" · 在线从机 ").append(sync.peers.size()).append(" 台");
            }
        }
        if (!webActionMessage.isEmpty()) sb.append("\n\n").append(webActionMessage);
        return sb.toString();
    }
    private void updateWebControlDialog() {
        if(webControlDialog!=null && webControlDialog.isShowing()) webControlDialog.setMessage(webControlMessage());
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_MEDIA && result == RESULT_OK && data != null && data.getData() != null)
            lan.operatorOpen(data.getData().toString());
    }

    private void playOrToggle() {
        switch (playback.getState().phase) {
            case PLAYING: case STARTING: playback.pause(); break;
            case PAUSED: case PREPARED: playback.resume(); break;
            default: lan.operatorPlay(); break;
        }
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (osdMenu != null && osdMenu.isOpen()) {
            if (osdMenu.handleKeyDown(keyCode, event)) return true;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_M:
            case KeyEvent.KEYCODE_F1:
            case KeyEvent.KEYCODE_F2:
                if (event.getRepeatCount() == 0 && osdMenu != null) osdMenu.toggle();
                return true;
            case KeyEvent.KEYCODE_B:
                if (event.getRepeatCount() == 0) playback.setBlank(!playback.getState().blank);
                return true;
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
                if (event.getRepeatCount() == 0 && playback.getState().blank) {
                    playback.setBlank(false);
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0) playOrToggle();
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_S:
                if (event.getRepeatCount() == 0) lan.operatorStop();
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (event.getRepeatCount() == 0) lan.operatorNext();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (event.getRepeatCount() == 0) lan.operatorPrevious();
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    private void applyProjectionConfig(ProjectionConfig cfg) {
        if (cfg == null || projectionGl == null) return;
        applySystemScreenRotation(cfg.screenRotation);
        boolean wasEnabled = projectionEnabled;
        projectionEnabled = cfg.needsGlPipeline();
        if (playback != null) playback.setProjectionGlSurface(projectionEnabled);
        if (crossfade != null) crossfade.setProjectionEnabled(projectionEnabled);
        if (projectionEnabled && stoppedCurtainView != null) stoppedCurtainView.setVisibility(View.GONE);
        projectionGl.updateConfig(cfg);
        if (projectionEnabled) {
            ensureRockchipLinearVideoOutput();
            if (!wasEnabled) {
                // Detach decoder from SurfaceView BEFORE hiding it so MediaCodec never writes to a destroyed surface.
                playback.setSurface(null);
                if (attachedVideo != null && attachedVideo.getVisibility() != View.GONE) {
                    attachedVideo.setVisibility(View.GONE);
                }
                projectionGl.setVisibility(View.VISIBLE);
                if (screenResumed) projectionGl.onResume();
                android.view.Surface glSurface = projectionGl.currentVideoSurface();
                if (glSurface != null && glSurface.isValid()) {
                    playback.setSurface(glSurface);
                }
                PlaybackController.Snapshot cur = playback.getState();
                if (cur != null && cur.phase == PlaybackController.Phase.PLAYING
                        && !"image".equals(cur.mediaKind) && !"welcome".equals(cur.mediaKind)) {
                    projectionGl.setVideoSuppressed(false);
                    projectionGl.setVideoActive(true);
                }
            } else {
                if (attachedVideo != null && attachedVideo.getVisibility() != View.GONE) {
                    attachedVideo.setVisibility(View.GONE);
                }
                if (projectionGl.getVisibility() != View.VISIBLE) {
                    projectionGl.setVisibility(View.VISIBLE);
                    if (screenResumed) projectionGl.onResume();
                }
            }
            projectionGl.requestRender();
        } else {
            if (wasEnabled) {
                // Detach decoder BEFORE invalidating & pausing the GL SurfaceTexture!
                playback.setSurface(null);
                projectionGl.invalidateVideoSurface();
                projectionGl.onPause();
                projectionGl.setVisibility(View.GONE);
                if (attachedVideo != null) {
                    attachedVideo.setVisibility(View.VISIBLE);
                    if (attachedVideo.getHolder().getSurface().isValid()) {
                        playback.setSurface(attachedVideo.getHolder().getSurface());
                    }
                }
            }
        }
    }

    /**
     * System-level hardware display rotation (0° / 90° / 180° / 270°) via platform-signed
     * IWindowManager Binder API (equivalent to `wm fixed-to-user-rotation enabled` +
     * `wm user-rotation lock <0|1|2|3>`), so OSD menus, dialogs, launcher, and video/projection
     * all rotate together and change effective display resolution (1920x1080 <-> 1080x1920).
     */
    private void applySystemScreenRotation(int degrees) {
        final int norm = ProjectionConfig.normalizeRotation(degrees);
        if (lastAppliedSystemRotation == norm) return;
        lastAppliedSystemRotation = norm;
        final int rotIdx = (norm / 90) & 3;
        final int reqOri = (norm == 90 || norm == 270)
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        runOnUiThread(() -> {
            try { setRequestedOrientation(reqOri); } catch (Throwable ignored) { }
        });
        new Thread(() -> {
            boolean applied = false;
            try {
                // Rockchip Android TV ROMs default persist.sys.app.rotation=force_land, which forces
                // landscape letterboxing (1080x608) on rotated portrait displays. Switch to "original"
                // when permitted so the full 1080x1920 viewport is used.
                Class<?> sp = Class.forName("android.os.SystemProperties");
                String curAppRot = (String) sp.getMethod("get", String.class, String.class)
                        .invoke(null, "persist.sys.app.rotation", "");
                if ("force_land".equals(curAppRot)) {
                    sp.getMethod("set", String.class, String.class)
                            .invoke(null, "persist.sys.app.rotation", "original");
                }
            } catch (Throwable ignored) { }
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Object binder = sm.getMethod("getService", String.class).invoke(null, "window");
                if (binder != null) {
                    Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
                    Object wm = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
                    if (wm != null) {
                        // FIXED_TO_USER_ROTATION_ENABLED = 2
                        try {
                            wm.getClass().getMethod("setFixedToUserRotation", int.class, int.class)
                                    .invoke(wm, android.view.Display.DEFAULT_DISPLAY, 2);
                        } catch (Throwable t) {
                            android.util.Log.w("PlayerActivity", "setFixedToUserRotation failed: " + t);
                        }
                        try {
                            wm.getClass().getMethod("freezeDisplayRotation", int.class, int.class)
                                    .invoke(wm, android.view.Display.DEFAULT_DISPLAY, rotIdx);
                            applied = true;
                        } catch (NoSuchMethodException e) {
                            wm.getClass().getMethod("freezeRotation", int.class).invoke(wm, rotIdx);
                            applied = true;
                        }
                    }
                }
            } catch (Throwable t) {
                android.util.Log.w("PlayerActivity", "IWindowManager rotation failed: " + t);
            }
            try {
                android.provider.Settings.System.putInt(getContentResolver(),
                        android.provider.Settings.System.ACCELEROMETER_ROTATION, 0);
                android.provider.Settings.System.putInt(getContentResolver(),
                        android.provider.Settings.System.USER_ROTATION, rotIdx);
            } catch (Throwable ignored) { }
            if (applied) {
                android.util.Log.i("PlayerActivity", "Applied system display rotation: " + norm + " deg (rot=" + rotIdx + ")");
            } else {
                lastAppliedSystemRotation = -1;
            }
        }, "AMP-sys-rot").start();
    }

    private void ensureRockchipLinearVideoOutput() {
        if (fbcDisabledRequested) return;
        fbcDisabledRequested = true;
        new Thread(() -> {
            try {
                Runtime.getRuntime().exec(new String[]{
                        "su", "0", "sh", "-c", "setprop codec2_fbc_disable 1; setprop sys.video.afbc 0"
                }).waitFor();
            } catch (Exception ignored) { }
        }, "AMP-rk-fbc").start();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (ownsScreen() && lan != null) {
            lan.onDisplayOrientationChanged();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (managedBoot != null && !ownsScreen()) {
            managedBoot = BootWebRuntime.attachScreen(this, screenToken);
        }
        if(ownsScreen()) {
            screenResumed=true;
            if (projectionEnabled && projectionGl != null) {
                projectionGl.onResume();
                android.view.Surface glSurface = projectionGl.currentVideoSurface();
                if (glSurface != null && glSurface.isValid()) {
                    playback.setSurface(glSurface);
                }
            }
            if(preview!=null) preview.setForeground(true);
            if(crossfade!=null) crossfade.setForeground(true);
            refreshDisplay();
            if(managedBoot!=null) BootWebService.startForLab(this);
        }
    }

    @Override protected void onPause() {
        if(ownsScreen()) {
            screenResumed=false; screenWasReady=false; refreshDisplay();
            if (projectionGl != null && projectionEnabled) projectionGl.onPause();
            if(crossfade!=null) crossfade.setForeground(false);
            if(preview!=null) preview.setForeground(false);
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (lan != null) {
            lan.observeProjection(null);
            lan.observeScalableLut(null);
            lan.observeProjectionMask(null);
        }
        if (projectionGl != null) projectionGl.releaseResources();
        if(osdMenu!=null) osdMenu.hide();
        if(webControlDialog!=null) webControlDialog.dismiss();
        if(playback!=null && screenListener!=null)playback.removeListener(screenListener);
        if(attachedStill!=null)attachedStill.setSurfaceChanged(null);
        if(managedBoot==null) {
            if(crossfade!=null) crossfade.close();
            if(preview!=null) preview.close();
            if(lan!=null) lan.close();
            if(playback!=null) playback.close();
        } else if(ownsScreen()) {
            managedBoot.displayReady(screenToken,false);
            if(crossfade!=null)crossfade.close();
            playback.setSwitchEffects(null);
            playback.setVideoGeometryListener(null);
            playback.setStillSurface(null,null);
            playback.setSurface(null);
            preview.setSurfaceView(null);
            preview.setStillView(null);
            preview.setForeground(false);
            managedBoot.detachScreen(screenToken);
        }
        super.onDestroy();
    }
}








