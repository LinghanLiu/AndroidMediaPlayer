package io.github.linghanliu.player;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * TV remote & keyboard OSD menu for 智播系统.
 * Hidden by default during playback; summoned via remote MENU key (or keyboard M / F1 / F2).
 */
final class OsdMenuOverlay extends FrameLayout {
    interface Actions {
        PlaybackController.Snapshot snapshot();
        String webStatus();
        MultiBoxSync.Status syncStatus();
        void cycleSyncRole();
        void openNetworkSetup();
        void openLocalFile();
        void showDeviceDetails();
        void openFactoryLauncher();
    }

    private static final class MenuItemRow {
        final LinearLayout container;
        final TextView badge;
        final TextView title;
        final TextView value;
        final Runnable action;
        MenuItemRow(LinearLayout container, TextView badge, TextView title, TextView value, Runnable action) {
            this.container = container;
            this.badge = badge;
            this.title = title;
            this.value = value;
            this.action = action;
        }
    }

    private final Actions actions;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout drawer;
    private final TextView phasePill;
    private final TextView webUrlText;
    private final TextView decodeText;
    private final TextView syncInfoText;
    private final TextView toastText;
    private final List<MenuItemRow> rows = new ArrayList<>();
    private int selectedIndex = 0;
    private boolean open;

    private final Runnable refreshTick = new Runnable() {
        @Override public void run() {
            if (!open) return;
            refreshState();
            main.postDelayed(this, 500L);
        }
    };

    private final Runnable hideToast = new Runnable() {
        @Override public void run() {
            if (toastText != null) toastText.setVisibility(View.GONE);
        }
    };

    OsdMenuOverlay(Context context, Actions actions) {
        super(context);
        this.actions = actions;
        setVisibility(View.GONE);
        setClickable(true);
        setFocusable(false);
        setBackgroundColor(0x8A020617);
        setOnClickListener(v -> hide());

        drawer = new LinearLayout(context);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setClickable(true);
        drawer.setPadding(dp(20), dp(18), dp(20), dp(16));
        drawer.setBackground(roundedRect(0xF20F172A, dp(16), dp(1), 0xFF334155));

        // Header row: Brand + live phase pill
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(context);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView brand = new TextView(context);
        brand.setText("智播系统");
        brand.setTextColor(0xFFF8FAFC);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        titleBox.addView(brand);

        TextView subtitle = new TextView(context);
        subtitle.setText("播控终端菜单");
        subtitle.setTextColor(0xFF94A3B8);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        titleBox.addView(subtitle);
        header.addView(titleBox, new LinearLayout.LayoutParams(0, -2, 1f));

        phasePill = new TextView(context);
        phasePill.setText("空闲");
        phasePill.setTextColor(0xFFE2E8F0);
        phasePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        phasePill.setTypeface(Typeface.DEFAULT_BOLD);
        phasePill.setPadding(dp(10), dp(4), dp(10), dp(4));
        phasePill.setBackground(roundedRect(0xFF1E293B, dp(99), dp(1), 0xFF475569));
        header.addView(phasePill, new LinearLayout.LayoutParams(-2, -2));
        drawer.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Telemetry card
        LinearLayout telemetry = new LinearLayout(context);
        telemetry.setOrientation(LinearLayout.VERTICAL);
        telemetry.setPadding(dp(12), dp(10), dp(12), dp(10));
        telemetry.setBackground(roundedRect(0xCC1E293B, dp(10), dp(1), 0xFF334155));
        LinearLayout.LayoutParams teleLp = new LinearLayout.LayoutParams(-1, -2);
        teleLp.topMargin = dp(12);
        teleLp.bottomMargin = dp(10);

        webUrlText = infoLine(context, 0xFF38BDF8);
        decodeText = infoLine(context, 0xFFCBD5E1);
        syncInfoText = infoLine(context, 0xFFA5B4FC);
        telemetry.addView(webUrlText);
        telemetry.addView(decodeText);
        telemetry.addView(syncInfoText);
        drawer.addView(telemetry, teleLp);

        // Action toast feedback (brief confirmation)
        toastText = new TextView(context);
        toastText.setTextColor(0xFF38BDF8);
        toastText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        toastText.setPadding(dp(10), dp(6), dp(10), dp(6));
        toastText.setBackground(roundedRect(0x330EA5E9, dp(8), dp(1), 0x6638BDF8));
        toastText.setVisibility(View.GONE);
        LinearLayout.LayoutParams toastLp = new LinearLayout.LayoutParams(-1, -2);
        toastLp.bottomMargin = dp(8);
        drawer.addView(toastText, toastLp);

        // Scrollable menu item list
        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);

