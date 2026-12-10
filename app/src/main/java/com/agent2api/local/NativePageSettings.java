package com.agent2api.local;

import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 设置：保活向导 + 悬浮图标 + 基础开关。
 *
 * <p>保活这一组是本页重点。安卓各家 ROM 都会主动杀后台，网关被杀掉就连不上了，
 * 所以把能点的都摆在一屏里，每项带一个状态点（绿=已就绪 / 橙=还需处理）：
 *
 * <ul>
 *   <li><b>省电无限制</b> —— 电池优化白名单，不做的话息屏几分钟就被冻</li>
 *   <li><b>自启动 / 后台权限</b> —— 跳应用详情页，国产 ROM 在这里有额外开关</li>
 *   <li><b>通知权限</b> —— 前台服务通知要被允许，否则服务容易被判定为低优先级</li>
 *   <li><b>悬浮窗权限</b> —— 悬浮图标要这个权限才能显示</li>
 * </ul>
 *
 * <p>另外把悬浮图标开关放在最上面：开了以后切到任何 App 都能点小球回到网关。
 */
final class NativePageSettings extends NativePage {

    NativePageSettings(NativeHome host) {
        super(host);
    }

    @Override
    String name() {
        return "设置";
    }

    @Override
    void load() {
        host.post(() -> {
            render();
            painted = true;
            loading = false;
            rechecksDone();
        });
    }

    void render() {
        content.removeAllViews();

        // ── 悬浮图标 ──
        LinearLayout fl = card();
        fl.addView(sectionTitle("悬浮图标"));
        switchRow(fl, "显示悬浮图标",
                "开着时切到任何 App 都能点小球回到网关",
                // 读持久化开关，不读「球现在在不在」：球可能因为权限/系统清理
                // 暂时不在，但用户的选择应当被记住。
                Prefs.ballEnabled(host),
                (btn, on) -> {
                    Prefs.setBallEnabled(host, on);
                    if (on) {
                        if (!FloatingBall.canDraw(host)) {
                            btn.setChecked(true);
                            host.toastPublic("已记住开关，需要授予悬浮窗权限后才能显示");
                            FloatingBall.requestPermission(host);
                            return;
                        }
                        String r = FloatingBall.showBall(host);
                        host.toastPublic(r == null ? "已显示" : r);
                    } else {
                        FloatingBall.hideBall();
                        host.toastPublic("已隐藏");
                    }
                });
        // 大小滑条：0–50 档 → 24–96 dp（0 档仍有 24dp，保证点得到）
        //
        // 不用系统 SeekBar：它的触摸热区只有轨道那几像素高，手指很难按准，
        // 而且拖动时默认会在手上跳。这里自己画一个大热区的条：
        // 整行 48dp 高都能拖，圆点左右各留 12dp 行程。
        LinearLayout sizeRow = new LinearLayout(host);
        sizeRow.setOrientation(LinearLayout.VERTICAL);
        sizeRow.setPadding(0, ui.dp(8), 0, 0);

        LinearLayout sizeHead = new LinearLayout(host);
        sizeHead.setOrientation(LinearLayout.HORIZONTAL);
        sizeHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView sizeLabel = ui.text("大小", 14, M3.ON_SURFACE, true);
        sizeHead.addView(sizeLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView sizeVal = ui.text(Prefs.ballSizeDp(host) + " dp",
                12.5f, M3.ON_SURFACE_VARIANT, false);
        sizeHead.addView(sizeVal);
        sizeRow.addView(sizeHead);

        FloatSlider slider = new FloatSlider(host, Prefs.ballSizeLevel(host), 50);
        slider.onChange = (level, fromUser) -> {
            // 拖动过程中只改文字，不落盘、不重建
            sizeVal.setText((24 + Math.round(level * 72 / 50f)) + " dp");
        };
        slider.onCommit = level -> {
            Prefs.setBallSizeDp(host, Math.round(level));
            sizeVal.setText(Prefs.ballSizeDp(host) + " dp");
            // 关键：**不要**在这里 refresh。拖动往返时重建会把球自己弄没，
            // 下次再开才回来。改成让球自己按新尺寸重画，不销毁视图。
            FloatingBall.applySize(host);
        };
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(48));
        sizeRow.addView(slider, slp);
        fl.addView(sizeRow);

        content.addView(fl);

        // ── 保活 ──
        LinearLayout ka = card();
        ka.addView(sectionTitle("后台保活"));

        boolean unrestricted = isBatteryUnrestricted();
        keepAliveRow(ka, "省电无限制", "息屏后不被系统冻结", unrestricted,
                () -> requestBatteryUnrestricted());

        boolean notif = notificationsEnabled();
        keepAliveRow(ka, "通知权限", "前台服务需要通知常驻", notif,
                () -> openNotificationSettings());

        boolean overlay = FloatingBall.canDraw(host);
        keepAliveRow(ka, "悬浮窗权限", "悬浮图标所需的系统权限", overlay,
                () -> FloatingBall.requestPermission(host));

        keepAliveRow(ka, "应用详情 / 自启动", "国产 ROM 的自启动、后台运行开关", false,
                () -> openAppDetails());

        TextView tip = ui.text("建议四项都点亮：安卓会主动清理后台，"
                        + "省电白名单和自启动是让网关长期活着的前提。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        tip.setLayoutParams(ui.matchWrap(10));
        ka.addView(tip);
        content.addView(ka);

        // ── 网关 ──
        LinearLayout gw = card();
        gw.addView(sectionTitle("网关"));

        switchRow(gw, "局域网访问",
                "开启后同 WiFi 的其他设备也能连",
                Prefs.lan(host),
                (btn, on) -> {
                    Prefs.setLan(host, on);
                    host.toastPublic(on ? "已开启局域网（重启网关生效）" : "已关闭局域网");
                    host.postDelayed(this::render, 300);
                });

        switchRow(gw, "开机自启",
                "手机重启后自动把网关拉起来",
                Prefs.autostart(host),
                (btn, on) -> Prefs.setAutostart(host, on));

        actionRow(gw, "重启网关", () -> {
            A2aService.restart(host);
            host.toastPublic("正在重启…");
        });
        content.addView(gw);

        // ── 关于 ──
        LinearLayout ab = card();
        ab.addView(sectionTitle("关于"));
        infoRow(ab, "应用", "Agent2API Local");
        infoRow(ab, "内核", kernelVersion());
        infoRow(ab, "端口", String.valueOf(A2aService.port(host)));
        actionRow(ab, "打开网页面板", () -> host.openWebView(null));
        content.addView(ab);
    }

    // ------------------------------------------------------------------

    private void switchRow(LinearLayout parent, String title, String desc,
                           boolean checked, SwitchHandler handler) {
        LinearLayout line = new LinearLayout(host);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, ui.dp(10), 0, ui.dp(10));

        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(ui.text(title, 14, M3.ON_SURFACE, true));
        TextView d = ui.text(desc, 11.5f, M3.ON_SURFACE_VARIANT, false);
        d.setLayoutParams(ui.matchWrap(3));
        col.addView(d);
        line.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(host);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((CompoundButton b, boolean on) -> handler.on(sw, on));
        line.addView(sw);
        parent.addView(line);
    }

