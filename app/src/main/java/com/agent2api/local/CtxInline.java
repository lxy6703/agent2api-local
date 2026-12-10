package com.agent2api.local;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 页面内「上下文窗口」展开器（照网页版）：折叠态一行，点开就在页面流里铺开
 * {@link CtxSheet#content}，不是弹窗。折叠状态用 {@link Collapse} 持久化，key 用 route id。
 */
final class CtxInline {

    private CtxInline() {
    }

    static View inline(final Activity act, final Ui ui, final JSONObject route) {
        JSONObject prompt = NativeData.obj(route, "prompt");
        final int window = prompt == null ? 0 : NativeData.num(prompt, "window");
        final int tokens = prompt == null ? 0 : NativeData.num(prompt, "tokens");
        final boolean has = prompt != null && window > 0;
        final long id = route == null ? 0 : route.optLong("id", 0);
        final String key = "ctx:" + id;
        final boolean exp = has && Collapse.expanded(act, key, false);

        LinearLayout box = ui.column();
        box.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        GradientDrawable hbg = ui.roundStroke(ui.col(M3.SURFACE_CONTAINER_LOW), 12,
                ui.col(M3.OUTLINE_VARIANT), 1f);
        ui.clickable(header, hbg);

        final TextView arrow = ui.text(exp ? "\u25BE" : "\u25B8", 12, M3.ON_SURFACE_VARIANT, false);
        arrow.setPadding(0, 0, ui.dp(6), 0);
        header.addView(arrow);

        TextView title = ui.text("上下文窗口", 12.5f, M3.ON_SURFACE, true);
        header.addView(title);

        String summary;
        if (!has) {
            summary = "无记录";
        } else {
            int pct = Math.round(tokens * 100f / window);
            summary = NativeData.tokens(tokens) + " / " + NativeData.tokens(window) + " · " + pct + "%";
        }
        TextView sum = ui.text(summary, 11, M3.ON_SURFACE_VARIANT, false);
        sum.setSingleLine(true);
        sum.setGravity(Gravity.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = ui.dp(8);
        header.addView(sum, slp);

        if (has) {
            header.addView(miniBar(ui, window > 0 ? Math.max(0, Math.min(100,
                    Math.round(tokens * 100f / window))) : 0),
                    new LinearLayout.LayoutParams(ui.dp(56), ui.dp(6)));
        }
        // 状态圆点：实时=青，已结束/无记录=灰
        boolean live = !NativeData.flag(route, "done") && has;
        View dot = new View(act);
        GradientDrawable dd = new GradientDrawable();
        dd.setShape(GradientDrawable.OVAL);
        dd.setColor(ui.col(live ? M3.TERTIARY : M3.OUTLINE_VARIANT));
        dot.setBackground(dd);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ui.dp(8), ui.dp(8));
        dlp.leftMargin = ui.dp(8);
        header.addView(dot, dlp);

        box.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final LinearLayout body = ui.column();
        body.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.setVisibility(exp ? View.VISIBLE : View.GONE);
        box.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (has) {
            if (exp) {
                fillBody(act, ui, route, body,lp0(act,ui));
            }
            final JSONObject routeRef = route;
            header.setOnClickListener(v -> {
                boolean now = body.getVisibility() != View.VISIBLE;
                if (now) {
                    fillBody(act, ui, routeRef, body, 0);
                    body.setVisibility(View.VISIBLE);
                    arrow.setText("\u25BE");
                } else {
                    body.setVisibility(View.GONE);
                    arrow.setText("\u25B8");
                }
                Collapse.setExpanded(act, key, now);
            });
        }
        // 长按标题 → 弹窗看全文（弹窗版保留）
        header.setOnLongClickListener(v -> {
            CtxSheet.show(act, ui, route);
            return true;
        });
        return box;
    }

    private static int lp0(Activity act, Ui ui) {
        return 0;
    }

    private static void fillBody(Activity act, Ui ui, JSONObject route, LinearLayout body, int unused) {
        if (body.getChildCount() > 0) {
            return;
        }
        try {
            body.addView(CtxSheet.content(act, ui, route));
        } catch (Throwable t) {
            AppTrace.add("ui", "ctxinline content !! " + t.getClass().getSimpleName());
        }
    }

    /** 迷你比例条：已用/剩余 两段。 */
    private static View miniBar(Ui ui, int usedPct) {
        LinearLayout track = new LinearLayout(ui.ctx);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(ui.round(ui.col(M3.SURFACE_CONTAINER_HIGHEST), 999));
        int used = Math.max(0, Math.min(100, usedPct));
        View fill = new View(ui.ctx);
        fill.setBackground(ui.round(ui.col(M3.TERTIARY), 999));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, used / 100f);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - used / 100f);
        track.addView(fill, flp);
        track.addView(new View(ui.ctx), rlp);
        return track;
    }
}
