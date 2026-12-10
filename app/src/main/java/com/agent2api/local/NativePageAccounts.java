package com.agent2api.local;

import android.content.ClipData;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 账号页：按供应商分组，两级折叠。
 *
 * <pre>
 * ▼ 天枢                    5 个账号 · 余额 $4.18
 *     ▸ 账号1                          $4.18
 *     ▸ 账号2                          $4.18
 * ▼ WorkBuddy               2 个账号 · Total credits 692 / 5342
 *     ▾ 个人1                Credits 0 / 500 · 最紧 61.6% 剩余
 *         [展开后的额度窗口、重置倒计时、读取时间]
 * </pre>
 *
 * <p>阶梯靠左内边距做：一级卡片左右各 14dp，二级缩进到 34dp，视觉上像树。
 * 供应商那一行写这家**合计**（余额去重相加、额度窗口按名字累加），
 * 不用点开就大致知道这家还有多少 —— 算法在 {@link QuotaAgg}。
 */
final class NativePageAccounts extends NativePage {

    /** 一级（供应商）缩进。 */
    private static final int INDENT_L1 = 14;
    /** 二级（账号）缩进。 */
    private static final int INDENT_L2 = 30;

    private final Map<String, String> offProviders = new LinkedHashMap<>();

    /** 签到的 /api/state 快照（开关+今日状态），签到动作后刷新。 */
    private volatile org.json.JSONObject checkinState;
    /** 账号级「今日缓存命中率」映射：key = provider + "|" + account，value = 0-100。 */
    private volatile java.util.Map<String, Double> cacheHitMap = java.util.Collections.emptyMap();
    private volatile boolean netArrived = false;
    /** 正在签到中的供应商（防止重复点）。 */
    private final java.util.Set<String> checkinBusy = new java.util.HashSet<>();

    /** 本次 render 读一次 plugin-checkin.json，供所有卡片共用（避免每张卡读一次盘）。 */
    private org.json.JSONObject diskCheckinRecs;

    /** 本次 render 的 provider→额度条目，签到弹窗要用它拿真实 checkinKey。 */
    private Map<String, List<JSONObject>> quotaByProvider = new LinkedHashMap<>();

    /** 最近一次渲染时的全部 provider key 和账号 key，用于「再点一次 tab 全部收起」。 */
    private final List<String> lastProviderKeys = new ArrayList<>();
    private final List<String> lastAccountKeys = new ArrayList<>();

    NativePageAccounts(NativeHome host) {
        super(host);
    }

    /**
     * 再点一次底栏「账号」：收起所有展开的供应商/账号卡片，并回到页面顶部。
     */
    @Override
    void collapseAndScrollTop() {
        boolean changed = false;
        for (String k : lastProviderKeys) {
            if (Collapse.expanded(host, k, false)) {
                Collapse.setExpanded(host, k, false);
                changed = true;
            }
        }
        for (String k : lastAccountKeys) {
            if (Collapse.expanded(host, k, false)) {
                Collapse.setExpanded(host, k, false);
                changed = true;
            }
        }
        if (changed) {
            // 收起后重画一次（refresh 走 rebuildKeepingScroll 会保留旧 scrollY）
            refresh(true);
        }
        // 无论是否重建，最后都显式回顶：否则「收起并回顶」只收起、不回顶。
        // 放在下一帧执行，兼容重建前/后两种时序，最终 scrollY 都是 0。
        scroll.post(() -> scroll.scrollTo(0, 0));
    }

    @Override
    String name() {
        return "账号";
    }

    @Override
    void load() {
        netArrived = false;
        // Agent2API 的账号与供应商目录都在 /api/accounts 里，一次请求拿全。
        A2aApi.Result r = A2aApi.accounts(host);

        if (!r.ok()) {
            final String why = r.why();
            host.post(() -> {
                if (!painted && handleUnreachable(why)) {
                    done();
                    return;
                }
                if (painted) {
                    host.toastPublic("刷新失败，保留旧内容");
                } else {
                    failed(why);
                }
                done();
            });
            return;
        }

        JSONObject d = r.data();
        if (d == null) {
            host.post(() -> {
                if (!painted) {
                    failed("返回内容解析失败");
                }
                done();
            });
            return;
        }

        JSONArray cards = toCards(d);

        host.post(() -> {
            onState.clear();
            offProviders.clear();
            checkinState = null;
            netArrived = true;
            render(cards);
            rechecksDone();
            done();
        });
    }

