package com.agent2api.local;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * 悬浮球 + 隐形保活小窗口。
 *
 * <p><b>为什么需要</b>：实测多个用户在 MIUI/澎湃上设了「无限制」仍会在息屏后
 * 被系统掐掉网关（AI 请求中断）。加一个覆盖在其它应用之上的悬浮窗后就不会了——
 * 因为系统对「有可见悬浮窗的应用」的冻结判定更宽松（WindowsManager 图层
 * 参与可见性计算，uid 不算后台）。这是绕开国产 ROM 激进的冻结策略的常见手段。
 *
 * <p><b>两个窗口</b>：
 * <ul>
 *   <li><b>悬浮球</b>：可拖动的圆形按钮，点击打开 Magpie，大小/图标可配，
 *       图标能选相册图片、也能设成透明（只剩一个透明热区）。</li>
 *   <li><b>保活窗口</b>：1dp×1dp 近乎不可见的小窗（大小可调），只为让
 *       系统认为「这个应用在屏幕上有东西」。参考同类做法。</li>
 * </ul>
 *
 * <p><b>权限</b>：需要 SYSTEM_ALERT_WINDOW（用户手动授予「显示在其他应用上层」）。
 *
 * <p><b>性能</b>：两个窗口都用 FLAG_NOT_FOCUSABLE|FLAG_NOT_TOUCH_MODAL，
 * 不拦截正常触摸（悬浮球自己除外），GPU 合成开销可忽略。
 */
final class FloatingBall {

    private static final String TAG = "MagpieBall";

    private static WindowManager wm;
    private static View ballView;
    private static View keepAliveView;
    private static WindowManager.LayoutParams ballLp;
    private static WindowManager.LayoutParams keepLp;

    private FloatingBall() {
    }

    /** 有没有悬浮窗权限。 */
    static boolean canDraw(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        return Settings.canDrawOverlays(ctx);
    }

