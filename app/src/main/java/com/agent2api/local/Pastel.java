package com.agent2api.local;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;

/**
 * 柔和马卡龙渐变圆形图标底（soft pastel gradient icon）。
 *
 * <p>视觉语言：圆形底 + 上下/斜向的极浅渐变（同色相，明度差很小），
 * 内部符号用同色相但饱和度更高的颜色。不描边、不投影，靠明度对比区分层级，
 * 和 M3 的「容器色 + on 色」是同一套思路，只是把中性色换成了低饱和色相。
 *
 * <p>为什么单独成类：菜单、账号页、设置页都要用同一套色板，散在各处会
 * 出现「同一个功能在不同页面颜色不一样」。这里按 <b>功能语义</b> 分配色相，
 * 不按调用顺序，保证同一个动作永远同一个颜色。
 *
 * <p>色值都是常量，不参与主题色计算：渐变已经足够浅，在浅色/深色主题下
 * 各有一组（深色用降低明度、提高饱和的版本，保证在深底上仍然分得清）。
 */
final class Pastel {

    /** 色相数量。 */
    static final int N = 8;

    static final int LAVENDER = 0;
    static final int SKY = 1;
    static final int MINT = 2;
    static final int PEACH = 3;
    static final int VIOLET = 4;
    static final int SAND = 5;
    static final int ROSE = 6;
    static final int TEAL = 7;

    /** 浅色主题：{渐变起点, 渐变终点, 符号色}。 */
    private static final int[][] LIGHT = {
            {0xFFEFE9FC, 0xFFE1D6F9, 0xFF7C5CD6}, // 薰衣草
            {0xFFDEF1FD, 0xFFCBE7F9, 0xFF3D95CE}, // 天空蓝
            {0xFFDEF5E9, 0xFFCBEFDC, 0xFF35A576}, // 薄荷绿
            {0xFFFEEEE1, 0xFFFCE0CC, 0xFFD97F3C}, // 蜜桃橙
            {0xFFECE6FD, 0xFFDED2FA, 0xFF7B5FE0}, // 紫罗兰
            {0xFFFBF1DD, 0xFFF7E6C8, 0xFFBF8E2E}, // 沙金
            {0xFFFDE9EC, 0xFFFAD8DE, 0xFFCE5F73}, // 玫瑰粉
            {0xFFE1F3F1, 0xFFCDEBE7, 0xFF33958C}, // 青碧
    };

    /** 深色主题：底色压暗、符号提亮。 */
    private static final int[][] DARK = {
            {0xFF2E2842, 0xFF362E4E, 0xFFB49AF5},
            {0xFF1E2E3E, 0xFF24384A, 0xFF7CC0EE},
            {0xFF1E3329, 0xFF24402F, 0xFF6FD3A2},
            {0xFF3A2C20, 0xFF463527, 0xFFE9A76A},
            {0xFF2E2745, 0xFF372E52, 0xFFA78BF0},
            {0xFF37301E, 0xFF423924, 0xFFDCBB70},
            {0xFF3A2429, 0xFF452B31, 0xFFEE8C9E},
            {0xFF1E3330, 0xFF24403C, 0xFF6FCFC2},
    };

    /**
     * 染色过滤器缓存：{@code setColorFilter(int)} 每次都会 new 一个
     * PorterDuffColorFilter。列表整页重建时一屏几十个图标就是几十个临时对象，
     * 内存压力大时会加剧 GC 抖动。色相只有 8 个，缓存 8 个实例即可。
     */
    private static final android.util.SparseArray<android.graphics.PorterDuffColorFilter>
            FG_CACHE = new android.util.SparseArray<>();

    private Pastel() {
    }

    /** 缓存的染色过滤器（按色相）。 */
    static android.graphics.ColorFilter fgFilter(Context ctx, int hue) {
        int color = fg(ctx, hue);
        android.graphics.PorterDuffColorFilter f;
        synchronized (FG_CACHE) {
            f = FG_CACHE.get(color);
            if (f == null) {
                f = new android.graphics.PorterDuffColorFilter(
                        color, android.graphics.PorterDuff.Mode.SRC_IN);
                FG_CACHE.put(color, f);
            }
        }
        return f;
    }

    private static int[] row(Context ctx, int hue) {
        int i = ((hue % N) + N) % N;
        return M3.dark(ctx) ? DARK[i] : LIGHT[i];
    }

    /** 符号色（给 ImageView 染色用）。 */
    static int fg(Context ctx, int hue) {
        return row(ctx, hue)[2];
    }

