package com.agent2api.local;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 服务：日志与路由追踪。
 *
 * <p><b>为什么不是「用量」</b>：token / 请求量 / 费用这些统计在 Agent2API 里
 * 需要它的账号登录态（{@code /api/usage} 返回 401「请先在桌面端完成登录」），
 * 纯本机 API 模式拿不到。所以这一页改成展示本机真正能读到的两类运行时数据：
 *
 * <ol>
 *   <li><b>日志</b> —— {@code /api/logs}，按级别着色，最近 30 条</li>
 *   <li><b>路由追踪</b> —— {@code /api/routing/trace}，最近若干次路由决定</li>
 * </ol>
 *
 * 想看用量/费用就点右上角开网页面板（那边带登录态）。
 */
final class NativePageUsage extends NativePage {

    private static final int LOG_LIMIT = 30;
    private static final int TRACE_LIMIT = 20;

    NativePageUsage(NativeHome host) {
        super(host);
    }

    @Override
    String name() {
        return "服务";
    }

    @Override
    void load() {
        A2aApi.Result trace = A2aApi.routingTrace(host, TRACE_LIMIT, 0);
        A2aApi.Result logs = A2aApi.logs(host);

        host.post(() -> {
            if (!logs.ok() && !trace.ok() && handleUnreachable(logs.why())) {
                loading = false;
                return;
            }
            content.removeAllViews();

            // 日志
            cardLogs(logs);

            // 路由追踪
            cardTrace(trace);

            painted = true;
            loading = false;
            rechecksDone();
        });
    }

    // ------------------------------------------------------------------

    private void cardLogs(A2aApi.Result r) {
        List<String[]> rows = new ArrayList<>();
        if (!r.ok()) {
            rows.add(new String[]{"—", r.why()});
        } else {
            JSONObject d = r.data();
            JSONArray es = d == null ? null : d.optJSONArray("entries");
            int shown = 0;
            if (es != null) {
                for (int i = es.length() - 1; i >= 0 && shown < LOG_LIMIT; i--) {
                    JSONObject e = es.optJSONObject(i);
                    if (e == null) {
                        continue;
                    }
                    String msg = e.optString("message", "");
                    if (msg.isEmpty()) {
                        JSONObject data = e.optJSONObject("data");
                        msg = data == null ? "" : data.optString("action", "");
                        if (msg.isEmpty()) {
                            continue;
                        }
                    }
                    String lv = e.optString("level", "");
                    String cat = e.optString("category", "");
                    String tag = lv.isEmpty() ? cat : (lv + (cat.isEmpty() ? "" : "/" + cat));
                    if (msg.length() > 90) {
                        msg = msg.substring(0, 90) + "…";
                    }
                    rows.add(new String[]{tag, msg});
                    shown++;
                }
            }
            if (shown == 0) {
                rows.add(new String[]{"—", "暂无日志"});
            }
        }
        card("日志", rows);
    }

    private void cardTrace(A2aApi.Result r) {
        List<String[]> rows = new ArrayList<>();
        if (!r.ok()) {
            rows.add(new String[]{"—", r.why()});
        } else {
            JSONObject d = r.data();
            JSONArray ts = d == null ? null : d.optJSONArray("trace");
            if (ts == null && d != null) {
                ts = d.optJSONArray("entries");
            }
            int shown = 0;
            if (ts != null) {
                for (int i = 0; i < ts.length() && shown < TRACE_LIMIT; i++) {
                    JSONObject t = ts.optJSONObject(i);
                    if (t == null) {
                        continue;
                    }
                    String model = first(t, "model", "modelId", "requestModel");
                    String provider = first(t, "provider", "providerId", "accountProvider");
                    String acct = first(t, "account", "accountLabel", "loginName");
                    String status = first(t, "status", "result", "outcome");
                    StringBuilder sb = new StringBuilder();
                    if (!provider.isEmpty()) {
                        sb.append(provider);
                    }
                    if (!acct.isEmpty()) {
                        sb.append(sb.length() > 0 ? " · " : "").append(acct);
                    }
                    String left = sb.length() == 0 ? "—" : sb.toString();
                    String right = model.isEmpty() ? status : model
                            + (status.isEmpty() ? "" : "  " + status);
                    rows.add(new String[]{left, right});
                    shown++;
                }
            }
            if (shown == 0) {
                rows.add(new String[]{"—", "暂无路由记录"});
            }
        }
        card("路由追踪", rows);
    }

    private void card(String title, List<String[]> rows) {
        LinearLayout c = new LinearLayout(host);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ui.col(M3.SURFACE_CONTAINER));
        bg.setCornerRadius(ui.dp(14));
        c.setBackground(bg);
        int p = ui.dp(14);
        c.setPadding(p, p, p, p);

        TextView t = new TextView(host);
        t.setText(title);
        t.setTextSize(13);
        t.setTextColor(ui.col(M3.ON_SURFACE_VARIANT));
        t.setPadding(0, 0, 0, ui.dp(8));
        c.addView(t);

        for (String[] row : rows) {
            LinearLayout line = new LinearLayout(host);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(0, ui.dp(4), 0, ui.dp(4));

            TextView l = new TextView(host);
            l.setText(row[0]);
            l.setTextSize(11.5f);
            l.setTextColor(ui.col(M3.ON_SURFACE_VARIANT));
            l.setMaxLines(1);
            l.setPadding(0, 0, ui.dp(8), 0);
            line.addView(l);

            TextView v = new TextView(host);
            v.setText(row[1]);
            v.setTextSize(12);
            v.setTextColor(ui.col(M3.ON_SURFACE));
            v.setMaxLines(2);
            line.addView(v, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            c.addView(line);
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(10);
        content.addView(c, lp);
    }

    private static String first(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, "");
            if (!v.isEmpty() && !"null".equals(v)) {
                return v;
            }
        }
        return "";
    }
}