    /** 跳系统设置让用户授权。 */
    static void requestPermission(Activity act) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + act.getPackageName()));
            act.startActivity(i);
        } catch (Exception e) {
            ToastCompat.show(act, "打不开授权页，请手动到设置里允许「显示在其他应用上层」");
        }
    }

    /** 当前是否在显示。 */
    static boolean isShowing() {
        return ballView != null;
    }

    /** 按当前设置同步显示状态（悬浮球与保活窗口各自独立开关）。 */
    static void sync(Context ctx) {
        // 一律用 applicationContext：静态 wm/View 绝不能持有 Activity（否则 Activity 泄漏）。
        Context app = appCtx(ctx);
        if (!canDraw(app)) {
            hideBall();
            hideKeepAlive();
            return;
        }
        if (wm == null) {
            wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        }
        if (wm == null) {
            return;
        }
        if (Prefs.ballEnabled(app)) {
            showBall(app);
        } else {
            hideBall();
        }
        if (Prefs.keepAliveEnabled(app)) {
            showKeepAlive(app);
        } else {
            hideKeepAlive();
        }
    }

    private static Context appCtx(Context ctx) {
        Context app = ctx.getApplicationContext();
        return app != null ? app : ctx;
    }

    /** 只显示悬浮球。 @return null 成功，否则错误说明 */
    static String showBall(Context ctx) {
        if (ballView != null) {
            return null;
        }
        ctx = appCtx(ctx);
        if (!canDraw(ctx)) {
            return "没有悬浮窗权限";
        }
        try {
            if (wm == null) {
                wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            }
            if (wm == null) {
                return "拿不到 WindowManager";
            }
            int size = Prefs.ballSizeDp(ctx);
            ballView = buildBall(ctx, size);
            ballLp = new WindowManager.LayoutParams(
                    dp(ctx, size), dp(ctx, size),
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            ballLp.gravity = Gravity.TOP | Gravity.START;
            ballLp.x = Prefs.ballX(ctx);
            ballLp.y = Prefs.ballY(ctx);
            wm.addView(ballView, ballLp);
            Log.i(TAG, "悬浮球已显示 size=" + size + "dp");
            return null;
        } catch (Exception e) {
            Log.w(TAG, "showBall failed: " + e);
            hideBall();
            return e.getMessage() == null ? e.toString() : e.getMessage();
        }
    }

    /** 只显示保活小窗口。 @return null 成功，否则错误说明 */
    static String showKeepAlive(Context ctx) {
        if (keepAliveView != null) {
            return null;
        }
        ctx = appCtx(ctx);
        if (!canDraw(ctx)) {
            return "没有悬浮窗权限";
        }
        try {
            if (wm == null) {
                wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            }
            if (wm == null) {
                return "拿不到 WindowManager";
            }
            int keepDp = Prefs.ballKeepAliveDp(ctx);
            keepAliveView = new View(ctx);
            keepAliveView.setBackgroundColor(Color.TRANSPARENT);
            keepLp = new WindowManager.LayoutParams(
                    Math.max(1, dp(ctx, keepDp)), Math.max(1, dp(ctx, keepDp)),
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            keepLp.gravity = Gravity.TOP | Gravity.START;
            keepLp.x = 0;
            keepLp.y = 0;
            wm.addView(keepAliveView, keepLp);
            Log.i(TAG, "保活窗口已显示 " + keepDp + "dp");
            return null;
        } catch (Exception e) {
            Log.w(TAG, "showKeepAlive failed: " + e);
            hideKeepAlive();
            return e.getMessage() == null ? e.toString() : e.getMessage();
        }
    }

    static void hideBall() {
        try {
            if (wm != null && ballView != null) {
                wm.removeView(ballView);
            }
        } catch (Exception ignored) {
        }
        ballView = null;
        ballLp = null;
    }

    static void hideKeepAlive() {
        try {
            if (wm != null && keepAliveView != null) {
                wm.removeView(keepAliveView);
            }
        } catch (Exception ignored) {
        }
        keepAliveView = null;
        keepLp = null;
    }

    static void hide() {
        hideBall();
        hideKeepAlive();
        // 两个窗口都移除后清掉静态 WindowManager 引用（配合 app 上下文，彻底不持有旧对象）
        wm = null;
    }

    static boolean ballShowing() {
        return ballView != null;
    }

    static boolean keepAliveShowing() {
        return keepAliveView != null;
    }

    /** 悬浮球视图：圆形底 + 图标（图片/自身 logo/透明）。可拖动，点击开 App。 */
    private static View buildBall(final Context ctx, int sizeDp) {
        ImageView iv = new ImageView(ctx);
        int mode = Prefs.ballIconMode(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        if (mode == Prefs.BALL_ICON_TRANSPARENT) {
            // 完全透明：只剩热区，视觉上不可见
            bg.setColor(Color.TRANSPARENT);
        } else {
            bg.setColor(ctx.getResources().getColor(android.R.color.white));
            bg.setAlpha(230);
        }
        iv.setBackground(bg);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setClipToOutline(true);
        iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View v, android.graphics.Outline o) {
                o.setOval(0, 0, v.getWidth(), v.getHeight());
            }
        });

        if (mode == Prefs.BALL_ICON_CUSTOM) {
            String path = Prefs.ballIconPath(ctx);
            try {
                iv.setImageURI(Uri.parse(path));
            } catch (Exception e) {
                iv.setImageResource(R.drawable.ic_magpie_bird);
            }
        } else if (mode == Prefs.BALL_ICON_TRANSPARENT) {
            iv.setImageDrawable(null);
        } else {
            iv.setImageResource(R.drawable.ic_magpie_bird);
        }

        // 拖动 + 点击
        iv.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = ballLp.x;
                        startY = ballLp.y;
                        touchX = e.getRawX();
                        touchY = e.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - touchX);
                        int dy = (int) (e.getRawY() - touchY);
                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) {
                            moved = true;
                        }
                        ballLp.x = startX + dx;
                        ballLp.y = startY + dy;
                        try {
                            wm.updateViewLayout(ballView, ballLp);
                        } catch (Exception ignored) {
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            // 故意不夹取：允许把球拖到屏幕外/状态栏里（爸爸要保留这个能力）。
                            // 拖出去够不着时，用设置页的「位置 → 复位」拉回来。
                            Prefs.setBallPos(ctx, ballLp.x, ballLp.y);
                        } else {
                            // 点击：打开 App
                            try {
                                Intent i = new Intent(ctx, NativeHome.class);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                ctx.startActivity(i);
                            } catch (Exception ignored) {
                            }
                        }
                        return true;
                }
                return false;
            }
        });
        return iv;
    }

    /**
     * 只改大小，不销毁悬浮球。
     *
     * <p>{@link #refresh} 是 hide + sync，用来换图标/开关没问题，但拖动大小
     * 滑条时反复调它会让球一闪一闪甚至直接消失（hide 之后 sync 因为状态没
     * 同步上而不重建）。改尺寸其实只要改 LayoutParams 的宽高再 update 一次。
     */
    static void applySize(Context ctx) {
        if (wm == null || ballView == null || ballLp == null) {
            return;
        }
        try {
            int size = Prefs.ballSizeDp(ctx);
            ballLp.width = dp(ctx, size);
            ballLp.height = dp(ctx, size);
            wm.updateViewLayout(ballView, ballLp);
            Log.i(TAG, "悬浮球改尺寸 size=" + size + "dp");
        } catch (Throwable t) {
            Log.w(TAG, "applySize failed: " + t);
        }
    }

    /** 参数改了以后刷新（大小/图标/开关）。 */
    static void refresh(Context ctx) {
        hideBall();
        hideKeepAlive();
        sync(ctx);
    }

    private static int overlayType() {
        // API 26+ 用 TYPE_APPLICATION_OVERLAY，以下用 TYPE_PHONE（都有权限）
        if (Build.VERSION.SDK_INT >= 26) {
            return WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        }
        return WindowManager.LayoutParams.TYPE_PHONE;
    }

    /** 屏幕宽高（像素）。 */
    private static int[] screenSize(Context ctx) {
        try {
            android.util.DisplayMetrics m = ctx.getResources().getDisplayMetrics();
            return new int[]{m.widthPixels, m.heightPixels};
        } catch (Exception e) {
            return new int[]{1080, 1920};
        }
    }

    /** 状态栏高度（像素），防止球贴到状态栏被系统遮挡后拖不动。 */
    private static int statusBarHeight(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
            return id > 0 ? ctx.getResources().getDimensionPixelSize(id) : dp(ctx, 24);
        } catch (Exception e) {
            return dp(ctx, 24);
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** Toast 包一层，避免到处写。 */
    private static final class ToastCompat {
        static void show(Context ctx, String s) {
            android.widget.Toast.makeText(ctx, s, android.widget.Toast.LENGTH_SHORT).show();
        }
    }
}
