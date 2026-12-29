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

    private void showNetworkSetupDialog() {
        lan.probeCluster();
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int)(18 * dp), (int)(12 * dp), (int)(18 * dp), (int)(8 * dp));

        final TextView statusView = new TextView(this);
        statusView.setTextColor(0xFFCBD5E1);
        statusView.setTextSize(13.5f);
        statusView.setLineSpacing(4 * dp, 1f);
        box.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        final TextView feedbackView = new TextView(this);
        feedbackView.setTextColor(0xFF38BDF8);
        feedbackView.setTextSize(13f);
        feedbackView.setPadding(0, (int)(8 * dp), 0, (int)(6 * dp));
        feedbackView.setText("遥控器 ↑↓ 选择下方 Wi-Fi，按 OK 键输入密码连接");
        box.addView(feedbackView, new LinearLayout.LayoutParams(-1, -2));

        final java.util.List<NetworkSetupManager.WifiEntry> wifiItems = new java.util.ArrayList<>();
        final java.util.List<String> labels = new java.util.ArrayList<>();
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                this, android.R.layout.simple_list_item_1, labels);
        final android.widget.ListView listView = new android.widget.ListView(this);
        listView.setAdapter(adapter);
        listView.setFocusable(true);
        listView.setItemsCanFocus(false);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(-1, (int)(260 * dp));
        listLp.topMargin = (int)(4 * dp);
        box.addView(listView, listLp);

        final Runnable refreshAll = () -> {
            NetworkSetupManager.NetSummary sum = NetworkSetupManager.currentSummary(this);
            java.util.List<LanDiscoveryManager.Peer> peers = lan.discoveredPeers();
            StringBuilder sb = new StringBuilder();
            sb.append("有线网 (eth0)：").append(sum.ethIp.isEmpty() ? "未连接" : sum.ethIp);
            sb.append("\n无线网 (wlan0)：");
            if (!sum.wifiIp.isEmpty()) {
                sb.append(sum.wifiSsid.isEmpty() ? "已连接" : sum.wifiSsid).append(" · ").append(sum.wifiIp);
            } else {
                sb.append(sum.wifiEnabled ? "未连接" : "已关闭");
            }
            sb.append("\n局域网智播设备 (").append(peers.size()).append(" 台)：");
            for (int i = 0; i < Math.min(peers.size(), 4); i++) {
                LanDiscoveryManager.Peer p = peers.get(i);
                sb.append("\n  • ").append(p.name)
                  .append(p.self ? " [本机]" : "")
                  .append("  ").append(p.webUrl().isEmpty() ? p.primaryIp : p.webUrl());
            }
            EmergencyApManager ap = lan.emergencyAp();
            if (ap != null) {
                sb.append("\n应急热点：");
                if (ap.isApActive()) {
                    String apIp = ap.getApIp();
                    sb.append("已开启 · ").append(ap.getSsid()).append(" / 密码 ").append(ap.getPassword());
                    if (!apIp.isEmpty()) sb.append(" · http://").append(apIp).append("/");
                } else {
                    sb.append(ap.isAutoEnabled() ? "待命（无网 45 秒自动开启）" : "已关闭");
                }
            }
            statusView.setText(sb.toString());
        };

        final Runnable scanWifiAsync = () -> {
            feedbackView.setText("正在扫描附近 Wi-Fi 与局域网设备…");
            lan.probeCluster();
            new Thread(() -> {
                java.util.List<NetworkSetupManager.WifiEntry> scanned = NetworkSetupManager.scanWifi(this, true);
                try { Thread.sleep(400L); } catch (InterruptedException ignored) { }
                if (scanned.isEmpty()) scanned = NetworkSetupManager.scanWifi(this, false);
                final java.util.List<NetworkSetupManager.WifiEntry> finalList = scanned;
                runOnUiThread(() -> {
                    wifiItems.clear();
                    labels.clear();
                    wifiItems.addAll(finalList);
                    for (NetworkSetupManager.WifiEntry w : finalList) {
                        int bars = w.signalBars();
                        String sig = bars >= 4 ? "[强]" : bars == 3 ? "[良]" : bars == 2 ? "[中]" : "[弱]";
                        String tag = w.connected ? "  · 已连接" : ("OPEN".equals(w.security) ? "  · 开放" : "  · 加密");
                        labels.add(sig + "  " + w.ssid + tag);
                    }
                    if (labels.isEmpty()) {
                        labels.add("未扫描到附近 Wi-Fi（请点击「重新扫描」重试）");
                    }
                    adapter.notifyDataSetChanged();
                    refreshAll.run();
                    feedbackView.setText("扫描完成：共发现 " + finalList.size() + " 个 Wi-Fi，按 OK 选择连接");
                });
            }, "AMP-wifi-scan").start();
        };

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= wifiItems.size()) return;
            NetworkSetupManager.WifiEntry entry = wifiItems.get(position);
            if ("OPEN".equals(entry.security)) {
                feedbackView.setText("正在连接开放网络 " + entry.ssid + "…");
                new Thread(() -> {
                    EmergencyApManager ap = lan.emergencyAp();
                    if (ap != null && ap.isApActive()) ap.stopAp();
                    String msg = NetworkSetupManager.connectWifi(this, entry.ssid, entry.security, "");
                    runOnUiThread(() -> {
                        feedbackView.setText(msg);
                        refreshAll.run();
                    });
                }, "AMP-wifi-conn").start();
            } else {
                showWifiPasswordDialog(entry, feedbackView, refreshAll);
            }
        });

        EmergencyApManager apInit = lan.emergencyAp();
        String apBtnLabel = (apInit != null && apInit.isApActive()) ? "关闭应急热点" : "开启应急热点";
        AlertDialog dialog = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("智播系统 · 网络设置与遥控器配网")
            .setView(box)
            .setPositiveButton("重新扫描", null)
            .setNeutralButton(apBtnLabel, null)
            .setNegativeButton("关闭", null)
            .create();
        dialog.show();
        Button rescanBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (rescanBtn != null) rescanBtn.setOnClickListener(v -> scanWifiAsync.run());
        Button apBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (apBtn != null) {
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
        }
        refreshAll.run();
        scanWifiAsync.run();
    }

    private void showWifiPasswordDialog(NetworkSetupManager.WifiEntry entry, TextView feedbackView, Runnable onDone) {
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding((int)(20 * dp), (int)(12 * dp), (int)(20 * dp), (int)(6 * dp));

        EditText pwdInput = new EditText(this);
        pwdInput.setHint("请输入 Wi-Fi 密码（不少于 8 位）");
        pwdInput.setSingleLine(true);
        pwdInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        wrap.addView(pwdInput, new LinearLayout.LayoutParams(-1, -2));

        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("连接 Wi-Fi：" + entry.ssid)
            .setView(wrap)
            .setPositiveButton("连接", (d, w) -> {
                String pwd = pwdInput.getText() == null ? "" : pwdInput.getText().toString();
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
            })
            .setNegativeButton("取消", null)
            .show();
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
        boolean wasEnabled = projectionEnabled;
        projectionEnabled = cfg.enabled;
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








