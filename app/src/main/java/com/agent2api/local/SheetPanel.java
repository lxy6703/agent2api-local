package com.agent2api.local;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 统一的底部面板（Sheet）——所有二级弹窗都走这里。
 *
 * <p>为什么要有它：以前各处直接 {@code new AlertDialog.Builder()}，出来是系统白色方框、
 * 直角、居中悬浮，跟 App 的整体观感完全不搭。这个工具做成和「菜单」同一套：
 * 贴底、顶部大圆角、拖拽条、底部预留导航栏高度、内容可滚动。
 *
 * <p>用法：
 * <pre>
 *   Dialog d = SheetPanel.show(act, ui, "标题", "副标题", (list, dlg) -&gt; {
 *       list.addView(ui.text("内容", 13, M3.ON_SURFACE, false));
 *   });
 * </pre>
 */
final class SheetPanel {

    interface Body {
        void build(LinearLayout list, Dialog dlg);
    }

    private SheetPanel() {
    }

    static Dialog show(Activity act, Ui ui, String title, String subtitle, Body body) {
        Dialog dlg = new Dialog(act, R.style.Theme_Magpie_Sheet);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ui.pageBg());
        float r = ui.dp(28);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(ui.dp(16), ui.dp(10), ui.dp(16),
                ui.dp(16) + MainActivity.barHeightOf(act, "navigation_bar_height"));

        // 拖拽条：整条可点，点一下关闭统一面板
        android.widget.FrameLayout handleWrap = new android.widget.FrameLayout(act);
        LinearLayout.LayoutParams hwlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(28));
        View handle = new View(act);
        handle.setBackground(ui.round(ui.col(M3.OUTLINE_VARIANT), 2));
        android.widget.FrameLayout.LayoutParams hlp =
                new android.widget.FrameLayout.LayoutParams(ui.dp(32), ui.dp(4));
        hlp.gravity = Gravity.CENTER;
        handleWrap.addView(handle, hlp);
        handleWrap.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        });
        root.addView(handleWrap);

        if (title != null && !title.isEmpty()) {
            TextView t = ui.text(title, 21, M3.ON_SURFACE, true);
            t.setPadding(ui.dp(4), 0, 0, ui.dp(4));
            root.addView(t);
        }
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = ui.text(subtitle, 12.5f, M3.ON_SURFACE_VARIANT, false);
            s.setLineSpacing(ui.dp(2), 1f);
            s.setPadding(ui.dp(4), 0, 0, ui.dp(10));
            root.addView(s);
        }

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        try {
            body.build(list, dlg);
        } catch (Throwable t) {
            AppTrace.add("ui", "sheet !! " + t.getClass().getSimpleName());
        }

        dlg.setContentView(root);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            int hp = act.getResources().getDisplayMetrics().heightPixels;
            int maxH = (int) (hp * 0.88f);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, Math.min(maxH, hp));
        }
        dlg.show();
        return dlg;
    }
}
