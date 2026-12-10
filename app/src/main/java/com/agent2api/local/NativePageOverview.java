package com.agent2api.local;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 概览：Agent2API 网关现在怎么样。
 *
 * <h3>为什么不是「今天用了多少 token」</h3>
 * 用量统计在 Agent2API 里走它自己的账号体系，纯本机 API 模式拿不到
 * （{@code /api/usage} 返回 401「请先在桌面端完成登录」）。这里展示它真正给出的实时状态：
 *
 * <ul>
 *   <li><b>运行状态</b> —— 版本、架构、运行时长、部署形态（{@code /api/system-info} 的 app/runtime）</li>
 *   <li><b>实时计数</b> —— 账号数、模型数、进行中请求（同上的 stats）</li>
 *   <li><b>并发占用</b> —— 交互/后台/连接（同上的 capacity.usage）</li>
 *   <li><b>网关地址</b> —— API / 面板 / 端口 / 局域网</li>
 *   <li><b>最近日志</b> —— {@code /api/logs} 的最后几条</li>
 * </ul>
 *
 * 请求量、token、费用在网页面板里有（那里带登录态），原生页不重复造。
 */
final class NativePageOverview extends NativePage {

    NativePageOverview(NativeHome host) {
        super(host);
    }

    @Override
    String name() {
        return "概览";
    }

    @Override
    void load() {
        A2aApi.Result si = A2aApi.systemInfo(host);
        A2aApi.Result lg = A2aApi.logs(host);
        host.post(() -> {
            content.removeAllViews();
            if (!si.ok()) {
                if (handleUnreachable(si.why())) { loading = false; return; }
                card("读不到网关状态", new String[][]{{"原因", si.why()}, {"提示", "下拉刷新重试"}});
                painted = true;
                loading = false;
                rechecksDone();
                return;
            }
            JSONObject d = si.data();
            if (d == null) {
                card("读不到网关状态", new String[][]{{"原因", "返回内容解析失败"}});
                painted = true;
                loading = false;
                return;
            }
            JSONObject app = d.optJSONObject("app");
            JSONObject runtime = d.optJSONObject("runtime");
            JSONObject stats = d.optJSONObject("stats");
            JSONObject capacity = d.optJSONObject("capacity");
            JSONObject usage = capacity == null ? null : capacity.optJSONObject("usage");

            // 运行状态
            java.util.List<String[]> rows = new java.util.ArrayList<>();
            rows.add(new String[]{"版本", app == null ? "?" : app.optString("version", "?")});
            if (runtime != null) {
                rows.add(new String[]{"架构", runtime.optString("arch", "?")
                        + " / " + runtime.optString("os", "?")});
                rows.add(new String[]{"已运行", uptime(runtime.optLong("uptimeSeconds", 0))});
                rows.add(new String[]{"部署形态", runtime.optString("deployment", "?")});
            }
            card("运行状态", rows.toArray(new String[0][]));

            // 实时计数
            if (stats != null) {
                java.util.List<String[]> r2 = new java.util.ArrayList<>();
                r2.add(new String[]{"账号", stats.optInt("accounts", 0)
                        + "（启用 " + stats.optInt("enabledAccounts", 0) + "）"});
                r2.add(new String[]{"模型", String.valueOf(stats.optInt("models", 0))});
                r2.add(new String[]{"进行中请求", String.valueOf(stats.optInt("inFlight", 0))});
                r2.add(new String[]{"今日请求", String.valueOf(stats.optInt("requests", 0))});
                int limited = stats.optInt("limitedAccounts", 0);
                if (limited > 0) {
                    r2.add(new String[]{"受限账号", String.valueOf(limited)});
                }
                card("实时计数", r2.toArray(new String[0][]));
            }

            // 并发占用
            if (usage != null) {
                java.util.List<String[]> r3 = new java.util.ArrayList<>();
                r3.add(new String[]{"交互", usage.optInt("interactive", 0)
                        + " / " + cap(capacity, "interactive")});
                r3.add(new String[]{"后台", usage.optInt("background", 0)
                        + " / " + cap(capacity, "background")});
                r3.add(new String[]{"连接", usage.optInt("connections", 0)
                        + " / " + cap(capacity, "connections")});
                int queued = usage.optInt("queued", 0);
                if (queued > 0) {
                    r3.add(new String[]{"排队", String.valueOf(queued)});
                }
                long mem = usage.optLong("memoryBytes", 0);
                if (mem > 0) {
                    r3.add(new String[]{"内存", String.format(Locale.US,
                            "%.1f MB", mem / 1048576.0)});
                }
                card("并发占用", r3.toArray(new String[0][]));
            }

            // 网关
            card("网关", new String[][]{
                    {"API 地址", A2aService.webUrl(host) + "v1"},
                    {"面板地址", A2aService.webUrl(host)},
                    {"端口", String.valueOf(A2aService.port(host))},
                    {"局域网", Prefs.lan(host) ? "已开启" : "仅本机"},
            });

            // 最近日志
            java.util.List<String[]> r5 = new java.util.ArrayList<>();
            if (!lg.ok()) {
                r5.add(new String[]{"—", lg.why()});
            } else {
                JSONObject ld = lg.data();
                org.json.JSONArray entries = ld == null ? null : ld.optJSONArray("entries");
                int shown = 0;
                if (entries != null) {
                    for (int i = entries.length() - 1; i >= 0 && shown < 8; i--) {
                        JSONObject e = entries.optJSONObject(i);
                        if (e == null) {
                            continue;
                        }
                        String msg = e.optString("message", "");
                        if (msg.isEmpty()) {
                            continue;
                        }
                        if (msg.length() > 70) {
                            msg = msg.substring(0, 70) + "…";
                        }
                        r5.add(new String[]{e.optString("level", ""), msg});
                        shown++;
                    }
                }
                if (shown == 0) {
                    r5.add(new String[]{"—", "暂无日志"});
                }
            }
            card("最近日志", r5.toArray(new String[0][]));

            painted = true;
            loading = false;
            rechecksDone();
        });
    }

    // ------------------------------------------------------------------

    private void card(String title, String[][] rows) {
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

        for (String[] r : rows) {
            LinearLayout line = new LinearLayout(host);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(0, ui.dp(5), 0, ui.dp(5));

            TextView l = new TextView(host);
            l.setText(r[0]);
            l.setTextSize(12);
            l.setTextColor(ui.col(M3.ON_SURFACE_VARIANT));
            line.addView(l, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView v = new TextView(host);
            v.setText(r[1]);
            v.setTextSize(13);
            v.setTextColor(ui.col(M3.ON_SURFACE));
            v.setGravity(Gravity.END);
            line.addView(v);
            c.addView(line);
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(10);
        content.addView(c, lp);
    }

    private static String cap(JSONObject capacity, String key) {
        if (capacity == null) {
            return "?";
        }
        JSONObject eff = capacity.optJSONObject("effective");
        if (eff == null) {
            return "?";
        }
        int v = eff.optInt(key, -1);
        return v < 0 ? "?" : String.valueOf(v);
    }

    private static String uptime(long sec) {
        if (sec <= 0) {
            return "—";
        }
        long d = sec / 86400;
        long h = (sec % 86400) / 3600;
        long m = (sec % 3600) / 60;
        if (d > 0) {
            return String.format(Locale.US, "%d 天 %d 小时", d, h);
        }
        if (h > 0) {
            return String.format(Locale.US, "%d 小时 %d 分", h, m);
        }
        return String.format(Locale.US, "%d 分 %d 秒", m, sec % 60);
    }
}