    private void keepAliveRow(LinearLayout parent, String title, String desc,
                              boolean ok, Runnable tap) {
        LinearLayout line = new LinearLayout(host);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, ui.dp(10), 0, ui.dp(10));

        line.addView(ui.dot(ok ? M3.PRIMARY : M3.TERTIARY, 9));

        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = ui.dp(10);
        col.setLayoutParams(clp);
        col.addView(ui.text(title, 14, M3.ON_SURFACE, true));
        TextView d = ui.text(desc, 11.5f, M3.ON_SURFACE_VARIANT, false);
        d.setLayoutParams(ui.matchWrap(3));
        col.addView(d);
        line.addView(col);

        TextView go = ui.text(ok ? "已就绪" : "去设置", 12,
                ok ? M3.ON_SURFACE_VARIANT : M3.PRIMARY, !ok);
        line.addView(go);

        if (!ok) {
            line.setOnClickListener(v -> tap.run());
        }
        parent.addView(line);
    }

    private void actionRow(LinearLayout parent, String title, Runnable tap) {
        TextView t = ui.text(title, 14, M3.ON_SURFACE, false);
        t.setPadding(0, ui.dp(13), 0, ui.dp(13));
        t.setOnClickListener(v -> tap.run());
        parent.addView(t);
    }

    private void infoRow(LinearLayout parent, String label, String value) {
        LinearLayout line = new LinearLayout(host);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, ui.dp(8), 0, ui.dp(8));

        TextView l = ui.text(label, 13, M3.ON_SURFACE_VARIANT, false);
        line.addView(l, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = ui.text(value, 13, M3.ON_SURFACE, false);
        v.setGravity(Gravity.END);
        line.addView(v);
        parent.addView(line);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(host);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ui.col(M3.SURFACE_CONTAINER));
        bg.setCornerRadius(ui.dp(16));
        c.setBackground(bg);
        c.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(12);
        lp.leftMargin = ui.dp(14);
        lp.rightMargin = ui.dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView sectionTitle(String s) {
        TextView t = ui.text(s, 13, M3.ON_SURFACE_VARIANT, true);
        t.setPadding(0, 0, 0, ui.dp(2));
        return t;
    }

    // ------------------------------------------------------------------
    // 系统状态与跳转
    // ------------------------------------------------------------------

    private boolean isBatteryUnrestricted() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    host.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(host.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private void requestBatteryUnrestricted() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + host.getPackageName()));
            host.startActivity(i);
        } catch (Throwable t) {
            try {
                host.startActivity(new Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t2) {
                host.toastPublic("这台设备没有对应设置页");
            }
        }
    }

    private boolean notificationsEnabled() {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager)
                    host.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.areNotificationsEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    private void openNotificationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, host.getPackageName());
            host.startActivity(i);
        } catch (Throwable t) {
            host.toastPublic("这台设备没有对应设置页");
        }
    }

    private void openAppDetails() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + host.getPackageName()));
            host.startActivity(i);
        } catch (Throwable t) {
            host.toastPublic("这台设备没有对应设置页");
        }
    }

    private String kernelVersion() {
        try {
            java.io.File f = A2aService.kernel(host);
            if (!f.isFile()) {
                return "缺失";
            }
            long mb = f.length() / 1048576L;
            return "已就绪（" + mb + " MB）";
        } catch (Throwable t) {
            return "未知";
        }
    }

    /** 开关回调。 */
    private interface SwitchHandler {
        void on(Switch button, boolean on);
    }

    /**
     * 大热区横向滑条。
     *
     * <p>系统 {@code SeekBar} 的触摸区只有轨道那么高（3–5dp），手指很难按中，
     * 而且要自己在 padding / thumb 偏移上做补偿。这里整块 View 都可拖：
     * 按下即跟手，圆点左右各留 12dp 行程，轨道画在垂直居中。
     */
    private static final class FloatSlider extends View {

        interface OnChange {
            void changed(float value, boolean fromUser);
        }

        interface OnCommit {
            void committed(float value);
        }

        private final float max;
        private float value;
        private final android.graphics.Paint track;
        private final android.graphics.Paint fill;
        private final android.graphics.Paint knob;
        private final float density;
        private final float pad;
        OnChange onChange;
        OnCommit onCommit;

        FloatSlider(Context ctx, float value, float max) {
            super(ctx);
            this.density = ctx.getResources().getDisplayMetrics().density;
            this.max = max;
            this.value = Math.max(0, Math.min(max, value));
            this.pad = 12 * density;

            track = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            track.setColor(0xFFD6D6DE);
            track.setStyle(android.graphics.Paint.Style.FILL);
            track.setStrokeWidth(4 * density);

            fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            fill.setColor(0xFF3B6EF5);
            fill.setStyle(android.graphics.Paint.Style.FILL);
            fill.setStrokeWidth(4 * density);

            knob = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            knob.setColor(0xFF3B6EF5);
            knob.setStyle(android.graphics.Paint.Style.FILL);
        }

        void setValue(float v, boolean fromUser) {
            float nv = Math.max(0, Math.min(max, v));
            if (nv == value) {
                return;
            }
            value = nv;
            invalidate();
            if (onChange != null) {
                onChange.changed(value, fromUser);
            }
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float cy = getHeight() / 2f;
            float left = pad;
            float right = getWidth() - pad;
            float span = Math.max(1, right - left);
            float x = left + span * (value / max);

            c.drawLine(left, cy, right, cy, track);
            if (x > left) {
                c.drawLine(left, cy, x, cy, fill);
            }
            c.drawCircle(x, cy, 9 * density, knob);
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent e) {
            if (!isEnabled()) {
                return false;
            }
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    setValue(posToValue(e.getX()), true);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    setValue(posToValue(e.getX()), true);
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    if (onCommit != null) {
                        onCommit.committed(value);
                    }
                    return true;
                default:
                    return true;
            }
        }

        private float posToValue(float x) {
            float left = pad;
            float right = getWidth() - pad;
            float span = Math.max(1, right - left);
            return Math.max(0, Math.min(max, (x - left) / span * max));
        }
    }
}
