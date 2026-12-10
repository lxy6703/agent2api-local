package com.agent2api.local;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 插件 Chrome 登录子面板：粘贴 Marvis 回调 / E2Sci / ChatExcel 三项网页登录。 */
final class ChromeLoginSheet {

    private ChromeLoginSheet() {
    }

    static void show(final NativeHome host, final Ui ui) {
        final Activity act = host;
        SheetPanel.show(act, ui, "插件 Chrome 登录",
                "在 App 内打开对应网页完成登录，登录完回到 magpie。",
                new SheetPanel.Body() {
                    @Override
                    public void build(LinearLayout list, final Dialog dlg) {
                        list.addView(row(act, ui, dlg, R.drawable.ic_link,
                                "粘贴 Marvis 登录回调",
                                "浏览器里登录完，把地址栏整条 URL 贴进来",
                                () -> host.chromeLoginMarvis()));
                        list.addView(row(act, ui, dlg, R.drawable.ic_external_link,
                                "E2Sci 网页登录",
                                "在 App 内登录 E2Sci（无需 Chromium）",
                                () -> host.chromeLoginE2Sci()));
                        list.addView(row(act, ui, dlg, R.drawable.ic_external_link,
                                "ChatExcel 网页登录",
                                "在 App 内登录酷表 ChatExcel",
                                () -> host.chromeLoginChatExcel()));
                    }
                });
    }

    private static View row(Activity act, Ui ui, final Dialog dlg, int iconRes,
                            String title, String sub, final Runnable action) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(12), ui.dp(11), ui.dp(10), ui.dp(11));
        GradientDrawable bg = ui.roundStroke(ui.col(M3.SURFACE_CONTAINER_LOW), 14,
                ui.col(M3.OUTLINE_VARIANT), 1f);
        ui.clickable(row, bg);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = ui.dp(8);
        row.setLayoutParams(rlp);

        if (iconRes != 0) {
            android.widget.ImageView iv = new android.widget.ImageView(act);
            iv.setImageResource(iconRes);
            iv.setColorFilter(ui.col(M3.ON_SURFACE_VARIANT));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ui.dp(18), ui.dp(18));
            ilp.rightMargin = ui.dp(10);
            row.addView(iv, ilp);
        }
        LinearLayout texts = new LinearLayout(act);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(texts, tlp);
        texts.addView(ui.text(title, 13, M3.ON_SURFACE, true));
        TextView s = ui.text(sub, 11, M3.ON_SURFACE_VARIANT, false);
        s.setLayoutParams(ui.matchWrap(2));
        texts.addView(s);
        row.addView(ui.text("›", 16, M3.ON_SURFACE_VARIANT, false));

        row.setOnClickListener(v -> {
            dlg.dismiss();
            try {
                action.run();
            } catch (Throwable t) {
                AppTrace.add("ui", "chromelogin !! " + t.getClass().getSimpleName());
            }
        });
        return row;
    }
}