    /**
     * 把 {@code /api/accounts} 的响应摊成「额度卡片」数组。
     *
     * <p>渲染层原本吃的是 magpie 的 {@code /api/usage/quotas}：
     * 每项一个 {@code provider}（供应商 id）加若干账号/密钥字段。
     * 这里用同样的形状喂给它 —— 渲染代码一个字不用改。
     *
     * <p>Agent2API 的对应关系：
     * <ul>
     *   <li>{@code providers[]} → 卡片上的供应商分组（{@code id} / {@code label} /
     *       {@code category} / {@code count}）</li>
     *   <li>{@code accounts[]} → 具体账号（{@code provider} / {@code id} /
     *       {@code name} / {@code enabled}）</li>
     * </ul>
     * 没有账号的供应商也出一张卡，否则用户看不到「可以登录哪些家」。
     */
    private JSONArray toCards(JSONObject d) {
        JSONArray out = new JSONArray();
        JSONArray providers = d.optJSONArray("providers");
        JSONArray accounts = d.optJSONArray("accounts");
        String currentId = d.optString("currentAccountId", "");

        // provider id → 账号列表
        Map<String, List<JSONObject>> byProv = new LinkedHashMap<>();
        if (accounts != null) {
            for (int i = 0; i < accounts.length(); i++) {
                JSONObject a = NativeData.at(accounts, i);
                if (a == null) {
                    continue;
                }
                String pid = NativeData.str(a, "provider", "");
                List<JSONObject> l = byProv.get(pid);
                if (l == null) {
                    l = new ArrayList<>();
                    byProv.put(pid, l);
                }
                l.add(a);
            }
        }

        if (providers != null) {
            for (int i = 0; i < providers.length(); i++) {
                JSONObject p = NativeData.at(providers, i);
                if (p == null) {
                    continue;
                }
                String pid = NativeData.str(p, "id", "");
                String label = NativeData.str(p, "label", pid);
                List<JSONObject> list = byProv.get(pid);

                if (list == null || list.isEmpty()) {
                    // 没有账号：仍出一张卡，表示「这家可以登录」
                    JSONObject card = new JSONObject();
                    try {
                        card.put("provider", pid);
                        card.put("user", "");
                        card.put("alias", label);
                        card.put("name", label);
                        card.put("kind", "provider");
                        card.put("on", false);
                        card.put("loginAvailable", p.optBoolean("loginAvailable", false));
                        card.put("dynamicLogin", p.optBoolean("dynamicLogin", false));
                        card.put("category", NativeData.str(p, "category", ""));
                        card.put("accountCount", 0);
                    } catch (Throwable ignored) {
                    }
                    out.put(card);
                    continue;
                }

                for (JSONObject a : list) {
                    JSONObject card = new JSONObject();
                    try {
                        String aid = NativeData.str(a, "id", "");
                        String name = NativeData.str(a, "name", "");
                        boolean on = a.optBoolean("enabled", true);
                        card.put("provider", pid);
                        card.put("user", aid);
                        card.put("alias", name.isEmpty() ? aid : name);
                        card.put("name", name.isEmpty() ? label : name);
                        card.put("kind", "account");
                        card.put("on", on);
                        card.put("accountId", aid);
                        card.put("providerLabel", label);
                        card.put("current", aid.equals(currentId));
                        card.put("category", NativeData.str(p, "category", ""));
                        // 开关状态按渲染层的键位喂进去
                        onState.put(pid + "|" + aid, on);
                    } catch (Throwable ignored) {
                    }
                    out.put(card);
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------

    /** 把「缓存 · 更新中…」这类提示改成别的文案；没有提示就忽略（只改文本，不重建）。 */
    private void setCacheHintText(String s) {
        try {
            if (cacheHint != null) {
                cacheHint.setText(s);
            }
        } catch (Throwable t) {
            AppTrace.add("ui", "accounts hint !! " + t.getClass().getSimpleName());
        }
    }

    /** 安全分段构建：一段抛异常只记 AppTrace，不拖累其它（R4）。 */
    private void addSafe(LinearLayout into, String tag, java.util.concurrent.Callable<View> f) {
        try {
            View v = f.call();
            if (v != null) {
                // 强制覆盖 LP：权重 0、高度 WRAP，杜绝任何 builder 自带的 height=0+weight 生效
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        0f);
                into.addView(v, lp);
                AppTrace.add("ui", tag + " lp=" + lp.width + "x" + lp.height + " w=" + lp.weight);
            }
        } catch (Throwable t) {
            AppTrace.add("ui", tag + " !! " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void render(JSONArray quotas) {
        // 签到记录只落盘不进程内缓存，每轮渲染读一次即可
        diskCheckinRecs = Checkins.diskRecords(host);
        rebuildKeepingScroll(() -> {
            content.setOrientation(LinearLayout.VERTICAL);
            try {
                ViewGroup.LayoutParams clp = content.getLayoutParams();
                AppTrace.add("ui", "accounts content lp=" + (clp == null ? "-" : clp.width + "x" + clp.height)
                        + ((clp instanceof LinearLayout.LayoutParams)
                        ? " w=" + ((LinearLayout.LayoutParams) clp).weight : ""));
            } catch (Throwable ignored) {
            }
            content.removeAllViews();

            if (quotas == null || quotas.length() == 0) {
                addSafe(content, "accounts-empty", () -> {
                    LinearLayout b = ui.column();
                    b.setLayoutParams(new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    b.addView(emptyState());
                    b.addView(howToAdd());
                    return b;
                });
                return;
            }

            Map<String, List<JSONObject>> byProvider = new LinkedHashMap<>();
            for (int i = 0; i < quotas.length(); i++) {
                JSONObject q = NativeData.at(quotas, i);
                if (q == null) {
                    continue;
                }
                String p = NativeData.str(q, "provider", "?");
                List<JSONObject> list = byProvider.get(p);
                if (list == null) {
                    list = new ArrayList<>();
                    byProvider.put(p, list);
                }
                list.add(q);
            }

            // 按用户长按拖动保存的顺序重排（没保存过的按接口原序排在后面）
            final Map<String, List<JSONObject>> ordered = applyProviderOrder(byProvider);
            quotaByProvider = ordered;
            // 长按卡片可拖动换位置
            content.setOnDragListener(new CardDragListener());

            addSafe(content, "accounts-summary", () -> summaryBar(quotas, ordered.size()));
            addSafe(content, "accounts-tools", () -> expandAllBar(ordered));
            for (Map.Entry<String, List<JSONObject>> e : ordered.entrySet()) {
                final String pid = e.getKey();
                final List<JSONObject> list = e.getValue();
                addSafe(content, "accounts-pg " + pid, () -> providerGroup(pid, list));
            }

            lastProviderKeys.clear();
            lastAccountKeys.clear();
            for (Map.Entry<String, List<JSONObject>> e : ordered.entrySet()) {
                lastProviderKeys.add("prov:" + e.getKey());
                for (JSONObject q : e.getValue()) {
                    lastAccountKeys.add(accountKey(q));
                }
            }

            TextView foot = ui.text("额度由各家供应商接口读取，可能滞后几分钟；"
                            + "点账号那一行展开明细，右边「刷新」重读单个账号。",
                    11, M3.ON_SURFACE_VARIANT, false);
            foot.setPadding(ui.dp(24), ui.dp(16), ui.dp(24), 0);
            foot.setLineSpacing(ui.dp(2), 1f);
            content.addView(foot, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f));

            // R5：布局快照，便于自证
            final LinearLayout target = content;
            target.post(() -> {
                StringBuilder sb = new StringBuilder("accounts 布局: children=" + target.getChildCount()
                        + " contentH=" + target.getHeight() + " scrollY=" + scroll.getScrollY());
                for (int i = 0; i < target.getChildCount(); i++) {
                    View c = target.getChildAt(i);
                    sb.append(" #").append(i).append("=").append(c.getClass().getSimpleName())
                            .append("(").append(c.getWidth()).append("x").append(c.getHeight())
                            .append(" y=").append(c.getTop()).append("..").append(c.getBottom());
                    ViewGroup.LayoutParams lp = c.getLayoutParams();
                    if (lp != null) {
                        sb.append(" lp=").append(lp.width).append("x").append(lp.height);
                        if (lp instanceof LinearLayout.LayoutParams) {
                            sb.append(" wg=").append(((LinearLayout.LayoutParams) lp).weight);
                        }
                    }
                    sb.append(")");
                }
                AppTrace.add("ui", sb.toString());
            });
        });
    }

    private View summaryBar(JSONArray accounts, int providers) {
        LinearLayout card = ui.cardWithMargin();
        LinearLayout row = ui.row();

        // 上面三格：纯读数，结构一致（大数字 + 小标签）
        row.addView(ui.stat(String.valueOf(accounts.length()), "个账号", M3.ON_SURFACE, 1f));
        row.addView(ui.stat(String.valueOf(providers), "家供应商", M3.ON_SURFACE, 1f));

        // 第三格：总积分。比原来的「0 家已关闭」有用得多——那个值几乎恒为 0，
        // 白占三分之一栏位；积分是每天都会看的数。
        QuotaAgg.Total tot = QuotaAgg.total(accounts);
        row.addView(ui.stat(tot.value, "总积分", M3.ON_SURFACE, 1f));

        card.addView(row);

        // 总积分的「剩余：xxx」单独一行，跟在三格下面。
        // 为什么不塞进 stat 的小标签：那行只有 11sp 一截宽度，写不下「剩余 1710 / 10903 积分」，
        // 单独一行反而能写全，也不会把 15/8 那两个数字的基线拉歪。
        if (!tot.note.isEmpty()) {
            TextView note = ui.text(tot.note, 11.5f, M3.ON_SURFACE_VARIANT, false);
            note.setSingleLine(true);
            note.setEllipsize(android.text.TextUtils.TruncateAt.END);
            note.setLayoutParams(ui.matchWrap(6));
            card.addView(note);
        }

        // 下面一条状态行：状态点 + 文案 + 右对齐入口。
        // 和上面的「读数」在物理上分开，一类信息一件事。
        boolean anyOn = checkinState != null && anyCheckinOn(checkinState);
        LinearLayout bar = ui.row();
        bar.setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(0));
        bar.setClickable(true);
        bar.setFocusable(true);
        bar.setOnClickListener(v -> showCheckinSheet());

        bar.addView(ui.dot(anyOn ? M3.TERTIARY : M3.OUTLINE_VARIANT, 6));
        TextView sub = ui.text(anyOn ? "自动签到已开启" : "自动签到未开启", 12,
                anyOn ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT, false);
        LinearLayout.LayoutParams slp = ui.wrap();
        slp.leftMargin = ui.dp(6);
        bar.addView(sub, slp);
        bar.addView(new View(host), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));

        // 「签到站」入口：塞在这一行原有的空白里，不新增行、不改变卡片高度。
        TextView wbEntry = ui.text("签到站 ›", 12, M3.PRIMARY, true);
        wbEntry.setPadding(ui.dp(6), ui.dp(2), ui.dp(12), ui.dp(2));
        wbEntry.setOnClickListener(v -> WbCenter.show(host, ui));
        bar.addView(wbEntry);

        bar.addView(ui.text("设置 ›", 12, M3.PRIMARY, false));

        card.addView(bar);
        return card;
    }

    /**
     * 自动签到弹层：每家供应商一个开关行。
     *
     * <p>上游没有总开关，每家各自一个（内置四家 + 插件型）。这里列出的
     * 是「有账号可签」的：内置四家恒列（开关本来就要有地方放），插件型
     * 只列 checkinPlugins 里报上来的。
     */
    private void showCheckinSheet() {
        if (checkinState == null) {
            host.toastPublic("读不到签到状态，稍后再试");
            return;
        }
        LinearLayout box = ui.column();
        int pad = ui.dp(18);
        box.setPadding(pad, ui.dp(8), pad, ui.dp(6));

        TextView tip = ui.text("打开后 magpie 每天自动帮这家账号签到领积分；"
                        + "也可以在下面的供应商卡片上手动点「签到」。",
                12, M3.ON_SURFACE_VARIANT, false);
        tip.setLineSpacing(ui.dp(2), 1f);
        tip.setLayoutParams(ui.matchWrap(10));
        box.addView(tip);

        Map<String, Boolean> sw = Checkins.switches(checkinState);
        android.widget.ScrollView sc = new android.widget.ScrollView(host);
        LinearLayout list = ui.column();
        // 顺序：内置四家恒列，然后是 pluginCheckins / checkinPlugins 里出现的插件型
        java.util.List<String> order = new java.util.ArrayList<>();
        for (int i = 0; i < Checkins.BUILTIN.length; i++) {
            order.add(Checkins.BUILTIN[i][0]);
        }
        java.util.List<String> pluginOnly = new java.util.ArrayList<>();
        JSONObject st = checkinState.optJSONObject("settings");
        JSONObject pcMap = st == null ? null : st.optJSONObject("pluginCheckins");
        if (pcMap != null) {
            java.util.Iterator<String> it = pcMap.keys();
            while (it.hasNext()) {
                String id = it.next();
                String key = "plugin:" + id;
                // 内置四家对应的插件层 id 不重复列（它们已由供应商级那行代表）
                if (!isInheritedPluginId(id) && !order.contains(key)) {
                    pluginOnly.add(key);
                }
            }
        }
        for (String k : sw.keySet()) {
            if (k.startsWith("plugin:") && !order.contains(k) && !pluginOnly.contains(k)) {
                pluginOnly.add(k);
            }
        }
        order.addAll(pluginOnly);
        final Map<String, android.widget.Switch> live = new LinkedHashMap<>();
        for (String vendor : order) {
            Boolean on = sw.get(vendor);
            if (on == null) {
                // 内置四家从 switches 一定有值；插件型没值就当关
                on = false;
            }
            String name = vendor.startsWith("plugin:")
                    ? NativeData.pretty(vendor.substring("plugin:".length()))
                    : vendorTitle(vendor);
            // 账号级单独关掉的个数（网页每个账号自己那行开关）
            final String vendorKey = vendor;
            int offN = Checkins.offAccountCount(checkinState, vendorKey,
                    quotasFor(vendorKey));

            android.widget.Switch swv = new android.widget.Switch(host);
            swv.setText(name);
            swv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(14.5f));
            swv.setTextColor(ui.col(offN > 0 ? M3.TERTIARY : M3.ON_SURFACE));
            swv.setChecked(on);
            swv.setPadding(0, ui.dp(10), 0, ui.dp(10));
            swv.setLineSpacing(ui.dp(1), 1f);
            swv.setTag(offN);
            live.put(vendor, swv);
            swv.setOnCheckedChangeListener((b, checked) -> {
                swv.setEnabled(false);
                host.bg(() -> {
                    JSONObject[] out = {checkinState};
                    String err = Checkins.setSwitch(host, vendor, checked, out);
                    host.post(() -> {
                        swv.setEnabled(true);
                        if (err != null) {
                            swv.setChecked(!checked);
                            host.toastPublic("设不上：" + err);
                        } else {
                            checkinState = out[0];
                            host.toastPublic(name + " 自动签到已" + (checked ? "开启" : "关闭"));
                            // 头部状态点跟这口开关联动：立即重读本页
                            refresh(true);
                        }
                    });
                });
            });
            list.addView(swv);
            if (offN > 0) {
                // 账号级单独关掉的提示：Switch 多行不可靠，另起一行小字
                TextView offTip = ui.text(offN + " 个账号已单独关闭（在网页供应商详情里改）",
                        11, M3.TERTIARY, false);
                offTip.setPadding(ui.dp(4), 0, 0, ui.dp(8));
                list.addView(offTip);
            }
        }
        sc.addView(list);
        box.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(300)));

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(host)
                .setTitle("自动签到")
                .setView(box)
                .setPositiveButton("关闭", null)
                .setCancelable(true)
                .create();
        host.styleDialogPublic(dlg);
        dlg.show();
    }

    /**
     * 自动签到是否「已开启」：**全部**都开着才算（爸爸定的口径）——
     * 供应商级开关（内置四家 + 插件型）和账号级开关（checkinAccounts）
     * 任何一个没开，就是「未开启自动签到」。
     * <p>为什么账号级也要算：网页后台能单独把某个账号设为「不参与每日
     * 自动签到」（settings/checkin-account），那也是一种"没开"。
     */
    private boolean anyCheckinOn(JSONObject state) {
        java.util.Map<String, Boolean> sw = Checkins.switches(state);
        if (sw.isEmpty()) {
            return false;
        }
        for (Boolean b : sw.values()) {
            if (!b) {
                return false;
            }
        }
        // 账号级：只有「当前真实存在的账号」被关掉才算没开全。
        // checkinOff 是累积数组，删掉的账号会留残留（WorkBuddy 曾残留 10 条），
        // 所以必须拿 quotas 里的 checkinKey 求交集，不能只看数组非空。
        for (Map.Entry<String, List<JSONObject>> e : quotaByProvider.entrySet()) {
            if (Checkins.offAccountCount(state, e.getKey(), e.getValue()) > 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 签到弹窗里的 vendor key（"workbuddy" 或 "plugin:dumate"）→ 对应的额度条目。
     * 找不到返回 null（offAccountCount 会退回按前缀计数）。
     */
    private List<JSONObject> quotasFor(String vendorKey) {
        if (vendorKey == null || quotaByProvider.isEmpty()) {
            return null;
        }
        List<JSONObject> l = quotaByProvider.get(vendorKey);
        if (l != null) {
            return l;
        }
        if (vendorKey.startsWith("plugin:")) {
            return quotaByProvider.get(vendorKey.substring("plugin:".length()));
        }
        return null;
    }

    /**
     * 这个 outcome 是不是「不可签」（不是「未签」）。
     *
     * <p>对齐上游 app.js 的 checkinRow 分支：
     * <ul>
     *   <li>{@code inactive} —— 现在没有签到活动（ZCode 免费计划就报这个）</li>
     *   <li>{@code ineligible} —— 账号不符合条件</li>
     *   <li>{@code captcha} —— 要验证码，magpie 不解</li>
     *   <li>{@code own-app} —— 得去厂商自己的 App 里签</li>
     * </ul>
     */
    private static boolean isNotCheckinable(String outcome) {
        return "inactive".equals(outcome) || "ineligible".equals(outcome)
                || "captcha".equals(outcome) || "own-app".equals(outcome);
    }

    /** 这个插件 provider id 是不是内置四家某个变体（弹层里不重复列）。 */
    private static boolean isInheritedPluginId(String id) {
        for (String[] m : new String[][]{
                {"workbuddy", "workbuddy"}, {"trae", "trae-cn"},
                {"minimax", "minimax-code"}, {"minimax", "minimax-code-global"},
                {"qoder", "qoder"}, {"qoder", "qoder-cn"}}) {
            if (m[1].equals(id)) {
                return true;
            }
        }
        return false;
    }

    private static String vendorTitle(String vendor) {
        for (int i = 0; i < Checkins.BUILTIN.length; i++) {
            if (Checkins.BUILTIN[i][0].equals(vendor)) {
                return Checkins.VENDOR_TITLES[i];
            }
        }
        return vendor;
    }

    /** 「全部展开 / 全部收起」两个小胶囊，省得一家家点。 */
    private View expandAllBar(Map<String, List<JSONObject>> byProvider) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ui.dp(8), 0, ui.dp(2));

        // 统一精致的胶囊：主操作(刷新模型)用强调色，次操作(全部模型/展开)用描边款
        LinearLayout refreshModels = ui.actionButton(R.drawable.ic_rotate_cw, "刷新模型", 0, false, Pastel.SKY);
        refreshModels.setOnClickListener(v -> refreshModels());
        row.addView(refreshModels);

        LinearLayout allModels = ui.actionButton(R.drawable.ic_layout_dashboard, "全部模型", 0, false, Pastel.VIOLET);
        LinearLayout.LayoutParams mlp = ui.wrap();
        mlp.leftMargin = ui.dp(8);
        allModels.setOnClickListener(v -> showAllModels());
        row.addView(allModels, mlp);

        // 添加供应商：跳到 magpie 网页的「供应商」页
        LinearLayout addProvider = ui.actionButton(R.drawable.ic_link, "添加供应商", 0, false, Pastel.SAND);
        LinearLayout.LayoutParams alp = ui.wrap();
        alp.leftMargin = ui.dp(8);
        addProvider.setOnClickListener(v -> host.openProvidersPage());
        row.addView(addProvider, alp);

        // 展开/收起合成一颗切换胶囊（整行横向可滑动，不靠 spacer）

        boolean anyExpanded = false;
        for (String p : byProvider.keySet()) {
            if (Collapse.expanded(host, "prov:" + p, false)) {
                anyExpanded = true;
                break;
            }
        }
        final boolean exp = anyExpanded;
        LinearLayout toggle = ui.actionButton(R.drawable.ic_arrow_down_to_line,
                exp ? "全部收起" : "全部展开", 0, false, Pastel.MINT);
        toggle.setOnClickListener(v -> {
            // 两层都要动：只收 prov: 层的话账号卡还是展开的，看着没反应
            for (Map.Entry<String, List<JSONObject>> e : byProvider.entrySet()) {
                Collapse.setExpanded(host, "prov:" + e.getKey(), !exp);
                if (exp) {
                    for (JSONObject q : e.getValue()) {
                        Collapse.setExpanded(host, accountKey(q), false);
                    }
                }
            }
            refresh(true);
        });
        row.addView(toggle);
        return ui.hScroll(row);
    }

    /**
     * 手动重拉一次账号与供应商目录。
     *
     * <p>Agent2API 没有「刷新模型表」这个独立动作：账号目录与可用模型都在
     * {@code /api/accounts} 里，重新请求一次就等于让它重新轮询上游。
     * 顺便清掉本页缓存的卡片，保证下一次进页面拿到的是新的。
     */
    private void refreshModels() {
        host.bg(() -> {
            A2aApi.Result r = A2aApi.accounts(host, A2aApi.READ_SLOW_MS);
            host.post(() -> {
                if (!r.ok()) {
                    toast("刷新失败：" + r.why());
                    return;
                }
                toast("已重新拉取账号目录");
                refresh(true);
            });
        });
    }

    /**
     * 弹出「全部模型」：列出网关当前对外提供的模型名。
     *
     * <p>数据来自 OpenAI 兼容的 {@code /v1/models}，也就是客户端真正能用到的那些。
     * Agent2API 在本机没配账号时这个列表是空的 —— 那就在弹层里直说。
     */
    private void showAllModels() {
        host.bg(() -> {
            A2aApi.Result r = A2aApi.models(host);
            final boolean ok = r.ok();
            final String why = ok ? null : r.why();
            final JSONArray items = ok ? NativeData.arr(r.data(), "data") : null;
            host.post(() -> {
                if (!ok) {
                    toast("读不到模型列表：" + why);
                    return;
                }
                showModelsDialog(items);
            });
        });
    }

    /** 把 {@code /v1/models} 的 data[] 摊成弹层列表。 */
    private void showModelsDialog(JSONArray items) {
        LinearLayout box = ui.column();
        int n = items == null ? 0 : items.length();
        if (n == 0) {
            box.addView(ui.text("网关还没有可用模型。先在网页面板里登录一个账号，模型才会出现。",
                    13f, M3.ON_SURFACE_VARIANT, false));
        } else {
            for (int i = 0; i < n; i++) {
                JSONObject m = NativeData.at(items, i);
                if (m == null) {
                    continue;
                }
                String id = NativeData.str(m, "id", "");
                if (id.isEmpty()) {
                    continue;
                }
                box.addView(ui.text(id, 13f, M3.ON_SURFACE, false));
            }
        }
        android.widget.ScrollView sc = new android.widget.ScrollView(host);
        sc.addView(box);
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(host)
                .setTitle("全部模型（" + n + "）")
                .setView(sc)
                .setPositiveButton("关闭", null)
                .setCancelable(true)
                .create();
        host.styleDialogPublic(dlg);
        dlg.show();
    }

    private void buildAllModelsSheet(JSONObject o) {
        android.app.Dialog dialog = new android.app.Dialog(host, R.style.Theme_Magpie_Sheet);
        LinearLayout root = ui.column();
        GradientDrawable bg = ui.round(ui.pageBg(), 28);
        bg.setCornerRadii(new float[]{
                ui.dp(28), ui.dp(28), ui.dp(28), ui.dp(28), 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(ui.dp(16), ui.dp(14), ui.dp(16),
                ui.dp(16) + MainActivity.barHeightOf(host, "navigation_bar_height"));

        TextView title = ui.text("全部模型", 21, M3.ON_SURFACE, true);
        title.setPadding(ui.dp(4), 0, 0, ui.dp(4));
        root.addView(title);

        TextView sub = ui.text("显示名 / provider id / 模型 id · 全收写法",
                12, M3.ON_SURFACE_VARIANT, false);
        sub.setPadding(ui.dp(4), 0, 0, ui.dp(10));
        root.addView(sub);

        ScrollView scroll = new ScrollView(host);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = ui.column();
        scroll.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        JSONArray providers = NativeData.arr(o, "providers");
        for (int i = 0; i < providers.length(); i++) {
            JSONObject p = NativeData.at(providers, i);
            if (p == null) {
                continue;
            }
            String pid = NativeData.str(p, "id", "");
            String pname = NativeData.str(p, "name", pid);
            JSONArray models = NativeData.arr(p, "models");
            list.addView(providerBlock(pid, pname, models));
        }

        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dialog.setContentView(root);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            int screenH = host.getResources().getDisplayMetrics().heightPixels;
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (int) (screenH * 0.9f));
        }
        dialog.show();
    }

    /** 一家供应商的模型块：标题行（显示名 + provider id + 全收写法）+ 模型行。 */
    private View providerBlock(String pid, String pname, JSONArray models) {
        LinearLayout card = ui.column();
        ui.glowCard(card, ui.glowStroke(ui.col(M3.SURFACE_CONTAINER), 16,
                ui.col(M3.OUTLINE_VARIANT), 1));
        int pad = ui.dp(12);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = ui.matchWrap(8);
        lp.leftMargin = ui.dp(2);
        lp.rightMargin = ui.dp(2);
        card.setLayoutParams(lp);

        LinearLayout head = ui.row();
        TextView t = ui.text(pname, 14.5f, M3.ON_SURFACE, true);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView wild = ui.mono(pid + "/*", 10.5f, M3.PRIMARY);
        wild.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    host.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("magpie", pid + "/*"));
            }
            toast("已复制 " + pid + "/*");
        });
        head.addView(wild);
        card.addView(head);

        TextView pidLine = ui.mono("provider id: " + pid, 10.5f, M3.ON_SURFACE_VARIANT);
        pidLine.setLayoutParams(ui.matchWrap(3));
        card.addView(pidLine);

        if (models.length() == 0) {
            TextView none = ui.text("（没有模型）", 11.5f, M3.ON_SURFACE_VARIANT, false);
            none.setLayoutParams(ui.matchWrap(6));
            card.addView(none);
            return card;
        }

        for (int i = 0; i < models.length(); i++) {
            JSONObject m = NativeData.at(models, i);
            if (m == null) {
                continue;
            }
            String mid = NativeData.str(m, "id", "?");
            String mname = NativeData.str(m, "name", "");
            if (mname.isEmpty()) {
                mname = mid;
            }
            card.addView(modelRow(pid, mname, mid, m));
        }
        return card;
    }

    /**
     * 一个模型行：上行 显示名 + 倍率 + 能力胶囊，下行 模型 id。
     * 长按复制完整引用 {@code pid/mid}。
     */
    private View modelRow(final String pid, String mname, final String mid, JSONObject m) {
        LinearLayout row = ui.column();
        row.setPadding(ui.dp(4), ui.dp(5), ui.dp(4), ui.dp(5));
        row.setBackground(ui.round(ui.col(M3.SURFACE_CONTAINER_HIGH), 10));
        LinearLayout.LayoutParams lp = ui.matchWrap(3);
        row.setLayoutParams(lp);

        LinearLayout top = ui.row();

        TextView mn = ui.text(mname, 12.5f, M3.ON_SURFACE, true);
        mn.setSingleLine(true);
        mn.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(mn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 倍率：rate 是「一个请求消耗套餐多少倍」；0 = 没给
        double rate = NativeData.dec(m, "rate");
        if (rate > 0) {
            TextView r = ui.mono(rateText(rate) + "×", 10.5f, M3.PRIMARY);
            LinearLayout.LayoutParams rlp = ui.wrap();
            rlp.leftMargin = ui.dp(6);
            top.addView(r, rlp);
        }

        // 能力胶囊：免费 / 视觉 / 推理 / 生图 / 生视频
        if (NativeData.flag(m, "free")) {
            top.addView(capPill("免费", M3.TERTIARY_CONTAINER, M3.ON_TERTIARY_CONTAINER));
        }
        if (NativeData.flag(m, "images")) {
            top.addView(capPill("视觉", M3.SECONDARY_CONTAINER, M3.ON_SECONDARY_CONTAINER));
        }
        JSONArray efforts = NativeData.arr(m, "efforts");
        if (efforts.length() > 0) {
            top.addView(capPill("推理", M3.PRIMARY_CONTAINER, M3.ON_PRIMARY_CONTAINER));
        }
        String kind = NativeData.str(m, "kind", "");
        if ("image".equalsIgnoreCase(kind)) {
            top.addView(capPill("生图", M3.ERROR_CONTAINER, M3.ON_ERROR_CONTAINER));
        } else if ("video".equalsIgnoreCase(kind)) {
            top.addView(capPill("生视频", M3.ERROR_CONTAINER, M3.ON_ERROR_CONTAINER));
        }

        row.addView(top);

        TextView mi = ui.mono(mid, 10.5f, M3.ON_SURFACE_VARIANT);
        mi.setSingleLine(true);
        mi.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mi.setLayoutParams(ui.matchWrap(2));
        row.addView(mi);

        row.setOnLongClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    host.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("magpie", pid + "/" + mid));
            }
            toast("已复制 " + pid + "/" + mid);
            return true;
        });
        return row;
    }

    private View capPill(String s, int bg, int fg) {
        TextView t = ui.text(s, 9.5f, fg, true);
        t.setBackground(ui.round(ui.col(bg), 999));
        int px = ui.dp(6), py = ui.dp(2);
        t.setPadding(px, py, px, py);
        LinearLayout.LayoutParams lp = ui.wrap();
        lp.leftMargin = ui.dp(4);
        t.setLayoutParams(lp);
        return t;
    }

    private String rateText(double rate) {
        if (rate >= 100) {
            return String.valueOf(Math.round(rate));
        }
        String s = String.format(java.util.Locale.US, "%.2f", rate);
        while (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private void toast(String s) {
        android.widget.Toast.makeText(host, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    private String accountKey(JSONObject q) {
        return "acct:" + NativeData.str(q, "provider", "") + "|"
                + NativeData.str(q, "user", "") + "|"
                + NativeData.str(q, "alias", "");
    }

    // ------------------------------------------------------------------
    // 一级：供应商
    // ------------------------------------------------------------------

    /** 按 Prefs 里保存的顺序重排；保存里没有的保持接口原序排在后面。 */
    private Map<String, List<JSONObject>> applyProviderOrder(
            Map<String, List<JSONObject>> in) {
        String saved = Prefs.providerOrder(host);
        if (saved == null || saved.trim().isEmpty()) {
            return in;
        }
        java.util.List<String> order = new java.util.ArrayList<>();
        for (String x : saved.split(",")) {
            String k = x.trim();
            if (!k.isEmpty()) {
                order.add(k);
            }
        }
        Map<String, List<JSONObject>> out = new LinkedHashMap<>();
        for (String pid : order) {
            List<JSONObject> l = in.get(pid);
            if (l != null) {
                out.put(pid, l);
            }
        }
        for (Map.Entry<String, List<JSONObject>> e : in.entrySet()) {
            if (!out.containsKey(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    /** 拖动排序手柄：竖排三条短线，28dp 方形触摸区。 */
    private View dragHandle(final String id) {
        LinearLayout h = new LinearLayout(host);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setGravity(Gravity.CENTER);
        for (int i = 0; i < 3; i++) {
            View line = new View(host);
            GradientDrawable g = new GradientDrawable();
            g.setColor(ui.col(M3.ON_SURFACE_VARIANT));
            g.setCornerRadius(ui.dp(1));
            line.setBackground(g);
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(ui.dp(13), ui.dp(2));
            if (i > 0) {
                lp.topMargin = ui.dp(3);
            }
            h.addView(line, lp);
        }
        h.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                v.setPressed(true);
                beginDrag(v, id);
            }
            return true;   // 消费：手柄不参与滚动，也不触发卡片折叠
        });
        return h;
    }

    private LinearLayout.LayoutParams handleLp() {
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(ui.dp(28), ui.dp(34));
        lp.leftMargin = ui.dp(4);
        lp.gravity = Gravity.CENTER_VERTICAL;
        return lp;
    }

    /** 真正开始拖动：给卡片挂上影子并提示，松手由 CardDragListener 存顺序。 */
    private void beginDrag(View v, String id) {
        draggingProvider = id;
        // 清掉按下态：拖动期间卡片不该一直保持灰色高亮
        v.setPressed(false);
        try {
            android.content.ClipData data =
                    android.content.ClipData.newPlainText("prov", id);
            View.DragShadowBuilder shadow = new View.DragShadowBuilder(v);
            v.startDragAndDrop(data, shadow, null, 0);
            host.toastPublic("拖动卡片到新位置，松手保存顺序");
        } catch (Throwable t) {
            draggingProvider = null;
        }
    }

    /** 拖动中被提起的那张卡片（provider id）。 */
    private String draggingProvider;

    /**
     * 长按供应商卡片 → 拖着换位置。
     *
     * <p>只交换「供应商卡片」彼此的位置，summary / 工具条 / 页脚不动：
     * 判断 child 的 tag 是不是 "prov:" 开头。松手后把当前顺序存进 Prefs，
     * 下次进页面（以及刷新）都按这个顺序画。
     */
    private final class CardDragListener implements View.OnDragListener {
        @Override
        public boolean onDrag(View v, android.view.DragEvent e) {
            switch (e.getAction()) {
                case android.view.DragEvent.ACTION_DRAG_STARTED:
                    return true;
                case android.view.DragEvent.ACTION_DRAG_LOCATION: {
                    if (draggingProvider == null) {
                        return true;
                    }
                    View hit = cardAt(e.getY());
                    if (hit == null) {
                        return true;
                    }
                    Object tag = hit.getTag();
                    String hitId = (tag instanceof String && ((String) tag).startsWith("prov:"))
                            ? ((String) tag).substring(5) : null;
                    if (hitId == null || hitId.equals(draggingProvider)) {
                        return true;
                    }
                    View mine = cardById(draggingProvider);
                    if (mine == null) {
                        return true;
                    }
                    swapViews(mine, hit);
                    return true;
                }
                case android.view.DragEvent.ACTION_DRAG_ENDED:
                    draggingProvider = null;
                    saveCurrentOrder();
                    return true;
                default:
                    return true;
            }
        }
    }

    /** 拖动位置 y 落在哪张供应商卡片上。 */
    private View cardAt(float y) {
        for (int i = 0; i < content.getChildCount(); i++) {
            View c = content.getChildAt(i);
            Object tag = c.getTag();
            if (!(tag instanceof String) || !((String) tag).startsWith("prov:")) {
                continue;
            }
            float top = c.getTop();
            float bottom = c.getBottom();
            if (y >= top && y <= bottom) {
                return c;
            }
        }
        return null;
    }

    private View cardById(String pid) {
        for (int i = 0; i < content.getChildCount(); i++) {
            View c = content.getChildAt(i);
            if (("prov:" + pid).equals(c.getTag())) {
                return c;
            }
        }
        return null;
    }

    /** 交换两个 view 在父容器里的位置（ViewGroup 没有现成的 swap）。 */
    private void swapViews(View a, View b) {
        int ia = content.indexOfChild(a);
        int ib = content.indexOfChild(b);
        if (ia < 0 || ib < 0 || ia == ib) {
            return;
        }
        content.removeViewAt(Math.max(ia, ib));
        content.removeViewAt(Math.min(ia, ib));
        int first = Math.min(ia, ib);
        content.addView(ia < ib ? b : a, first);
        content.addView(ia < ib ? a : b, first + 1);
    }

    /** 把当前卡片顺序写进 Prefs（只记 provider id）。 */
    private void saveCurrentOrder() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < content.getChildCount(); i++) {
            Object tag = content.getChildAt(i).getTag();
            if (tag instanceof String && ((String) tag).startsWith("prov:")) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(((String) tag).substring(5));
            }
        }
        if (sb.length() > 0) {
            Prefs.setProviderOrder(host, sb.toString());
        }
    }

    private View providerGroup(String providerId, List<JSONObject> list) {
        LinearLayout wrap = ui.column();
        // 供长按拖动识别（CardDragListener 只搬带这个 tag 的子 view）
        wrap.setTag("prov:" + providerId);
        String key = "prov:" + providerId;
        boolean expanded = Collapse.expanded(host, key, false);

        String name = NativeData.pretty(providerId);
        for (JSONObject q : list) {
            String n = NativeData.str(q, "name", "");
            if (!n.isEmpty()) {
                name = n;
                break;
            }
        }

        // ---- 供应商标题卡（一级卡片：标题行 + 底部总使用进度条）----
        // 外层用 column：进度条要贴在卡片底部（和概览页「账号额度」一致），
        // 标题行本身仍是横向 row，结构不变，折叠/点击都挂在 header 上。
        LinearLayout header = ui.column();
        GradientDrawable hbg = ui.card(22);
        ui.clickable(header, hbg);
        if (ui.style.elevationDp > 0) {
            header.setElevation(ui.dp(ui.style.elevationDp));
        } else {
            header.setElevation(0);
        }
        LinearLayout headerRow = ui.row();
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(ui.dp(14), ui.dp(13), ui.dp(12), ui.dp(13));
        header.addView(headerRow, ui.matchWrap(0));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(ui.dp(INDENT_L1), ui.dp(5), ui.dp(INDENT_L1), ui.dp(3));
        header.setLayoutParams(hlp);

        TextView arrow = ui.text("", 13, M3.ON_SURFACE_VARIANT, false);
        arrow.setGravity(Gravity.CENTER);
        headerRow.addView(arrow, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));

        // 供应商图标：magpie 那套 logo（打包成 PNG），没有就画首字母圆底
        headerRow.addView(providerIcon(providerId, list, 34), iconLp(34, 6, 0));

        LinearLayout titleBox = ui.column();
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(10);
        headerRow.addView(titleBox, tlp);

        TextView title = ui.text(name, 15, M3.ON_SURFACE, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleBox.addView(title);

        // 这一家合计**不放在标题列里**：标题列被签到胶囊和拖动手柄挤窄，
        // 单行 + ellipsize 会把「2 个账号 · 总积分 2046.51 / 9995 积分」
        // 截成「2 个账号 · 总积分 2046.…」。改成下面独占一整行的 quotaLine。

        if (offProviders.containsKey(providerId)) {
            LinearLayout.LayoutParams olp = ui.wrap();
            olp.rightMargin = ui.dp(4);
            headerRow.addView(ui.pill("已关闭", M3.ERROR_CONTAINER, M3.ON_ERROR_CONTAINER), olp);
        }

        // 签到按钮：这家有可签账号时出现。今天未签=主色「签到」，已签=灰「已签到」。
        // 点了立即调上游手动签到，完成（含结果提示）后刷新本页。
        addCheckinButton(headerRow, providerId, list);

        // ---- 二级：账号列表（缩进，一眼能看出是这家的子项）----
        LinearLayout body = ui.column();
        for (final JSONObject q : list) {
            addSafe(body, "accounts-row " + accountKey(q), () -> accountRow(q));
        }

        Collapse.wire(host, header, new Collapse.Unit(arrow, body, null, expanded), key);

        // 拖动手柄（右侧 ≡）：只有按住它才能拖动卡片排序。
        //
        // 为什么不做「长按卡片 2 秒」：ScrollView 会在判定滚动后抢走事件，
        // 子 View 再也收不到 MOVE/UP。于是「手指按住卡片下滑、但列表已经到顶
        // 滚不动」这种情形无法和「真要长按」区分——scrollY 不变、isPressed
        // 还是 true，2 秒后照样误触发。手柄是一个独立的 28dp 触摸区，
        // 滑动列表时手指不会落在它上面，从根上消除误触。
        final String dragId = providerId;
        headerRow.addView(dragHandle(dragId), handleLp());

        // 总使用进度条：**条走剩余**（剩余越多越满），颜色按剩余分四档，
        // 耗尽时缩成一个红点。和概览页「账号额度」卡同一个 ui.quotaBar(remaining)。
        // 这家合计独占一行（可换行到两行），用标题下方的空白，不再被挤掉
        LinearLayout quotaBox = ui.column();
        LinearLayout.LayoutParams qlp = ui.matchWrap(0);
        qlp.leftMargin = ui.dp(14);
        qlp.rightMargin = ui.dp(14);
        quotaBox.setLayoutParams(qlp);
        TextView total = ui.text(QuotaAgg.totalLine(list), 11.5f,
                M3.ON_SURFACE_VARIANT, false);
        total.setMaxLines(2);
        total.setLineSpacing(ui.dp(1), 1f);
        total.setEllipsize(android.text.TextUtils.TruncateAt.END);
        quotaBox.addView(total);
        header.addView(quotaBox);

        // 用 headlineLeft（剩余百分比）：无上限的供应商（只有「余额 400 积分」
        // 这种）返回 -1，这时不画条——画满条会让人误以为额度充足。
        double leftPct = QuotaAgg.headlineLeft(list);
        if (leftPct >= 0) {
            LinearLayout barBox = ui.column();
            LinearLayout.LayoutParams blp = ui.matchWrap(0);
            blp.leftMargin = ui.dp(14);
            blp.rightMargin = ui.dp(14);
            blp.bottomMargin = ui.dp(11);
            barBox.setLayoutParams(blp);
            barBox.addView(ui.quotaBar(leftPct));
            header.addView(barBox);
        }

        wrap.addView(header);
        wrap.addView(body);
        return wrap;
    }

    /**
     * 供应商卡右侧的签到按钮。
     *
     * <p>判定链：没读到签到状态 / 这家没有可签账号（checkinAccounts 无记录）→
     * 不出现；今天已签（outcome claimed/done 且 day=北京时间今天）→ 灰胶囊
     * 「已签到」；否则主色胶囊「签到」，点了即调 POST /api/usage/&lt;vendor&gt;-checkin
     * （插件型 /api/usage/plugin-checkin）。结果 toast：成功带签到结果条数，
     * 失败带原因（captcha/own-app 这些特殊情况上游在 msg 里说）。
     */
    private void addCheckinButton(LinearLayout header, String providerId,
                                  List<JSONObject> list) {
        if (checkinState == null) {
            return;
        }
        // 签到状态的正主：/api/usage/quotas 每个账号的 checkin 字段
        // （网页供应商详情里那句「今日已签到 +100，连续 28 天」就是它）。
        // /api/state 的 workbuddyCheckins 之类的数组内核根本不下发，
        // 落盘 plugin-checkin.json 只作兜底。
        String today = Checkins.todayBeijing();
        int total = 0;
        int doneCount = 0;
        int notApplicable = 0;
        boolean anyRecord = false;
        if (list != null) {
            for (JSONObject q : list) {
                if (q == null) {
                    continue;
                }
                JSONObject c = q.optJSONObject("checkin");
                if (c == null) {
                    continue;
                }
                anyRecord = true;
                total++;
                String day = NativeData.str(c, "day", "");
                String outcome = NativeData.str(c, "outcome", "");
                // 不可签的状态：这些不是「今天还没签」，而是这家根本没有可签的活动。
                // 例：ZCode 的 outcome=inactive + msg「no ZCode gift plan to claim」。
                if (isNotCheckinable(outcome)) {
                    notApplicable++;
                    continue;
                }
                // 已签判定：day 是今天 且 outcome 不是 failed。
                // **不看 again** —— again 只说「上游口径不确定、稍后再问」，
                // 不代表没签。Loomy 就是 outcome=done + again=true + msg
                //「每日赠送积分已刷新」，按旧逻辑会被判成未签。
                if (today.equals(day) && !"failed".equals(outcome)) {
                    doneCount++;
                }
            }
        }
        // 这家到底有没有签到能力：以 quotas 里的 checkinBy / checkinKey 为准。
        // WorkBuddy AI 这类供应商虽然 vendorOf 归到 workbuddy，但它自己没有
        // 签到插件，不该显示签到按钮（否则会继承 workbuddy 的记录误报已签）。
        boolean capable = false;
        if (list != null) {
            for (JSONObject q : list) {
                if (q == null) {
                    continue;
                }
                if (!NativeData.str(q, "checkinBy", "").isEmpty()
                        || !NativeData.str(q, "checkinKey", "").isEmpty()) {
                    capable = true;
                    break;
                }
            }
        }
        if (!capable) {
            return;
        }
        // 有记录但全部是「不可签」（inactive/ineligible/captcha/own-app）→ 不显示按钮，
        // 点了也不会成功，显示个可点的「签到」只会误导。
        if (anyRecord && notApplicable >= total) {
            return;
        }
        String status;
        if (anyRecord) {
            status = doneCount > 0 ? "done" : "due";
        } else {
            status = Checkins.diskStatus(diskCheckinRecs, providerId);
            if (status == null) {
                status = Checkins.statusOf(checkinState, providerId);
            }
        }
        if ("none".equals(status)) {
            return;
        }
        final int fTotal = total;
        final int fDone = doneCount;
        if (checkinBusy.contains(providerId)) {
            TextView busy = ui.pill("签到中…", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE_VARIANT);
            LinearLayout.LayoutParams blp = ui.wrap();
            blp.rightMargin = ui.dp(4);
            header.addView(busy, blp);
            return;
        }
        if ("done".equals(status)) {
            // 已签到：灰胶囊 + 绿点
            String doneLabel = (fTotal > 0 && fDone > 0 && fDone < fTotal)
                    ? ("已签 " + fDone + "/" + fTotal) : "已签到";
            TextView done = ui.pillColor(doneLabel,
                    Pastel.fill(host, Pastel.MINT, 0x1E), Pastel.fg(host, Pastel.MINT));
            done.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable dotOk = new GradientDrawable();
            dotOk.setShape(GradientDrawable.OVAL);
            dotOk.setColor(ui.col(M3.TERTIARY));
            // 文字前塞一个绿点：用 span 不方便，直接在胶囊左侧放点视图
            LinearLayout doneRow = new LinearLayout(host);
            doneRow.setGravity(Gravity.CENTER_VERTICAL);
            android.view.View dv = new android.view.View(host);
            dv.setBackground(dotOk);
            dv.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(6), ui.dp(6)));
            LinearLayout.LayoutParams dvlp = (LinearLayout.LayoutParams) dv.getLayoutParams();
            dvlp.rightMargin = ui.dp(5);
            doneRow.addView(dv);
            doneRow.addView(done);
            LinearLayout.LayoutParams dlp = ui.wrap();
            dlp.rightMargin = ui.dp(4);
            header.addView(doneRow, dlp);
            return;
        }
        // 签到＝待完成的动作，用薄荷绿（和「更新/安装」同一语义），
        // 不再用主色蓝——现在全站是粉彩体系，一块蓝色很突兀。
        TextView btn = ui.pillColor("签到",
                Pastel.fill(host, Pastel.MINT, 0x4A), Pastel.fg(host, Pastel.MINT));
        LinearLayout.LayoutParams lp = ui.wrap();
        lp.rightMargin = ui.dp(4);
        btn.setOnClickListener(v -> {
            if (checkinBusy.contains(providerId)) {
                return;
            }
            checkinBusy.add(providerId);
            host.toastPublic("正在签到 " + providerId + " …");
            host.bg(() -> {
                JSONObject[] out = {checkinState};
                String err = Checkins.checkinNow(host, providerId, out);
                host.post(() -> {
                    checkinBusy.remove(providerId);
                    if (err != null) {
                        host.toastPublic("签到失败：" + err);
                    } else {
                        checkinState = out[0];
                        host.toastPublic("签到完成");
                        refresh(true);
                    }
                });
            });
        });
        header.addView(btn, lp);
    }

    /** 图标在标题行里的布局参数。 */
    private LinearLayout.LayoutParams iconLp(int sizeDp, int leftDp, int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp));
        lp.leftMargin = ui.dp(leftDp);
        lp.rightMargin = ui.dp(rightDp);
        return lp;
    }

    /**
     * 一个供应商的 logo：优先用打包的 PNG，没有就画首字母圆底。
     *
     * <p>图标名来自 providers 的 {@code icon} 字段（{@code workbuddy-color} 这种），
     * 映射表和 PNG 都在 {@link ProviderIcons} 里。
     */
    private View providerIcon(String providerId, List<JSONObject> list, int sizeDp) {
        String icon = "";
        String preset = "";
        for (JSONObject q : list) {
            String i = NativeData.str(q, "icon", "");
            if (!i.isEmpty()) {
                icon = i;
                break;
            }
        }
        // 额度卡里没有 preset，靠 provider id 命中映射表就够
        int res = ProviderIcons.of(host, icon, providerId, preset);
        if (res != 0) {
            ImageView iv = new ImageView(host);
            iv.setImageResource(res);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            return iv;
        }
        String name = NativeData.pretty(providerId);
        for (JSONObject q : list) {
            String n = NativeData.str(q, "name", "");
            if (!n.isEmpty()) {
                name = n;
                break;
            }
        }
        TextView t = ui.text(ProviderIcons.initial(name), sizeDp * 0.42f,
                M3.ON_PRIMARY_CONTAINER, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(ui.round(ui.col(M3.PRIMARY_CONTAINER), sizeDp / 2f));
        return t;
    }

    // ------------------------------------------------------------------
    // 二级：账号
    // ------------------------------------------------------------------

    /**
     * 一个账号一行（缩进 + 更瘦的卡片）。
     *
     * <p>收起时两行：账号名 + 关键数字；展开后在里面摆额度窗口、重置倒计时。
     */
    private View accountRow(JSONObject q) {
        String key = accountKey(q);
        boolean expanded = Collapse.expanded(host, key, false);

        LinearLayout card = ui.column();
        // 二级卡片：左边缩进更多，右边留短一点，视觉上是「台阶」
        // 二级卡只靠底色比一级深一档 + 缩进区分层级。
        // 再加发光描边和 6dp 阴影，会和外层一级卡的阴影叠一起糊成一片。
        GradientDrawable bg = ui.roundStroke(ui.col(M3.SURFACE_CONTAINER), 14f,
                ui.col(M3.OUTLINE_VARIANT), 1f);
        card.setBackground(bg);
        card.setElevation(0);
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(10), ui.dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(ui.dp(INDENT_L2), ui.dp(2), ui.dp(INDENT_L1), ui.dp(2));
        card.setLayoutParams(clp);

        String providerId = NativeData.str(q, "provider", "");
        String user = NativeData.str(q, "user", "");
        String alias = NativeData.str(q, "alias", "");
        String seat = NativeData.str(q, "seat", "");
        String kind = NativeData.str(q, "kind", "");
        String title = !alias.isEmpty() ? alias : !user.isEmpty() ? user
                : !seat.isEmpty() ? seat : NativeData.pretty(providerId);
        boolean providerOff = offProviders.containsKey(providerId);

        // 关闭的账号整体置灰：卡片降不透明度，名字用次要色
        if (providerOff || !accountIsOn(q)) {
            card.setAlpha(0.45f);
        }

        // ---- 标题行：箭头 + 名字 + 摘要 + 刷新 ----
        LinearLayout head = ui.row();

        TextView arrow = ui.text("", 11, M3.ON_SURFACE_VARIANT, false);
        arrow.setGravity(Gravity.CENTER);
        head.addView(arrow, new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));

        LinearLayout titleBox = ui.column();
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(2);
        head.addView(titleBox, tlp);

        TextView name = ui.text(title, 14f,
                providerOff ? M3.ON_SURFACE_VARIANT : M3.ON_SURFACE, true);
        name.setSingleLine(true);
        // END 比 MIDDLE 好读：中间省略后只剩首尾几个字，认不出是谁
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleBox.addView(name);

        TextView teaser = ui.text(cardTeaser(q), 11, M3.ON_SURFACE_VARIANT, false);
        teaser.setSingleLine(true);
        teaser.setEllipsize(android.text.TextUtils.TruncateAt.END);
        teaser.setLayoutParams(ui.matchWrap(2));
        titleBox.addView(teaser);

        // 收起态只留「停用/启用」一个胶囊 —— 它是唯一改变系统状态的操作。
        // kind 标签和「刷新」都下沉到明细里，一行六件在窄屏上必然挤压。
        boolean on = accountIsOn(q);
        TextView toggle = ui.pill(on ? "停用" : "启用",
                on ? M3.ERROR_CONTAINER : M3.TERTIARY_CONTAINER,
                on ? M3.ON_ERROR_CONTAINER : M3.ON_TERTIARY_CONTAINER);
        toggle.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
        LinearLayout.LayoutParams glp = ui.wrap();
        glp.leftMargin = ui.dp(6);
        toggle.setOnClickListener(v -> toggleAccount(providerId, user, q, toggle));
        head.addView(toggle, glp);
        card.addView(head);

        // ---- 展开的明细：顶部先放 kind 标签 + 刷新额度 ----
        LinearLayout detail = ui.column();
        detail.addView(detailActionBar(providerId, user, q, kind));
        buildDetail(q, detail);

        Collapse.wire(host, head, new Collapse.Unit(arrow, detail, teaser, expanded), key);
        card.addView(detail);
        return card;
    }

    /**
     * 展开后明细顶部的一条操作行：kind 标签在左，刷新额度在右。
     *
     * <p>为什么把「刷新」挪进来：收起态一屏能看到十几家供应商，多一颗胶囊
     * 就多一次视觉干扰；而刷新是深度操作，用户展开了才想刷。
     */
    private View detailActionBar(String providerId, String user, JSONObject q, String kind) {
        LinearLayout bar = ui.row();
        bar.setPadding(0, ui.dp(10), 0, ui.dp(2));

        if (kind != null && !kind.isEmpty()) {
            TextView k = ui.pill(kindName(kind), kindBg(kind), kindFg(kind));
            k.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(10f));
            k.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
            bar.addView(k);
        }

        bar.addView(new View(host), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));

        TextView refresh = ui.pill("刷新额度", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        refresh.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(10f));
        refresh.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
        refresh.setOnClickListener(v -> refreshOne(providerId, user, refresh));
        bar.addView(refresh);
        return bar;
    }

    /** 收起时那一行：余额优先，没有余额就报最紧的额度窗口。 */
    private String cardTeaser(JSONObject q) {
        String err = NativeData.str(q, "error", "");
        if (!err.isEmpty()) {
            return "读不到：" + (err.length() > 34 ? err.substring(0, 34) + "…" : err);
        }
        String balance = NativeData.str(q, "balance", "");
        QuotaAgg.Money money = QuotaAgg.parseBalance(balance);
        StringBuilder sb = new StringBuilder();
        if (money.ok) {
            sb.append(balance);
        }
        JSONArray windows = NativeData.arr(q, "windows");
        double worst = 101;
        String worstName = "";
        for (int i = 0; i < windows.length(); i++) {
            JSONObject w = NativeData.at(windows, i);
            if (w == null || NativeData.flag(w, "unlimited")) {
                continue;
            }
            double left = 100 - Math.max(0, Math.min(100, NativeData.dec(w, "used")));
            if (left < worst) {
                worst = left;
                worstName = Zh.of(NativeData.str(w, "name", ""));
            }
        }
        if (worst <= 100) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            if (!worstName.isEmpty()) {
                sb.append(worstName).append(' ');
            }
            sb.append(NativeData.percent(worst)).append(" 剩余");
        }
        // 已用/总额：额度窗口给了 amount/limit 就直接展示
        String usedTotal = usedTotalLine(windows);
        if (!usedTotal.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append("已用 ").append(usedTotal);
        }
        if (sb.length() == 0) {
            String plan = Zh.of(NativeData.str(q, "plan", ""));
            sb.append(plan.isEmpty() ? "点开看详情" : plan);
        }
        // 额度/已用行末尾追加今日缓存命中率（有数据才显示，绝不显示 0% 误导）
        double cacheHit = cacheHitFor(q);
        if (cacheHit >= 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append("缓存 ").append(NativeData.percent(cacheHit));
        }
        return sb.toString();
    }

    /** 按 provider+账号 查今日缓存命中率；没映射返回 -1（调用方不显示）。 */
    private double cacheHitFor(JSONObject q) {
        java.util.Map<String, Double> m = cacheHitMap;
        if (m == null || m.isEmpty()) {
            return -1;
        }
        String prov = NativeData.str(q, "provider", "");
        String[] cands = {NativeData.str(q, "user", ""), NativeData.str(q, "alias", ""),
                NativeData.str(q, "seat", ""), NativeData.str(q, "name", "")};
        for (String c : cands) {
            if (c == null || c.isEmpty()) {
                continue;
            }
            Double v = m.get(prov + "|" + c);
            if (v != null) {
                return v;
            }
        }
        return -1;
    }

    /** 已用/总额：取第一个给 amount/limit 的额度窗口，拼 "x / y 单位"。 */
    private String usedTotalLine(JSONArray windows) {
        for (int i = 0; i < windows.length(); i++) {
            JSONObject w = NativeData.at(windows, i);
            if (w == null || NativeData.flag(w, "unlimited")) {
                continue;
            }
            double amount = NativeData.dec(w, "amount");
            double limit = NativeData.dec(w, "limit");
            if (limit <= 0) {
                continue;
            }
            String unit = Zh.of(NativeData.str(w, "unit", ""));
            boolean showUnit = !unit.isEmpty();
            return shortCount(Math.max(0, amount)) + " / " + shortCount(limit)
                    + (showUnit ? " " + unit : "");
        }
        return "";
    }

    private void buildDetail(JSONObject q, LinearLayout body) {
        body.setPadding(ui.dp(22), ui.dp(8), 0, 0);

        // 副标题：套餐名 / 到期 / 来自
        StringBuilder sub = new StringBuilder();
        String plan = Zh.of(NativeData.str(q, "plan", ""));
        if (!plan.isEmpty()) {
            sub.append(plan);
        }
        String until = NativeData.str(q, "until", "");
        if (!until.isEmpty()) {
            if (sub.length() > 0) {
                sub.append(" · ");
            }
            sub.append("到期 ").append(NativeData.stamp(until));
        }
        String from = NativeData.str(q, "from", "");
        if (!from.isEmpty()) {
            if (sub.length() > 0) {
                sub.append(" · ");
            }
            sub.append("来自 ").append(from);
        }
        String shared = NativeData.str(q, "sharedBalance", "");
        if (!shared.isEmpty()) {
            if (sub.length() > 0) {
                sub.append(" · ");
            }
            sub.append("共享余额 ").append(shared);
        }
        if (sub.length() > 0) {
            TextView s = ui.text(sub.toString(), 10.5f, M3.ON_SURFACE_VARIANT, false);
            s.setLayoutParams(ui.matchWrap(4));
            s.setLineSpacing(ui.dp(1), 1f);
            body.addView(s);
        }

        String err = NativeData.str(q, "error", "");
        if (!err.isEmpty()) {
            TextView e = ui.text(err, 11.5f, M3.ERROR, false);
            e.setLayoutParams(ui.matchWrap(8));
            e.setLineSpacing(ui.dp(2), 1f);
            body.addView(e);
            if (NativeData.flag(q, "readDeferred")) {
                TextView d = ui.text("这次没有去请求供应商，用的是上次读到的值。",
                        10.5f, M3.ON_SURFACE_VARIANT, false);
                d.setLayoutParams(ui.matchWrap(4));
                body.addView(d);
            }
            body.addView(readAtLine(q));
            return;
        }

        JSONArray windows = NativeData.arr(q, "windows");

        // 额度区的小标题：先说清下面每行那两个数字是什么。
        // 用户要的是「余额 / 总额度」，所以把余额和总量先摆一行，
        // 下面的窗口行再写「剩余 / 总额度」。
        String balance = NativeData.str(q, "balance", "");
        double totalLimit = 0;
        String totalUnit = "";
        for (int i = 0; i < windows.length(); i++) {
            JSONObject w = NativeData.at(windows, i);
            if (w == null || NativeData.flag(w, "unlimited") || NativeData.flag(w, "text")) {
                continue;
            }
            double lim = NativeData.dec(w, "limit");
            if (lim > 0) {
                totalLimit += lim;
                if (totalUnit.isEmpty()) {
                    totalUnit = Zh.of(NativeData.str(w, "unit", ""));
                }
            }
        }
        if (!balance.isEmpty() || totalLimit > 0) {
            // 有些供应商（WorkBuddy 这类）根本不报 balance，只有额度窗口。
            // 以前写成「余额 / 总额度　— / 10550 积分」，那个破折号看着像读失败；
            // 没有余额就只写总额度。
            StringBuilder cap = new StringBuilder();
            if (!balance.isEmpty()) {
                cap.append("余额 / 总额度　").append(balance);
                if (totalLimit > 0) {
                    cap.append(" / ").append(shortCount(totalLimit));
                    if (!totalUnit.isEmpty()) {
                        cap.append(' ').append(totalUnit);
                    }
                }
            } else {
                cap.append("总额度　").append(shortCount(totalLimit));
                if (!totalUnit.isEmpty()) {
                    cap.append(' ').append(totalUnit);
                }
            }
            TextView t = ui.text(cap.toString(), 10.5f, M3.ON_SURFACE_VARIANT, false);
            t.setLayoutParams(ui.matchWrap(6));
            body.addView(t);
        }

        for (int i = 0; i < windows.length(); i++) {
            JSONObject win = NativeData.at(windows, i);
            if (win == null) {
                continue;
            }
            body.addView(windowRow(win, i == 0));
        }

        if (windows.length() == 0) {
            TextView t = ui.text("这个账号没有可读的额度窗口（可能只是登录态，也可能是"
                    + "供应商暂时不给数据）。", 11, M3.ON_SURFACE_VARIANT, false);
            t.setLayoutParams(ui.matchWrap(8));
            t.setLineSpacing(ui.dp(2), 1f);
            body.addView(t);
        }

        // Codex 的重置次数：resets.count 是还剩几次，until 是它们什么时候作废
        JSONObject resets = NativeData.obj(q, "resets");
        if (resets != null) {
            int left = NativeData.num(resets, "count");
            if (left > 0) {
                String untilR = NativeData.str(resets, "until", "");
                String line = "还有 " + left + " 次手动重置可用";
                String u2 = NativeData.until(untilR);
                if (!u2.isEmpty()) {
                    line += "（" + u2 + "过期）";
                }
                TextView t = ui.text(line, 10.5f, M3.ON_TERTIARY_CONTAINER, false);
                t.setBackground(ui.round(ui.col(M3.TERTIARY_CONTAINER), 10));
                int p = ui.dp(8);
                t.setPadding(p, p / 2, p, p / 2);
                t.setLayoutParams(ui.matchWrap(8));
                body.addView(t);
            }
        }

        body.addView(readAtLine(q));
    }

    // ------------------------------------------------------------------
    // 账号启停
    // ------------------------------------------------------------------

    /**
     * 这个账号现在是开着的吗。
     *
     * <p>magpie 的额度卡本身不带「开/关」字段，状态在 {@code /api/providers}
     * 里：订阅账号是 {@code account.logins[].on}，key 是 {@code keyList[].on}。
     * 这两处都没读到（比如 providers 读失败）就当作开着 —— 宁可让用户点一下
     * 「停用」，也不要凭空把账号标成关闭。
     */
    private boolean accountIsOn(JSONObject q) {
        String provider = NativeData.str(q, "provider", "");
        String user = NativeData.str(q, "user", "");
        for (Map.Entry<String, Boolean> e : onState.entrySet()) {
            if (e.getKey().equals(provider + "|" + user)) {
                return e.getValue();
            }
        }
        // key 型：user 是掩码过的 key（sk-1…6199），按 provider 找同名的
        for (Map.Entry<String, Boolean> e : onState.entrySet()) {
            if (e.getKey().equals(provider + "|key|" + user)) {
                return e.getValue();
            }
        }
        return true;
    }

    /** provider|user → 开关状态，从 /api/providers 读回来。 */
    private final Map<String, Boolean> onState = new LinkedHashMap<>();

    /**
     * 打开 / 关掉一个账号。
     *
     * <p><b>为什么不在原生页直接改</b>：Agent2API 没有对外的账号启停 HTTP 接口
     * （{@code /api/accounts/*} 下没有 on/off/toggle，实测都是 404），它只在
     * 网页面板里通过内部 RPC 做这件事。所以这里不硬造请求，直接把面板拉起来，
     * 让用户在那边点 —— 比假装成功再报错干净。
     */
    private void toggleAccount(final String provider, final String user,
                               JSONObject card, final TextView button) {
        button.setEnabled(true);
        toast("启停账号在网页面板里操作，正在打开…");
        host.openWebView("providers");
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 在一份 {@code /api/providers} 响应里认出这张额度卡对应哪个账号。
     *
     * <p>返回 {@code [类型, ref]}：类型是 {@code login}（订阅账号，传 agent+user）
     * 或 {@code key}（API key，传 id+ref），ref 是 key 的指纹 id；认不出来就是
     * {@code ["", ""]}。
     *
     * <p>为什么不能只按 {@code masked} 匹配：key 型额度卡的 {@code user} 字段
     * 在 magpie 里取的是 {@code KeyName}（用户自己起的名，如「国模」「福利」），
     * 没有名字才是 {@code Mask(key)}。只认 masked 的话，带名字的 key 永远找不到，
     * 表现就是点了「停用」弹「这个账号没在供应商列表里找到」。
     */
    private static String[] resolveRef(JSONObject o, String provider, String user) {
        JSONArray arr = NativeData.arr(o, "providers");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = NativeData.at(arr, i);
            if (p == null || !provider.equals(NativeData.str(p, "id", ""))) {
                continue;
            }
            // 1) 订阅账号：account.logins[].user
            JSONObject acct = NativeData.obj(p, "account");
            if (acct != null) {
                JSONArray logins = NativeData.arr(acct, "logins");
                for (int j = 0; j < logins.length(); j++) {
                    JSONObject l = NativeData.at(logins, j);
                    if (l != null && user.equals(NativeData.str(l, "user", ""))) {
                        return new String[]{"login", ""};
                    }
                }
            }
            // 2) key：先按 name / masked 精确匹配
            JSONArray keys = NativeData.arr(p, "keyList");
            for (int j = 0; j < keys.length(); j++) {
                JSONObject k = NativeData.at(keys, j);
                if (k == null) {
                    continue;
                }
                String masked = NativeData.str(k, "masked", "");
                String kName = NativeData.str(k, "name", "");
                if (user.equals(masked) || user.equals(kName)) {
                    return new String[]{"key", NativeData.str(k, "id", "")};
                }
            }
            // 3) 兜底：比末尾四位（掩码是「前4…后4」，名字可能被别名/seat 覆盖）
            if (user.length() >= 4) {
                String tail = user.substring(user.length() - 4);
                for (int j = 0; j < keys.length(); j++) {
                    JSONObject k = NativeData.at(keys, j);
                    if (k == null) {
                        continue;
                    }
                    String masked = NativeData.str(k, "masked", "");
                    if (masked.length() >= 4 && masked.endsWith(tail)) {
                        return new String[]{"key", NativeData.str(k, "id", "")};
                    }
                }
            }
            // 4) 只有一个 key 的供应商：卡片没名字时直接认它
            if (keys.length() == 1) {
                JSONObject k = NativeData.at(keys, 0);
                String id = k == null ? "" : NativeData.str(k, "id", "");
                if (!id.isEmpty()) {
                    return new String[]{"key", id};
                }
            }
            break;
        }
        return new String[]{"", ""};
    }

    /** 一个额度窗口：名字 + 剩余条 + 重置倒计时。 */
    private View windowRow(JSONObject win, boolean first) {
        LinearLayout box = ui.column();
        box.setLayoutParams(ui.matchWrap(first ? 8 : 10));

        String name = Zh.of(NativeData.str(win, "name", "额度"));
        boolean unlimited = NativeData.flag(win, "unlimited");
        boolean textOnly = NativeData.flag(win, "text");
        String display = NativeData.str(win, "display", "");
        double used = NativeData.dec(win, "used");
        // remaining 字段多数卡片不填，真正的口径是 used 百分比
        double remaining = 100 - Math.max(0, Math.min(100, used));
        String reset = NativeData.str(win, "resetsAt", "");
        String runsOut = NativeData.str(win, "runsOutAt", "");
        double amount = NativeData.dec(win, "amount");
        double limit = NativeData.dec(win, "limit");
        String unit = Zh.of(NativeData.str(win, "unit", ""));

        LinearLayout head = ui.row();
        head.addView(ui.text(name, 12, M3.ON_SURFACE, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String right;
        int color;
        if (unlimited) {
            right = "无限";
            color = ui.col(M3.TERTIARY);
        } else if (textOnly && !display.isEmpty()) {
            right = display;
            color = ui.col(M3.ON_SURFACE);
        } else if (limit > 0) {
            // 写「剩余 / 总额度」：用户要看的是还剩多少，不是已经花了多少。
            // 单位在窗口名里已经写过了（"积分" 配 "积分"）就别再挂一遍。
            boolean showUnit = !unit.isEmpty() && !name.contains(unit);
            right = shortCount(Math.max(0, limit - amount)) + " / " + shortCount(limit)
                    + (showUnit ? " " + unit : "");
            color = ui.quotaColor(remaining);
        } else {
            right = NativeData.percent(remaining) + " 剩余";
            color = ui.quotaColor(remaining);
        }
        TextView rightView = ui.textColor(right, 11.5f, color, true);
        rightView.setSingleLine(true);
        rightView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(rightView);
        box.addView(head);

        if (!unlimited) {
            // 条走剩余：剩余越多越满，0 时缩成红点
            double usedPct = limit > 0
                    ? Math.max(0, Math.min(100, amount * 100.0 / limit))
                    : Math.max(0, Math.min(100, used));
            box.addView(ui.quotaBar(remaining));
        }

        StringBuilder sub = new StringBuilder();
        String u = NativeData.until(reset);
        if (!u.isEmpty()) {
            sub.append(u).append("重置");
        }
        if (!runsOut.isEmpty()) {
            String ru = NativeData.until(runsOut);
            if (!ru.isEmpty()) {
                if (sub.length() > 0) {
                    sub.append(" · ");
                }
                sub.append("额度 ").append(ru).append("过期");
            }
        }
        if (sub.length() > 0) {
            TextView s = ui.text(sub.toString(), 10, M3.ON_SURFACE_VARIANT, false);
            s.setLayoutParams(ui.matchWrap(4));
            box.addView(s);
        }
        return box;
    }

    /** 大数缩写：200000000 → 200M（窄卡里必须缩，否则数字把标题顶没）。 */
    private String shortCount(double v) {
        long n = Math.round(v);
        if (n < 100_000) {
            if (v == Math.rint(v)) {
                return String.valueOf((long) v);
            }
            String s = String.format(java.util.Locale.US, "%.2f", v);
            while (s.endsWith("0")) {
                s = s.substring(0, s.length() - 1);
            }
            if (s.endsWith(".")) {
                s = s.substring(0, s.length() - 1);
            }
            return s;
        }
        return NativeData.tokens(n);
    }

    private View readAtLine(JSONObject q) {
        String readAt = NativeData.str(q, "readAt", "");
        String asOf = NativeData.str(q, "asOf", "");
        StringBuilder sb = new StringBuilder();
        boolean last = NativeData.flag(q, "last");
        if (!readAt.isEmpty()) {
            sb.append("读取于 ").append(NativeData.stamp(readAt));
        } else if (!asOf.isEmpty()) {
            sb.append("缓存于 ").append(NativeData.stamp(asOf));
        }
        if (sb.length() == 0) {
            sb.append("供应商没有给出读取时间");
        }
        if (last) {
            sb.append(" · 最近一次被调用");
        }
        TextView t = ui.text(sb.toString(), 10, M3.ON_SURFACE_VARIANT, false);
        t.setLayoutParams(ui.matchWrap(8));
        return t;
    }

    // ------------------------------------------------------------------
    // 操作：刷新单个账号
    // ------------------------------------------------------------------

    private void refreshOne(String provider, String user, TextView button) {
        // Agent2API 的额度/用量要登录态（/api/accounts/usage 常为空），
        // 这里退化成「重新拉一遍账号目录」——能拿到的字段会跟着更新。
        button.setText("刷新中…");
        button.setEnabled(false);
        host.bg(() -> {
            A2aApi.Result r = A2aApi.accounts(host, A2aApi.READ_SLOW_MS);
            host.post(() -> {
                button.setText("刷新");
                button.setEnabled(true);
                if (!r.ok()) {
                    android.widget.Toast.makeText(host, "刷新失败：" + r.why(),
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                refresh(true);
            });
        });
    }

    // ------------------------------------------------------------------
    // 空态
    // ------------------------------------------------------------------

    private View emptyState() {
        LinearLayout card = ui.cardWithMargin();
        card.addView(ui.text("还没有账号", 16, M3.ON_SURFACE, true));
        TextView t = ui.text("magpie 的账号是「登录态」：Codex、Claude Code 这些客户端登录过，"
                        + "magpie 会接手它们已经登好的那份，所以这里通常直接就有东西。"
                        + "如果真的是空的，先去网页界面里加一个供应商或登录一个客户端。",
                12.5f, M3.ON_SURFACE_VARIANT, false);
        t.setLayoutParams(ui.matchWrap(10));
        t.setLineSpacing(ui.dp(3), 1f);
        card.addView(t);

        LinearLayout go = ui.actionButton(0, "打开网页界面", 0);
        go.setOnClickListener(v -> host.startActivity(
                new android.content.Intent(host, MainActivity.class)));
        LinearLayout row = ui.row();
        row.setLayoutParams(ui.matchWrap(14));
        row.addView(go);
        card.addView(row);
        return card;
    }

    private View howToAdd() {
        LinearLayout card = ui.cardWithMargin();
        card.addView(ui.text("原生界面的边界", 13, M3.ON_SURFACE, true));
        TextView t = ui.text("这一页只负责「看」和「重读额度」。加供应商、登录账号、改额度上限"
                        + "这些动作在网页界面里更完整，也更好操作。",
                12, M3.ON_SURFACE_VARIANT, false);
        t.setLayoutParams(ui.matchWrap(8));
        t.setLineSpacing(ui.dp(2), 1f);
        card.addView(t);
        return card;
    }

    private String kindName(String kind) {
        switch (kind) {
            case "plan":
                return "套餐";
            case "balance":
                return "余额";
            default:
                return "订阅";
        }
    }

    private int kindBg(String kind) {
        switch (kind) {
            case "plan":
                return M3.SECONDARY_CONTAINER;
            case "balance":
                return M3.TERTIARY_CONTAINER;
            default:
                return M3.PRIMARY_CONTAINER;
        }
    }

    private int kindFg(String kind) {
        switch (kind) {
            case "plan":
                return M3.ON_SECONDARY_CONTAINER;
            case "balance":
                return M3.ON_TERTIARY_CONTAINER;
            default:
                return M3.ON_PRIMARY_CONTAINER;
        }
    }
}