        addItem(list, "1", "网络设置与配网", "Wi-Fi/热点", () -> {
            hide();
            actions.openNetworkSetup();
        });
        addItem(list, "2", "多机同步模式", "关闭", () -> {
            actions.cycleSyncRole();
            flashFeedback("正在切换多机同步模式…");
        });
        addItem(list, "3", "打开本地文件", "本地播放", () -> {
            hide();
            actions.openLocalFile();
        });
        addItem(list, "4", "后台与设备详情", "查看", () -> {
            actions.showDeviceDetails();
        });
        addItem(list, "5", "进入原厂桌面", "系统主页", () -> {
            hide();
            actions.openFactoryLauncher();
        });

        scroll.addView(list, new FrameLayout.LayoutParams(-1, -2));
        drawer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // Footer shortcut guide
        TextView footer = new TextView(context);
        footer.setText("直控按键：OK/空格 播放暂停 · ←→ 切换节目 · 停止/S 停止 · B 黑屏\n菜单操作：菜单/M 呼出 · ↑↓选择 · OK确认 · 返回关闭");
        footer.setTextColor(0xFF64748B);
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        footer.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(-1, -2);
        footerLp.topMargin = dp(10);
        drawer.addView(footer, footerLp);

        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(dp(400), -1, Gravity.START);
        drawerLp.setMargins(dp(22), dp(22), dp(22), dp(22));
        addView(drawer, drawerLp);
        updateSelectionVisuals();
    }

    boolean isOpen() {
        return open;
    }

    void show() {
        if (open) return;
        open = true;
        setVisibility(View.VISIBLE);
        setAlpha(0f);
        drawer.setTranslationX(-dp(28));
        animate().alpha(1f).setDuration(150L).start();
        drawer.animate().translationX(0f).setDuration(170L).start();
        refreshState();
        updateSelectionVisuals();
        main.removeCallbacks(refreshTick);
        main.postDelayed(refreshTick, 500L);
    }

    void hide() {
        if (!open) return;
        open = false;
        main.removeCallbacks(refreshTick);
        main.removeCallbacks(hideToast);
        animate().alpha(0f).setDuration(120L).withEndAction(() -> {
            if (!open) setVisibility(View.GONE);
        }).start();
    }

    void toggle() {
        if (open) hide(); else show();
    }

    void refreshState() {
        PlaybackController.Snapshot s = actions.snapshot();
        String web = actions.webStatus();
        webUrlText.setText("后台: " + (web == null || web.isEmpty() ? "未就绪" : web.replaceFirst("^Web control:\\s*", "")));

        if (s != null) {
            updatePhasePill(s);
            if (s.phase == PlaybackController.Phase.PLAYING) {
                String dec = s.videoDecoder != null && !s.videoDecoder.isEmpty() ? s.videoDecoder : "硬件解码";
                String fps = s.outputFps > 0.1f ? String.format(Locale.US, "%.1f fps", s.outputFps) : "-- fps";
                String progress = s.durationMs > 0 ? (formatMs(s.positionMs) + "/" + formatMs(s.durationMs)) : "";
                decodeText.setText("播放: " + dec + " · " + fps + (progress.isEmpty() ? "" : " · " + progress));
            } else {
                decodeText.setText("播放: " + phaseLabel(s.phase) + (s.durationMs > 0 ? " · " + formatMs(s.positionMs) + "/" + formatMs(s.durationMs) : ""));
            }
        }

        MultiBoxSync.Status sync = actions.syncStatus();
        if (sync != null) {
            String roleCn = "master".equals(sync.role) ? "主端" : ("slave".equals(sync.role) ? "从端" : "关闭");
            String detail;
            if ("slave".equals(sync.role)) {
                detail = sync.clockSynced
                        ? ("从端 · 组#" + sync.groupId + " · 已同步 (" + sync.driftMs + "ms)")
                        : ("从端 · 组#" + sync.groupId + " · 等待主端");
            } else if ("master".equals(sync.role)) {
                detail = "主端 · 组#" + sync.groupId + " · 在线从端 " + sync.peers.size() + " 台";
            } else {
                detail = "单机模式（未开启多机同步）";
            }
            syncInfoText.setText("同步: " + detail);
            if (rows.size() > 1) {
                rows.get(1).value.setText(roleCn);
                rows.get(1).value.setTextColor("standalone".equals(sync.role) ? 0xFF94A3B8 : 0xFF38BDF8);
            }
        } else {
            syncInfoText.setText("同步: 初始化中…");
        }
    }

    /** Handles remote & keyboard keys while the OSD menu is open. Returns true if consumed. */
    boolean handleKeyDown(int keyCode, KeyEvent event) {
        if (!open) return false;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_W:
                moveSelection(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_S:
                moveSelection(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
                if (event.getRepeatCount() == 0) triggerSelected();
                return true;
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_M:
            case KeyEvent.KEYCODE_F1:
            case KeyEvent.KEYCODE_F2:
                if (event.getRepeatCount() == 0) hide();
                return true;
            default:
                int direct = digitToIndex(keyCode);
                if (direct >= 0 && direct < rows.size()) {
                    if (event.getRepeatCount() == 0) {
                        selectedIndex = direct;
                        updateSelectionVisuals();
                        triggerSelected();
                    }
                    return true;
                }
                return false;
        }
    }

    private void moveSelection(int delta) {
        if (rows.isEmpty()) return;
        selectedIndex = (selectedIndex + delta + rows.size()) % rows.size();
        updateSelectionVisuals();
    }

    private void triggerSelected() {
        if (selectedIndex < 0 || selectedIndex >= rows.size()) return;
        rows.get(selectedIndex).action.run();
        main.postDelayed(this::refreshState, 120L);
    }

    private void updateSelectionVisuals() {
        for (int i = 0; i < rows.size(); i++) {
            MenuItemRow row = rows.get(i);
            boolean focused = (i == selectedIndex);
            if (focused) {
                row.container.setBackground(roundedRect(0x3338BDF8, dp(10), dp(2), 0xFF38BDF8));
                row.badge.setBackground(roundedRect(0xFF0284C7, dp(6), 0, 0));
                row.badge.setTextColor(Color.WHITE);
                row.title.setTextColor(Color.WHITE);
                row.title.setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                row.container.setBackground(roundedRect(0x661E293B, dp(10), dp(1), 0x44334155));
                row.badge.setBackground(roundedRect(0xFF1E293B, dp(6), dp(1), 0xFF334155));
                row.badge.setTextColor(0xFF94A3B8);
                row.title.setTextColor(0xFFE2E8F0);
                row.title.setTypeface(Typeface.DEFAULT);
            }
        }
    }

    private void addItem(LinearLayout parent, String keyLabel, String titleText, String valueText, Runnable action) {
        Context ctx = parent.getContext();
        final int idx = rows.size();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setClickable(true);
        row.setOnClickListener(v -> {
            selectedIndex = idx;
            updateSelectionVisuals();
            triggerSelected();
        });

        TextView badge = new TextView(ctx);
        badge.setText(keyLabel);
        badge.setGravity(Gravity.CENTER);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(26), dp(24));
        badgeLp.rightMargin = dp(12);
        row.addView(badge, badgeLp);

        TextView title = new TextView(ctx);
        title.setText(titleText);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView value = new TextView(ctx);
        value.setText(valueText);
        value.setTextColor(0xFF94A3B8);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(value, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
        rowLp.bottomMargin = dp(6);
        parent.addView(row, rowLp);
        rows.add(new MenuItemRow(row, badge, title, value, action));
    }

    private void flashFeedback(String msg) {
        toastText.setText(msg);
        toastText.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideToast);
        main.postDelayed(hideToast, 1800L);
    }

    private void updatePhasePill(PlaybackController.Snapshot s) {
        if (s.blank) {
            phasePill.setText("黑屏");
            phasePill.setTextColor(0xFFE9D5FF);
            phasePill.setBackground(roundedRect(0x44581C87, dp(99), dp(1), 0xFFA855F7));
            return;
        }
        switch (s.phase) {
            case PLAYING:
                phasePill.setText("播放中");
                phasePill.setTextColor(0xFFA7F3D0);
                phasePill.setBackground(roundedRect(0x44064E3B, dp(99), dp(1), 0xFF10B981));
                break;
            case PAUSED:
                phasePill.setText("已暂停");
                phasePill.setTextColor(0xFFFDE68A);
                phasePill.setBackground(roundedRect(0x4478350F, dp(99), dp(1), 0xFFF59E0B));
                break;
            case ERROR:
                phasePill.setText("异常");
                phasePill.setTextColor(0xFFFECACA);
                phasePill.setBackground(roundedRect(0x447F1D1D, dp(99), dp(1), 0xFFEF4444));
                break;
            default:
                phasePill.setText(phaseLabel(s.phase));
                phasePill.setTextColor(0xFFCBD5E1);
                phasePill.setBackground(roundedRect(0xFF1E293B, dp(99), dp(1), 0xFF475569));
                break;
        }
    }

    private static String phaseLabel(PlaybackController.Phase p) {
        if (p == null) return "空闲";
        switch (p) {
            case PLAYING: return "播放中";
            case PAUSED: return "已暂停";
            case PREPARING:
            case PREPARED:
            case STARTING: return "加载中";
            case COMPLETED: return "播放完成";
            case STOPPED: return "已停止";
            case ERROR: return "异常";
            default: return "空闲";
        }
    }

    private static String formatMs(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L);
    }

    private static int digitToIndex(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_1 && keyCode <= KeyEvent.KEYCODE_9) return keyCode - KeyEvent.KEYCODE_1;
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_1 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) return keyCode - KeyEvent.KEYCODE_NUMPAD_1;
        if (keyCode == KeyEvent.KEYCODE_0 || keyCode == KeyEvent.KEYCODE_NUMPAD_0) return 9;
        return -1;
    }

    private TextView infoLine(Context ctx, int color) {
        TextView tv = new TextView(ctx);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(0, dp(2), 0, dp(2));
        return tv;
    }

    private static GradientDrawable roundedRect(int fill, int radiusPx, int strokePx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
