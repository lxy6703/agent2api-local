package com.agent2api.local;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 签到：上游各家「每日签到」在壳里的入口。
 *
 * <p>上游没有总开关——每家供应商一个（WorkBuddy / Trae CN / MiniMax Code /
 * Qoder 四家内置 + 插件型若干），各走各的 API。这里把开关与手动签到
 * 收拢成一个模块，账号页与弹层共用。
 *
 * <p>API 对照（上游 v0.1.4738）：
 * <ul>
 *   <li>开关：POST /api/settings/&lt;vendor&gt;-checkin {on}；插件型
 *       POST /api/settings/plugin-checkin {provider, on}</li>
 *   <li>立即签：POST /api/usage/&lt;vendor&gt;-checkin；插件型
 *       POST /api/usage/plugin-checkin {provider}，返回 WorkBuddyCheckin[]</li>
 *   <li>今日状态：/api/state 的 workbuddyCheckins / traeCheckins /
 *       minimaxCheckins / qoderCheckins（outcome claimed|done=已签）与
 *       checkinPlugins[i].checkins</li>
 * </ul>
 *
 * <p>「今天」按北京时间算（上游的 Beijing day）：供应商的签到日以
 * Asia/Shanghai 为准，不跟手机时区走。
 */
final class Checkins {

    private static final String TAG = "MagpieCheckin";

    /** 内置四家的 API 名与 state 字段名。 */
    static final String[][] BUILTIN = {
            {"workbuddy", "workbuddyCheckins"},
            {"trae", "traeCheckins"},
            {"minimax", "minimaxCheckins"},
            {"qoder", "qoderCheckins"},
    };

    static final String[] VENDOR_TITLES = {
            "WorkBuddy", "Trae CN", "MiniMax Code", "Qoder",
    };

    private Checkins() {
    }

    /** 供应商 id（provider id 或 by）→ 它属于哪家签到（内置 vendor 名或 "plugin:<id>"）。 */
    static String vendorOf(String providerId) {
        String p = providerId == null ? "" : providerId.toLowerCase(Locale.US);
        // 内置四家 & 它们的变体 id（上游 PLUGIN_CHECKIN_INHERITS 同款映射）
        switch (p) {
            case "workbuddy":
            case "workbuddy-ai":
                return "workbuddy";
            case "trae":
            case "trae-cn":
                return "trae";
            case "minimax-code":
            case "minimax-code-global":
            case "minimax":
                return "minimax";
            case "qoder":
            case "qoder-cn":
                return "qoder";
            default:
                return "plugin:" + providerId;
        }
    }

