package com.agent2api.local;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 原生菜单面板（原生首页与网页宿主共用）：三组数组 + 卡片渲染 + 底部弹层。 */
public final class MenuSheet {

    /** 菜单项点击回调：由宿主分发到具体动作。 */
    public interface Host {
        void onMenuAction(int group, int index, String title);
    }

    private MenuSheet() {
    }

    static void show(final android.app.Activity act, final Ui ui, final Host host) {
        // 第一组就是「打开控制后台」——最常用的一条，压在最上面，不用翻。
        // 一列到底，6 项。网关那一组只留「设置 / 关于」：
        // 重启网关、查看日志、复制地址、用浏览器打开这些主页和设置页已经有了，
        // 菜单里重复一遍没意义。
        final String[] groups = {""};
        final String[][] titles = {
                {"打开控制后台", "界面主题", "布局/字体大小", "自定义顶栏",
                        "设置", "关于"},
        };
        final String[][] subs = {
                {"Agent2API 的完整网页界面：插件、账号、路由都在这里",
                        "原版 / 玻璃 / 终端 / 墨 四套观感，选完立刻生效",
                        "整站布局与字号：小 / 适中 / 大 / 自适应，选完立刻生效",
                        "选顶栏显示哪几个胶囊：精简网关 / 插件 / 局域网 / 控制后台",
                        "端口、局域网访问、外观与开机启动",
                        "版本信息与项目来源"},
        };
        final int[][] icons = {
                {R.drawable.ic_monitor_cog, R.drawable.ic_layout_dashboard,
                        R.drawable.ic_layout_dashboard, R.drawable.ic_layout_dashboard,
                        R.drawable.ic_settings, R.drawable.ic_info},
        };

        final Dialog dialog = new Dialog(act, R.style.Theme_Magpie_Sheet);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ui.pageBg());
        float r = ui.dp(28);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(ui.dp(16), ui.dp(10), ui.dp(16),
                ui.dp(16) + MainActivity.barHeightOf(act, "navigation_bar_height"));

        // 拖拽条：整条可点，点一下关闭（用户反馈「小横条应该能关弹窗」）
        FrameLayout handleWrap = new FrameLayout(act);
        LinearLayout.LayoutParams hwlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(28));
        handleWrap.setLayoutParams(hwlp);
        View handle = new View(act);
        GradientDrawable hb = ui.round(ui.col(M3.OUTLINE_VARIANT), 2);
        handle.setBackground(hb);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(ui.dp(32), ui.dp(4));
        hlp.gravity = Gravity.CENTER;
        handleWrap.addView(handle, hlp);
        handleWrap.setOnClickListener(v -> dialog.dismiss());
        root.addView(handleWrap);

        TextView title = ui.text("菜单", 21, M3.ON_SURFACE, true);
        title.setPadding(ui.dp(4), 0, 0, ui.dp(4));
        root.addView(title);

        TextView sub = ui.text("网关 " + Prefs.browserHost(act) + ":"
                        + GatewayService.gatewayPort(act) + " · 网页 "
                        + GatewayService.webPort(act),
                12.5f, M3.ON_SURFACE_VARIANT, false);
        sub.setPadding(ui.dp(4), 0, 0, ui.dp(10));
        root.addView(sub);

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        for (int g = 0; g < titles.length; g++) {
            TextView gh = ui.text(groups[g], 11.5f, M3.ON_SURFACE_VARIANT, true);
            gh.setLetterSpacing(0.06f);
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            glp.setMargins(ui.dp(6), ui.dp(12), 0, ui.dp(6));
            list.addView(gh, glp);

            for (int i = 0; i < titles[g].length; i++) {
                final int gg = g, ii = i;
                Runnable run = () -> {
                    dialog.dismiss();
                    host.onMenuAction(gg, ii, titles[gg][ii]);
                };
                // 「隐藏最近任务」这一行右侧带一个开关（其余项不加）
                if (g == 1 && i == 7) {
                    android.widget.Switch sw = new android.widget.Switch(act);
                    sw.setChecked(Prefs.hideFromRecents(act));
                    sw.setClickable(true);
                    try {
                        int blue = ui.col(M3.PRIMARY);   // 主题蓝
                        int red = ui.col(M3.ERROR);       // 红
                        android.content.res.ColorStateList track =
                                new android.content.res.ColorStateList(
                                        new int[][]{
                                                {android.R.attr.state_checked},
                                                {-android.R.attr.state_checked}},
                                        new int[]{blue, red});
                        sw.setTrackTintList(track);          // 打开=蓝、关闭=红
                        sw.setThumbTintList(
                                android.content.res.ColorStateList.valueOf(0xFFFFFFFF)); // thumb 白色
                    } catch (Exception ignored) {
                    }
                    sw.setOnClickListener(v -> run.run());
                    list.addView(menuCard(act, ui, icons[g][i], titles[g][i], subs[g][i], run, sw));
                } else {
                    list.addView(menuCard(act, ui, icons[g][i], titles[g][i], subs[g][i], run));
                }
            }
        }

        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            int maxH = (int) (act.getResources().getDisplayMetrics().heightPixels * 0.88f);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.min(maxH, act.getResources().getDisplayMetrics().heightPixels));
        }
        dialog.show();
    }

    /** 菜单里一张可点的卡片：图标底块 + 标题 + 说明，带描边和涟漪。 */
    static View menuCard(android.app.Activity act, Ui ui, int iconRes, String title, String sub, Runnable action) {
        return menuCard(act, ui, iconRes, title, sub, action, null);
    }

    /** 菜单行；trailing 非空时放在最右侧（如「隐藏最近任务」的开关）。 */
    static View menuCard(android.app.Activity act, Ui ui, int iconRes, String title, String sub, Runnable action, View trailing) {
        LinearLayout row = ui.row();
        // 卡片：近白底 + 22dp 圆角 + 不描边（浅色主题），靠明度和阴影分层
        GradientDrawable cardBg = ui.card(22);
        ui.clickable(row, cardBg);
        if (ui.style.elevationDp > 0) {
            row.setElevation(ui.dp(ui.style.elevationDp));
        } else {
            row.setElevation(ui.dp(1));
        }
        row.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = ui.dp(9);
        row.setLayoutParams(rlp);

        // 图标：柔和马卡龙渐变圆底 + 同色相单色符号（按功能语义分配色相）
        View iconBox = Pastel.iconBox(act, ui, iconRes, Pastel.hueFor(title), 40, 20);
        row.addView(iconBox, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));

        LinearLayout texts = ui.column();
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(12);
        row.addView(texts, tlp);

        TextView t = ui.text(title, 15.5f, M3.ON_SURFACE, true);
        t.setSingleLine(true);
        texts.addView(t);

        TextView st = ui.text(sub, 12.5f, M3.ON_SURFACE_VARIANT, false);
        st.setLineSpacing(ui.dp(1.5f), 1f);
        st.setLayoutParams(ui.matchWrap(3));
        texts.addView(st);

        if (trailing != null) {
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trlp.leftMargin = ui.dp(8);
            trlp.gravity = Gravity.CENTER_VERTICAL;
            row.addView(trailing, trlp);
        }

        row.setOnClickListener(v -> action.run());
        return row;
    }


}