    /**
     * 圆形渐变底。
     *
     * @param hue   {@link #LAVENDER} 之类的色相
     * @param alpha 额外不透明度（0~255），255 = 原样；用于弱化次要图标
     */
    /**
     * 圆底渐变。
     *
     * <p>**不要给这里加 ConstantState 缓存**：实测 GradientDrawable 的
     * ConstantState 并不共享 LinearGradient shader，newDrawable() 之后每个实例
     * 仍各自持有一份，结果 Graphics 内存从 5.7MB 涨到 45MB（两次同条件复现）。
     * 每次 new 一个新实例反而是省内存的。
     */
    static GradientDrawable circle(Context ctx, int hue, int alpha) {
        int[] r = row(ctx, hue);
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{apply(r[0], alpha), apply(r[1], alpha)});
        d.setShape(GradientDrawable.OVAL);
        d.setGradientType(GradientDrawable.LINEAR_GRADIENT);
        return d;
    }

    static GradientDrawable circle(Context ctx, int hue) {
        return circle(ctx, hue, 255);
    }

    /** 圆角矩形渐变底（卡片里的方形图标块用）。 */
    static GradientDrawable rounded(Context ctx, int hue, float radiusDp, Ui ui) {
        int[] r = row(ctx, hue);
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{r[0], r[1]});
        d.setCornerRadius(ui.dp(radiusDp));
        d.setGradientType(GradientDrawable.LINEAR_GRADIENT);
        return d;
    }

    private static int apply(int color, int alpha) {
        if (alpha >= 255) {
            return color;
        }
        int a = ((color >>> 24) * alpha) / 255;
        return (a << 24) | (color & 0x00FFFFFF);
    }

    /**
     * 一整个图标块：渐变圆底 + 居中的矢量符号。
     *
     * @param boxDp  圆底直径
     * @param iconDp 符号边长
     */
    static View iconBox(Context ctx, Ui ui, int iconRes, int hue, int boxDp, int iconDp) {
        LinearLayout box = new LinearLayout(ctx);
        box.setGravity(Gravity.CENTER);
        box.setBackground(circle(ctx, hue));
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(iconRes);
        iv.setColorFilter(fgFilter(ctx, hue));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int s = ui.dp(iconDp);
        box.addView(iv, new LinearLayout.LayoutParams(s, s));
        return box;
    }

    /** 底部 5 个 tab 的色相（概览 / 用量 / 账号 / 脱敏 / 路由）。 */
    static final int[] TAB_HUES = {SKY, SAND, LAVENDER, MINT, TEAL};

    /** tab 下标 → 色相（越界回落到 TEAL）。 */
    static int tabHue(int index) {
        return (index >= 0 && index < TAB_HUES.length) ? TAB_HUES[index] : TEAL;
    }

    /**
     * 粉彩「实心」色：给胶囊/按钮做底。
     *
     * <p>取渐变起点（比终点浅），这样叠在卡片上仍然柔和；返回带 alpha 的
     * ARGB，直接给 {@code setBackgroundColor} 或 {@code round()} 用。
     *
     * @param alpha 0~255，做「选中更实、未选中更淡」的层次
     */
    static int fill(Context ctx, int hue, int alpha) {
        int base = row(ctx, hue)[0];
        return (alpha << 24) | (base & 0x00FFFFFF);
    }

    static int fill(Context ctx, int hue) {
        return fill(ctx, hue, 255);
    }

    /**
     * 卡片标题行：彩色圆底图标 + 标题 + 右侧可选尾注。
     *
     * <p>用量/概览这类页面原来只有一行纯文字标题，整屏没有色相，看着像表格。
     * 加一个 28dp 的圆底图标就有了视觉锚点，和菜单卡片用同一套色相规则。
     *
     * @param hue      色相（{@link #hueFor(String)} 或直接传常量）
     * @param trailing 右侧尾注（如「2 个」），null = 不加
     */
    static LinearLayout sectionHeader(Context ctx, Ui ui, int iconRes, String title,
                                      int hue, String trailing) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout box = new LinearLayout(ctx);
        box.setGravity(Gravity.CENTER);
        box.setBackground(circle(ctx, hue));
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(iconRes);
        iv.setColorFilter(fgFilter(ctx, hue));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int s = ui.dp(15);
        box.addView(iv, new LinearLayout.LayoutParams(s, s));
        int boxDp = ui.dp(28);
        row.addView(box, new LinearLayout.LayoutParams(boxDp, boxDp));

        android.widget.TextView t = ui.text(title, 15, M3.ON_SURFACE, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(9);
        row.addView(t, tlp);

        if (trailing != null) {
            row.addView(ui.text(trailing, 11, M3.ON_SURFACE_VARIANT, false));
        }
        return row;
    }

    /**
     * 按「功能语义」挑色相：同一个动作在任何页面都是同一个颜色。
     *
     * <p>规则尽量少而稳，避免以后加菜单项时又要重新想配色：
     * <ul>
     *   <li>网关 / 网络 / 端口 → 天空蓝</li>
     *   <li>账号 / 身份 / 登录 → 薰衣草</li>
     *   <li>插件 / 扩展 / 资源库 → 紫罗兰</li>
     *   <li>更新 / 下载 / 安装 → 薄荷绿</li>
     *   <li>存储 / 文件 / 清理 → 沙金</li>
     *   <li>电量 / 省电 / 保活 → 蜜桃橙</li>
     *   <li>危险 / 移除 / 错误 → 玫瑰粉</li>
     *   <li>其它 → 青碧</li>
     * </ul>
     */
    static int hueFor(String title) {
        if (title == null) {
            return TEAL;
        }
        String t = title;
        // 顺序有讲究：越具体的规则越靠前，否则会被泛规则抢走。
        // 例：「导入本地插件」含「导入」，但它是插件动作 → 必须让插件规则先命中。
        if (has(t, "密钥", "登录", "账号", "身份", "订阅", "授权", "Cookie", "K值")) {
            return LAVENDER;
        }
        if (has(t, "插件", "扩展", "资源库", "技能", "MCP")) {
            return VIOLET;
        }
        if (has(t, "更新", "下载", "安装", "升级", "签到")) {
            return MINT;
        }
        if (has(t, "端口", "网关", "网络", "局域网", "地址", "代理", "路由",
                "控制后台", "浏览器", "连接")) {
            return SKY;
        }
        if (has(t, "文件", "存储", "清理", "缓存", "备份", "日志", "导出")) {
            return SAND;
        }
        if (has(t, "省电", "电量", "保活", "悬浮", "后台", "唤醒", "隐藏", "任务")) {
            return PEACH;
        }
        if (has(t, "错误", "诊断", "崩溃", "失败", "删除", "移除", "赞赏")) {
            return ROSE;
        }
        if (has(t, "主题", "布局", "字体", "外观")) {
            return VIOLET;
        }
        return TEAL;
    }

    private static boolean has(String s, String... keys) {
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
    }
}