    /** 内置 vendor 对应的插件层 provider id 列表（读有效值/写双层共用）。 */
    static String[] inheritedIdsOf(String vendor) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String[] m : INHERITED_PLUGIN_IDS) {
            if (m[0].equals(vendor)) {
                out.add(m[1]);
            }
        }
        return out.toArray(new String[0]);
    }

    /** 这家供应商有没有签到能力（内置四家，或插件层里出现过）。 */
    static boolean isCheckinVendor(JSONObject state, String providerId) {
        String vendor = vendorOf(providerId);
        if (builtinApi(vendor) != null) {
            return true;
        }
        JSONObject st = state.optJSONObject("settings");
        JSONObject pc = st == null ? null : st.optJSONObject("pluginCheckins");
        if (pc != null && pc.has(vendor.substring("plugin:".length()))) {
            return true;
        }
        JSONArray ps = state.optJSONArray("checkinPlugins");
        if (ps != null) {
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = NativeData.at(ps, i);
                if (p != null && vendor.equals("plugin:" + NativeData.str(p, "id", ""))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 内置 vendor 的 API 名（workbuddy/trae/minimax/qoder → 同名；plugin 型返回 null）。 */
    static String builtinApi(String vendor) {
        for (String[] b : BUILTIN) {
            if (b[0].equals(vendor)) {
                return b[0];
            }
        }
        return null;
    }

    /** 北京时间今天，yyyy-MM-dd。 */
    static String todayBeijing() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return f.format(new Date());
    }

    /**
     * 这家供应商今天的签到状态。
     *
     * @return "done"=已签（claimed/done），"due"=今天还没签，
     *         "none"=这家没有可签的账号，"off"=自动签到关着（仍可手动签）
     */
    static String statusOf(JSONObject state, String providerId) {
        String vendor = vendorOf(providerId);
        String api = builtinApi(vendor);
        String today = todayBeijing();
        try {
            JSONArray arr = null;
            if (api != null) {
                for (String[] b : BUILTIN) {
                    if (b[0].equals(api)) {
                        arr = state.optJSONArray(b[1]);
                    }
                }
            } else {
                JSONArray ps = state.optJSONArray("checkinPlugins");
                if (ps != null) {
                    String id = vendor.substring("plugin:".length());
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject pc = NativeData.at(ps, i);
                        if (pc != null && id.equals(NativeData.str(pc, "id", ""))) {
                            arr = pc.optJSONArray("checkins");
                            break;
                        }
                    }
                }
            }
            if (arr == null || arr.length() == 0) {
                // 没有记录：内置四家当作「今天还没签」，插件型才判 none
                return api != null ? "due" : "none";
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = NativeData.at(arr, i);
                if (c == null) {
                    continue;
                }
                String day = NativeData.str(c, "day", "");
                String outcome = NativeData.str(c, "outcome", "");
                boolean again = NativeData.flag(c, "again");
                if (today.equals(day) && !"failed".equals(outcome) && !again) {
                    return "done";
                }
            }
            return "due";
        } catch (Exception e) {
            Log.w(TAG, "statusOf: " + e.getMessage());
            return "none";
        }
    }

    /** 立即签到这家。返回 null=成功（结果已写进 state），否则错误文案。 */
    static String checkinNow(Context ctx, String providerId, JSONObject[] stateOut) {
        String vendor = vendorOf(providerId);
        String api = builtinApi(vendor);
        String path;
        String body = null;
        if (api != null) {
            path = "/api/usage/" + api + "-checkin";
        } else {
            path = "/api/usage/plugin-checkin";
            try {
                body = new JSONObject().put("provider",
                        vendor.substring("plugin:".length())).toString();
            } catch (Exception e) {
                return e.getMessage();
            }
        }
        MagpieApi.Result r = MagpieApi.post(ctx, path, body, MagpieApi.WRITE_MS);
        if (!r.ok()) {
            return r.why();
        }
        // 签完重读 state（今天状态变了）
        MagpieApi.Result s = MagpieApi.stateLast(ctx);
        if (s.ok() && s.json() != null) {
            stateOut[0] = s.json();
        }
        return null;
    }

    /**
     * 读自动签到开关（内置四家 + 插件型），**有效值**。
     *
     * <p>对齐上游 {@code PluginCheckinOn} 的优先级：插件层的显式值
     * （settings.pluginCheckins["trae-cn"] 这类）**优先于**供应商级
     * （settings.traeCheckin）。网页 provider 详情里那两行是两个独立开关，
     * 用户关掉下面那行（插件层）时上面那行（供应商级）不变——壳如果只读
     * 供应商级，就会「网页关了壳没反应」。所以这里按有效值读。
     */
    static Map<String, Boolean> switches(JSONObject state) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        try {
            JSONObject st = state.optJSONObject("settings");
            JSONObject pc = st == null ? null : st.optJSONObject("pluginCheckins");
            for (String[] b : BUILTIN) {
                String key = b[0] + "Checkin";
                boolean on = st != null && st.optBoolean(key, false);
                // 插件层显式值优先（内置四家对应的插件 provider id）
                if (pc != null) {
                    String[] ids = inheritedIdsOf(b[0]);
                    for (String id : ids) {
                        if (pc.has(id)) {
                            on = pc.optBoolean(id, on);
                        }
                    }
                }
                out.put(b[0], on);
            }
            JSONArray ps = state.optJSONArray("checkinPlugins");
            if (ps != null) {
                for (int i = 0; i < ps.length(); i++) {
                    JSONObject p = NativeData.at(ps, i);
                    if (p == null) {
                        continue;
                    }
                    String id = NativeData.str(p, "id", "");
                    // 上游规则：显式 false 优先，其次 checkinPlugins.on，
                    // 都没有时内置四家的插件跟内置开关走
                    boolean on;
                    if (pc != null && pc.has(id)) {
                        on = pc.optBoolean(id, false);
                    } else {
                        on = p.optBoolean("on", false);
                    }
                    out.put("plugin:" + id, on);
                }
            }
            // 补：pluginCheckins 里有、但 checkinPlugins 数组里没出现过的。
            // 上游 PluginCheckins() 会跳过「没声明 auth.checkin」和「正在移动
            // （插件更新中）」的 provider，那些插件就不在数组里。可是用户在
            // 网页里明明把它的开关打开了——不补这一段，壳就只能显示成关。
            if (pc != null) {
                java.util.Iterator<String> it = pc.keys();
                while (it.hasNext()) {
                    String id = it.next();
                    String key = "plugin:" + id;
                    if (!out.containsKey(key)) {
                        out.put(key, pc.optBoolean(id, false));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "switches: " + e.getMessage());
        }
        return out;
    }

    /**
     * 内置 vendor → 它在网页「供应商设置」里的插件层 id（上游
     * PLUGIN_CHECKIN_INHERITS 的反向：那些行的开关就是 pluginCheckins[id]）。
     *
     * <p>为什么要有这张表：Trae CN 这类供应商有**两层**开关——供应商级
     * （settings.traeCheckin）和插件层（settings.pluginCheckins["trae-cn"]）。
     * 上游的继承规则是「插件层没显式设置时跟供应商层」，网页 UI 里两层是
     * 两行独立开关。壳只写供应商级的话，网页里那行（如果用户曾碰过它，
     * 显式值优先）看起来完全没反应——就是爸爸碰到的「双向都不同步」。
     * 所以壳切内置四家的开关时**两层一起写**，保证任何一处看都一致。
     */
    private static final String[][] INHERITED_PLUGIN_IDS = {
            {"workbuddy", "workbuddy"},
            {"trae", "trae-cn"},
            {"minimax", "minimax-code"},
            {"minimax", "minimax-code-global"},
            {"qoder", "qoder"},
            {"qoder", "qoder-cn"},
    };

    /**
     * 这家有多少个账号被单独关掉了（settings.checkinOff 里 "vendor|account"）。
     *
     * <p>网页里每个账号自己还有一行「每日自动签到」开关，关掉就写进
     * checkinOff。壳的弹窗原来只显示供应商级开关，账号级关掉了完全看不出来。
     */
    static int offAccountCount(JSONObject state, String vendor) {
        return offAccountCount(state, vendor, null);
    }

    /**
     * 这家有多少个**当前真实存在**的账号被单独关掉了。
     *
     * <p>settings.checkinOff 是历史累积的数组，删掉的账号留下的记录**不会
     * 自动清理**。所以不能只按 vendor 前缀数条数——那会把早就删掉的账号
     * 也算成「已关闭」（WorkBuddy 一度报「10 个账号已单独关闭」，实际只有
     * 2 个账号且都开着）。正确做法是拿 quotas 里每个账号的 checkinKey
     * （形如 {@code workbuddy|workbuddy#gms2eq}）去和 checkinOff 求交集。
     *
     * @param list 这家供应商的 quota 条目；为 null 时退回按前缀计数
     */
    static int offAccountCount(JSONObject state, String vendor,
                               java.util.List<org.json.JSONObject> list) {
        try {
            JSONObject st = state.optJSONObject("settings");
            JSONArray off = st == null ? null : st.optJSONArray("checkinOff");
            if (off == null || off.length() == 0) {
                return 0;
            }
            java.util.Set<String> offSet = new java.util.HashSet<String>();
            for (int i = 0; i < off.length(); i++) {
                String k = off.optString(i, "");
                if (!k.isEmpty()) {
                    offSet.add(k);
                }
            }
            // 有真实账号清单：只数交集（口径最准，忽略已删账号的残留记录）
            if (list != null && !list.isEmpty()) {
                int n = 0;
                for (org.json.JSONObject q : list) {
                    String key = NativeData.str(q, "checkinKey", "");
                    if (!key.isEmpty() && offSet.contains(key)) {
                        n++;
                    }
                }
                return n;
            }
            // 没有清单：退回按前缀计数（旧行为，可能含残留）
            java.util.Set<String> pre = diskPrefixes(vendor);
            int n = 0;
            for (String k : offSet) {
                int bar = k.indexOf('|');
                if (bar > 0 && pre.contains(k.substring(0, bar))) {
                    n++;
                }
            }
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 设自动签到开关。返回 null=成功。内置四家会两层（供应商级+插件层）一起写。 */
    static String setSwitch(Context ctx, String vendor, boolean on, JSONObject[] stateOut) {
        try {
            String err = null;
            if (vendor.startsWith("plugin:")) {
                err = postCheckinSwitch(ctx, "/api/settings/plugin-checkin",
                        new JSONObject()
                                .put("provider", vendor.substring("plugin:".length()))
                                .put("on", on).toString());
            } else {
                // 供应商级
                err = postCheckinSwitch(ctx, "/api/settings/" + vendor + "-checkin",
                        new JSONObject().put("on", on).toString());
                if (err == null) {
                    // 插件层一起写（存在与否都写：上游只存 map，不校验 provider）
                    for (String[] m : INHERITED_PLUGIN_IDS) {
                        if (m[0].equals(vendor)) {
                            String e2 = postCheckinSwitch(ctx, "/api/settings/plugin-checkin",
                                    new JSONObject().put("provider", m[1])
                                            .put("on", on).toString());
                            if (err == null && e2 != null) {
                                err = e2;
                            }
                        }
                    }
                }
            }
            if (err != null) {
                return err;
            }
            // 以 /api/state?last=1 为准重读
            MagpieApi.Result s = MagpieApi.stateLast(ctx);
            if (s.ok() && s.json() != null) {
                stateOut[0] = s.json();
            }
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    private static String postCheckinSwitch(Context ctx, String path, String body) {
        MagpieApi.Result r = MagpieApi.post(ctx, path, body, MagpieApi.WRITE_MS);
        return r.ok() ? null : r.why();
    }

    /**
     * 这家有没有能签的账号。
     *
     * <p>判定顺序：① checkinAccounts 里有它的账号（正常情况）→ 有；
     * ② 内置四家（WorkBuddy/Trae/MiniMax/Qoder）即使账号清单读空也算有
     * ——上游 checkinAccounts 要求账号已登录且供应商在线，读空时不该让
     * 整个签到按钮消失（爸爸 2026-11-24 实测：checkinAccounts 为空，
     * 卡片上就什么按钮都没有了）。
     */
    static boolean hasAccounts(JSONObject state, String providerId) {
        return hasAccounts(state, providerId, null);
    }

    /**
     * 带落盘记录的版本：插件型（dumate / loomy 这些）在 state 里没有
     * checkinAccounts 记录，但 plugin-checkin.json 里有它们的签到记录，
     * 说明确实能签 —— 这时也该给签到按钮。
     */
    static boolean hasAccounts(JSONObject state, String providerId, org.json.JSONObject diskRecs) {
        String vendor = vendorOf(providerId);
        JSONArray arr = state.optJSONArray("checkinAccounts");
        if (arr == null) {
            // checkinAccounts 读空/缺失时，内置四家照样算有账号，别让签到按钮消失
            return builtinApi(vendor) != null;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = NativeData.at(arr, i);
            if (a == null) {
                continue;
            }
            String by = NativeData.str(a, "by", "");
            // 上游 WorkBuddy 的 by 是空字符串（checkiner.by 注释："" for WorkBuddy），
            // 其余各家才是 workbuddy 之外的名字；两种都认
            if ("workbuddy".equals(vendor)) {
                if (by.isEmpty() || "workbuddy".equals(by)) {
                    return true;
                }
            } else if (vendor.equals(by)) {
                return true;
            }
        }
        // 清单读空时的兜底：内置四家照样给签到按钮
        if (builtinApi(vendor) != null) {
            return true;
        }
        // 插件型：落盘里有这家的记录 → 它确实有可签账号
        return diskHasVendor(diskRecs, vendor);
    }

    /** 落盘记录里有没有这家 vendor 的任意一条。 */
    private static boolean diskHasVendor(org.json.JSONObject recs, String vendor) {
        if (recs == null) {
            return false;
        }
        try {
            java.util.Set<String> pre = diskPrefixes(vendor);
            java.util.Iterator<String> it = recs.keys();
            while (it.hasNext()) {
                String k = it.next();
                int bar = k.indexOf('|');
                if (bar > 0 && pre.contains(k.substring(0, bar))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ---------- 从内核落盘的 plugin-checkin.json 判断（state 里没有签到记录数组） ----------

    /** 读 data/plugin-checkin.json，key = "vendor|account"。读不到返回 null。 */
    static org.json.JSONObject diskRecords(Context ctx) {
        try {
            java.io.File f = new java.io.File(GatewayService.dataDir(ctx), "plugin-checkin.json");
            if (!f.isFile()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            } finally {
                r.close();
            }
            return new org.json.JSONObject(sb.toString());
        } catch (Throwable t) {
            return null;
        }
    }

    /** provider 可能对应的文件前缀（Trae 落盘用的是 trae-cn）。 */
    static java.util.Set<String> diskPrefixes(String providerId) {
        java.util.Set<String> pre = new java.util.HashSet<String>();
        String vendor = vendorOf(providerId);
        pre.add(vendor);
        if (vendor.startsWith("plugin:")) {
            pre.add(vendor.substring(7));
        }
        if ("trae".equals(vendor)) {
            pre.add("trae-cn");
        }
        if ("workbuddy".equals(vendor)) {
            pre.add("workbuddy-ai");
        }
        pre.add(providerId);
        return pre;
    }

    /** 今天签没签：done / due / none；recs 为 null 时返回 null（无法判断）。 */
    static String diskStatus(org.json.JSONObject recs, String providerId) {
        if (recs == null) {
            return null;
        }
        try {
            String today = todayBeijing();
            java.util.Set<String> pre = diskPrefixes(providerId);
            boolean any = false;
            boolean done = false;
            java.util.Iterator<String> it = recs.keys();
            while (it.hasNext()) {
                String k = it.next();
                int bar = k.indexOf('|');
                if (bar <= 0 || !pre.contains(k.substring(0, bar))) {
                    continue;
                }
                org.json.JSONObject r = recs.optJSONObject(k);
                if (r == null) {
                    continue;
                }
                any = true;
                String day = NativeData.str(r, "day", "");
                String outcome = NativeData.str(r, "outcome", "");
                if (today.equals(day) && !"failed".equals(outcome)) {
                    done = true;
                    break;
                }
            }
            if (done) {
                return "done";
            }
            return any ? "due" : "none";
        } catch (Throwable t) {
            return null;
        }
    }

    /** 今天这一签的时间（磁盘记录里取）。 */
    static String diskAt(org.json.JSONObject recs, String providerId) {
        if (recs == null) {
            return null;
        }
        try {
            String today = todayBeijing();
            java.util.Set<String> pre = diskPrefixes(providerId);
            java.util.Iterator<String> it = recs.keys();
            while (it.hasNext()) {
                String k = it.next();
                int bar = k.indexOf('|');
                if (bar <= 0 || !pre.contains(k.substring(0, bar))) {
                    continue;
                }
                org.json.JSONObject r = recs.optJSONObject(k);
                if (r == null) {
                    continue;
                }
                if (today.equals(NativeData.str(r, "day", ""))
                        && !"failed".equals(NativeData.str(r, "outcome", ""))) {
                    return NativeData.str(r, "at", "");
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
