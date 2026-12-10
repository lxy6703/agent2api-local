package com.agent2api.local;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 目录：网关当前能路由到哪些模型、各家有什么能力。
 *
 * <p><b>为什么不是「脱敏」</b>：脱敏是 magpie 自己的隐私功能，Agent2API 没有这块
 * （{@code /api/masking/*}、{@code /api/privacy-model} 实测全是 404）。这一页改成
 * 展示 Agent2API 真正提供的东西 —— {@code /api/routing/groups} 的路由目录：
 *
 * <ul>
 *   <li>每个「供应商 × 模型」一条，按供应商分组</li>
 *   <li>能力标签：图片 / 推理 / 工具调用 / 视频 / 输入输出上限</li>
 *   <li>该组合下有几个可用账号</li>
 * </ul>
 *
 * 这是用户最常问的「我现在能用哪些模型」的直接答案。
 */
final class NativePageMasking extends NativePage {

    NativePageMasking(NativeHome host) {
        super(host);
    }

    @Override
    String name() {
        return "目录";
    }

    @Override
    void load() {
        A2aApi.Result r = A2aApi.routingGroups(host);
        host.post(() -> {
            content.removeAllViews();
            if (!r.ok()) {
                if (handleUnreachable(r.why())) { loading = false; return; }
                card("读不到路由目录", new String[][]{{"原因", r.why()}});
                painted = true;
                loading = false;
                rechecksDone();
                return;
            }
            JSONObject d = r.data();
            JSONArray catalog = d == null ? null : d.optJSONArray("catalog");
            if (catalog == null || catalog.length() == 0) {
                card("路由目录为空", new String[][]{
                        {"说明", "网关还没有可用模型"},
                        {"提示", "先在网页面板登录一个账号"},
                });
                painted = true;
                loading = false;
                rechecksDone();
                return;
            }

            // 按供应商分组，保持上游顺序
            Map<String, List<JSONObject>> byProv = new LinkedHashMap<>();
            for (int i = 0; i < catalog.length(); i++) {
                JSONObject it = catalog.optJSONObject(i);
                if (it == null) {
                    continue;
                }
                String pid = it.optString("provider", "?");
                List<JSONObject> l = byProv.get(pid);
                if (l == null) {
                    l = new ArrayList<>();
                    byProv.put(pid, l);
                }
                l.add(it);
            }

            // 顶部汇总
            card("总览", new String[][]{
                    {"供应商", String.valueOf(byProv.size())},
                    {"模型组合", String.valueOf(catalog.length())},
            });

            for (Map.Entry<String, List<JSONObject>> e : byProv.entrySet()) {
                List<JSONObject> items = e.getValue();
                List<String[]> rows = new ArrayList<>();
                for (JSONObject it : items) {
                    String name = it.optString("name", "");
                    String model = it.optString("model", "");
                    String label = name.isEmpty() ? model : name;
                    if (label.isEmpty()) {
                        label = "default";
                    }
                    int acct = it.optInt("accountCount", 0);
                    String caps = capsOf(it.optJSONObject("capabilities"));
                    String right = caps + (acct > 0 ? "  ·  " + acct + " 账号" : "");
                    rows.add(new String[]{label, right});
                }
                String label = items.isEmpty() ? e.getKey()
                        : items.get(0).optString("providerLabel", e.getKey());
                card(label + "（" + items.size() + "）", rows.toArray(new String[0][]));
            }

            painted = true;
            loading = false;
            rechecksDone();
        });
    }

    /** 把 capabilities 拼成「图片 · 工具 · 8k→4k」这种短标签。 */
    private static String capsOf(JSONObject cap) {
        if (cap == null) {
            return "—";
        }
        List<String> parts = new ArrayList<>();
        if (cap.optBoolean("supportsImages", false)) {
            parts.add("图片");
        }
        if (cap.optBoolean("supportsReasoning", false)) {
            parts.add("推理");
        }
        if (cap.optBoolean("supportsToolCall", false)) {
            parts.add("工具");
        }
        if (cap.optBoolean("supportsVideo", false)) {
            parts.add("视频");
        }
        int in = cap.optInt("maxInputTokens", 0);
        int out = cap.optInt("maxOutputTokens", 0);
        if (in > 0 || out > 0) {
            parts.add(k(in) + "→" + k(out));
        }
        return parts.isEmpty() ? "—" : String.join(" · ", parts);
    }

    private static String k(int v) {
        if (v <= 0) {
            return "?";
        }
        return v >= 1000 ? (v / 1000) + "k" : String.valueOf(v);
    }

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

        for (String[] row : rows) {
            LinearLayout line = new LinearLayout(host);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(0, ui.dp(5), 0, ui.dp(5));

            TextView l = new TextView(host);
            l.setText(row[0]);
            l.setTextSize(13);
            l.setTextColor(ui.col(M3.ON_SURFACE));
            line.addView(l, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView v = new TextView(host);
            v.setText(row[1]);
            v.setTextSize(11.5f);
            v.setTextColor(ui.col(M3.ON_SURFACE_VARIANT));
            v.setGravity(Gravity.END);
            line.addView(v);
            c.addView(line);
        }

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(10);
        content.addView(c, lp);
    }
}
