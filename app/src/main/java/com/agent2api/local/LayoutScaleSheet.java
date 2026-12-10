package com.agent2api.local;

import android.app.Activity;
import android.app.Dialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「布局/字体大小」面板：布局档位与字体档位一起调。
 *
 * <p>四个选项：小 / 适中 / 大 / 自适应。
 * 「自适应」是默认——按屏幕宽度（360dp 基准、钳 0.85~1.30）和系统字体一起算；
 * 选「小/适中/大」则用固定倍率，且不再叠加系统字体，保证选多大就是多大。
 *
 * <p>注意按钮索引与 Prefs 值不是一回事：Prefs 里 0=自适应、1=小、2=适中、3=大。
 */
final class LayoutScaleSheet {

    /** 按钮顺序：小 / 适中 / 大 / 自适应。 */
    private static final String[] NAMES = {"小", "适中", "大", "自适应"};
    /** 按钮索引 → Prefs 值。 */
    private static final int[] BTN2MODE = {1, 2, 3, 0};

    private LayoutScaleSheet() {
    }

    static void show(final Activity act, final Ui ui) {
        final int curPref = Prefs.layoutMode(act);
        int cb = 3;
        for (int i = 0; i < BTN2MODE.length; i++) {
            if (BTN2MODE[i] == curPref) {
                cb = i;
                break;
            }
        }

        final int curBtn = cb;
        SheetPanel.show(act, ui, "布局/字体大小",
                "选完立刻生效。「自适应」按你这台手机的屏幕宽度和系统字体自动算，"
                        + "换手机或调系统字体都会跟着变；"
                        + "「小/适中/大」是固定倍率，选多大就是多大（不再叠加系统字体）。",
                new SheetPanel.Body() {
                    @Override
                    public void build(LinearLayout list, final Dialog dlg) {
                        // 4 个档位：两行两列
                        for (int rowIdx = 0; rowIdx < 2; rowIdx++) {
                            LinearLayout row = ui.row();
                            row.setLayoutParams(ui.matchWrap(rowIdx == 0 ? 10 : 8));
                            for (int col = 0; col < 2; col++) {
                                final int mode = rowIdx * 2 + col;
                                boolean on = curBtn == mode;
                                TextView chip = ui.pill(NAMES[mode],
                                        on ? M3.PRIMARY_CONTAINER : M3.SURFACE_CONTAINER_HIGH,
                                        on ? M3.ON_PRIMARY_CONTAINER : M3.ON_SURFACE);
                                chip.setGravity(android.view.Gravity.CENTER);
                                chip.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
                                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                                if (col == 1) {
                                    lp.leftMargin = ui.dp(8);
                                }
                                chip.setLayoutParams(lp);
                                chip.setOnClickListener(new View.OnClickListener() {
                                    @Override
                                    public void onClick(View v) {
                                        int want = BTN2MODE[mode];
                                        if (want == Prefs.layoutMode(act)) {
                                            return;
                                        }
                                        Prefs.setLayoutMode(act, want);
                                        dlg.dismiss();
                                        ThemeSwitch.recreate(act);
                                    }
                                });
                                row.addView(chip);
                            }
                            list.addView(row);
                        }

                        // 当前生效值
                        list.addView(ui.text(currentText(act, curPref), 11.5f,
                                M3.ON_SURFACE_VARIANT, false), ui.matchWrap(14));

                        TextView tip = ui.text("提示：调到「大」后如果某些地方还是挤，"
                                        + "可以再配合「界面主题」里的排版风格一起调。",
                                11, M3.ON_SURFACE_VARIANT, false);
                        tip.setLineSpacing(ui.dp(2), 1f);
                        list.addView(tip);

                        // 恢复默认
                        TextView reset = ui.pill("恢复默认（自适应）",
                                M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
                        reset.setGravity(android.view.Gravity.CENTER);
                        reset.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
                        reset.setLayoutParams(ui.matchWrap(16));
                        reset.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                Prefs.setLayoutMode(act, 0);
                                Prefs.setTextScaleIndex(act, 0);
                                dlg.dismiss();
                                ThemeSwitch.recreate(act);
                            }
                        });
                        list.addView(reset);
                    }
                });
    }

    private static String currentText(Activity act, int cur) {
        if (cur == 0) {
            float fs = 1f;
            int wDp = 360;
            try {
                android.content.res.Configuration cfg = act.getResources().getConfiguration();
                fs = cfg.fontScale;
                if (cfg.screenWidthDp > 0) {
                    wDp = cfg.screenWidthDp;
                }
            } catch (Throwable ignored) {
            }
            float u = Ui.clampScale(wDp / Ui.BASE_W_DP);
            float t = Ui.clampScale(fs);
            return "当前：自适应（屏幕 " + wDp + "dp → 布局 " + Math.round(u * 100)
                    + "%，系统字体 " + Math.round(fs * 100) + "% → 字体 "
                    + Math.round(t * 100) + "%）";
        }
        String nm = cur == 1 ? "小" : cur == 2 ? "适中" : "大";
        return "当前：" + nm + "（布局 " + Math.round(Ui.FIXED_UI[cur] * 100)
                + "%，字体 " + Math.round(Ui.FIXED_TEXT[cur] * 100) + "%）";
    }
}
