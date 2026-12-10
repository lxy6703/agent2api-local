package com.agent2api.local;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * WorkBuddy 账号接口（www.workbuddy.cn）。
 *
 * <p><b>凭据来源</b>：直接复用 magpie 自己已经登录好的 OAuth 凭据
 * （{@code data/plugin-auth.json} 里的 {@code workbuddy.refresh / access / uid}），
 * 用户不需要在 App 里再扫码登录一次。
 *
 * <p>接口都是非公开的，随时可能变；请求头按官方 App 的身份对齐
 * （{@code X-Client-Product: workbuddy-app}），缺了会被当成网页端。
 */
final class WbApi {

    static final String BASE = "https://www.workbuddy.cn";

    private WbApi() {
    }

    /** 整个 plugin-auth.json。 */
    static JSONObject allAuth(Context ctx) {
        try {
            File f = new File(GatewayService.dataDir(ctx), "plugin-auth.json");
            if (!f.isFile()) {
                return null;
            }
            String s = readAll(new FileInputStream(f));
            return new JSONObject(s);
        } catch (Throwable t) {
            AppTrace.add("wb", "读凭据失败 " + t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 枚举所有 WorkBuddy 账号的键。
     *
     * <p>magpie 的多账号凭据不是数组，而是同名前缀加后缀：第一个是 {@code workbuddy}，
     * 其余是 {@code workbuddy#xxxxxx}；{@code workbuddy-ai} 是另一个供应商，要排除。
     */
    static java.util.List<String> accountKeys(Context ctx) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        JSONObject all = allAuth(ctx);
        if (all == null) {
            return out;
        }
        java.util.Iterator<String> it = all.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k.equals("workbuddy") || k.startsWith("workbuddy#")) {
                out.add(k);
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    /** 当前选中的账号键；没选过就用第一个。 */
    static String activeKey(Context ctx) {
        String want = Prefs.wbAccount(ctx);
        java.util.List<String> keys = accountKeys(ctx);
        if (keys.isEmpty()) {
            return "";
        }
        if (want != null && keys.contains(want)) {
            return want;
        }
        return keys.get(0);
    }

    static void setActive(Context ctx, String key) {
        Prefs.setWbAccount(ctx, key);
    }

    static final String ALL = "ALL";

    static boolean isAll(Context ctx) {
        return ALL.equals(Prefs.wbAccount(ctx));
    }

    /** 当前生效的账号键列表（全部账号模式下返回所有）。 */
    static java.util.List<String> activeKeys(Context ctx) {
        java.util.List<String> all = accountKeys(ctx);
        if (ALL.equals(Prefs.wbAccount(ctx))) {
            return all;
        }
        java.util.ArrayList<String> one = new java.util.ArrayList<String>();
        String k = activeKey(ctx);
        if (!k.isEmpty()) {
            one.add(k);
        }
        return one;
    }

    static JSONObject authFor(Context ctx, String key) {
        JSONObject all = allAuth(ctx);
        return all == null ? null : all.optJSONObject(key);
    }

    static String accessFor(Context ctx, String key) {
        JSONObject a = authFor(ctx, key);
        return a == null ? "" : a.optString("access", "");
    }

    static String uidFor(Context ctx, String key) {
        JSONObject a = authFor(ctx, key);
        return a == null ? "" : a.optString("uid", "");
    }

    static String nameFor(Context ctx, String key) {
        JSONObject a = authFor(ctx, key);
        return a == null ? key : a.optString("accountId", key);
    }

    static JSONObject getFor(Context ctx, String key, String path) {
        return request(ctx, "GET", path, null, key);
    }

    static JSONObject postFor(Context ctx, String key, String path, JSONObject body) {
        return request(ctx, "POST", path, body == null ? "{}" : body.toString(), key);
    }

    /** 读取当前账号凭据；没有返回 null。 */
    static JSONObject auth(Context ctx) {
        JSONObject all = allAuth(ctx);
        if (all == null) {
            return null;
        }
        String k = activeKey(ctx);
        return k.isEmpty() ? null : all.optJSONObject(k);
    }

    static boolean hasAccount(Context ctx) {
        JSONObject a = auth(ctx);
        return a != null && !a.optString("access", "").isEmpty();
    }

    static String access(Context ctx) {
        JSONObject a = auth(ctx);
        return a == null ? "" : a.optString("access", "");
    }

    static String uid(Context ctx) {
        JSONObject a = auth(ctx);
        return a == null ? "" : a.optString("uid", "");
    }

    static String accountName(Context ctx) {
        JSONObject a = auth(ctx);
        return a == null ? "" : a.optString("accountId", "");
    }

    static JSONObject get(Context ctx, String path) {
        return request(ctx, "GET", path, null, activeKey(ctx));
    }

    static JSONObject post(Context ctx, String path, JSONObject body) {
        return request(ctx, "POST", path, body == null ? "{}" : body.toString(), activeKey(ctx));
    }

    private static JSONObject request(Context ctx, String method, String path, String body,
                                      String key) {
        HttpURLConnection c = null;
        try {
            String tok = accessFor(ctx, key);
            if (tok.isEmpty()) {
                return null;
            }
            URL u = new URL(BASE + path);
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Authorization", "Bearer " + tok);
            c.setRequestProperty("X-User-Id", uidFor(ctx, key));
            c.setRequestProperty("User-Agent", "WorkBuddyApp/2.8.0");
            c.setRequestProperty("X-Client-Version", "2.8.0");
            c.setRequestProperty("X-Client-Product", "workbuddy-app");
            c.setRequestProperty("X-Client-Platform", "android");
            c.setRequestProperty("Accept", "application/json");
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream o = c.getOutputStream();
                try {
                    o.write(body.getBytes("UTF-8"));
                } finally {
                    o.close();
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String txt = in == null ? "" : readAll(in);
            if (txt.isEmpty()) {
                return null;
            }
            JSONObject o = new JSONObject(txt);
            if (code >= 400) {
                AppTrace.add("wb", path + " HTTP " + code);
            }
            return o;
        } catch (Throwable t) {
            AppTrace.add("wb", path + " 失败 " + t.getClass().getSimpleName());
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                b.write(buf, 0, n);
            }
            return b.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    /** 从返回体里按路径取字符串，取不到返回空串。 */
    static String pick(JSONObject o, String... keys) {
        if (o == null) {
            return "";
        }
        JSONObject cur = o;
        for (int i = 0; i < keys.length; i++) {
            if (i == keys.length - 1) {
                // 注意：不能直接用 optString —— JSON 里的数字会被原样转成
                // "990.87000000000002" 这种，页面上就是一大串 0。先判类型再格式化。
                Object raw = cur.opt(keys[i]);
                if (raw == null || raw == JSONObject.NULL) {
                    return "";
                }
                if (raw instanceof Number) {
                    return fmt(((Number) raw).doubleValue());
                }
                if (raw instanceof Boolean) {
                    return String.valueOf(raw);
                }
                // 服务端有时把数字写成字符串（"1069.9800000001"），
                // 直接返回会带着浮点噪声。能解析成数字就按两位小数格式化。
                String sv = String.valueOf(raw);
                if (sv.matches("-?\\d+(\\.\\d+)?")) {
                    try {
                        return fmt(Double.parseDouble(sv));
                    } catch (Throwable ignored) {
                    }
                }
                return sv;
            }
            JSONObject next = cur.optJSONObject(keys[i]);
            if (next == null) {
                return "";
            }
            cur = next;
        }
        return "";
    }

    /** 数字展示：最多两位小数，去掉多余的 0。 */
    static String fmt(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return "0";
        }
        if (d == Math.rint(d) && Math.abs(d) < 1e15) {
            return String.valueOf((long) d);
        }
        String s = String.format(java.util.Locale.US, "%.2f", d);
        while (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * 真实对话：建网页会话 → POST /console/chat/completions（SSE）→ 收尾。
     *
     * <p>为什么需要它：服务端对 {@code buddy/first}（领养 Buddy）的前置是
     * 「完成过一次真实对话」，只发埋点事件不算。实测这条链路可用。
     *
     * @return 回复正文；失败返回空串
     */
    static String chat(Context ctx, String key, String prompt) {
        String convId = "";
        try {
            JSONObject c = new JSONObject();
            c.put("name", "magpie-" + Long.toHexString(System.currentTimeMillis()));
            JSONObject r = postFor(ctx, key, "/console/webchat/conversations", c);
            convId = pick(r, "data", "conversationId");
            if (convId.isEmpty()) {
                AppTrace.add("wb", "建会话失败");
                return "";
            }
            JSONObject body = new JSONObject();
            org.json.JSONArray msgs = new org.json.JSONArray();
            JSONObject m = new JSONObject();
            m.put("role", "user");
            m.put("content", prompt);
            msgs.put(m);
            body.put("messages", msgs);
            body.put("model", "glm-5.2");
            body.put("stream", true);
            body.put("conversationId", convId);

            String txt = streamChat(ctx, key, body.toString());
            AppTrace.add("wb", "对话完成 len=" + txt.length());
            // 关键：只发对话不够，服务端要靠 chat_request_send 等埋点才认「完成过一次对话」
            if (!txt.isEmpty()) {
                reportChat(ctx, key, convId, prompt, txt);
            }
            return txt;
        } catch (Throwable t) {
            AppTrace.add("wb", "对话失败 " + t.getClass().getSimpleName());
            return "";
        } finally {
            if (!convId.isEmpty()) {
                release(ctx, key, convId);
            }
        }
    }

    /** 读 SSE，只取 choices[].delta.content。 */
    private static String streamChat(Context ctx, String key, String body) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(BASE + "/console/chat/completions");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(12000);
            c.setReadTimeout(60000);
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer " + accessFor(ctx, key));
            c.setRequestProperty("X-User-Id", uidFor(ctx, key));
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "text/event-stream");
            OutputStream o = c.getOutputStream();
            try {
                o.write(body.getBytes("UTF-8"));
            } finally {
                o.close();
            }
            if (c.getResponseCode() >= 300) {
                return "";
            }
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            int guard = 0;
            while ((line = br.readLine()) != null && guard++ < 4000) {
                if (!line.startsWith("data: ")) {
                    continue;
                }
                String d = line.substring(6);
                if (d.contains("[DONE]") || d.contains("[完成]")) {
                    break;
                }
                try {
                    JSONObject j = new JSONObject(d);
                    org.json.JSONArray ch = j.optJSONArray("choices");
                    if (ch == null || ch.length() == 0) {
                        continue;
                    }
                    String cp = ch.getJSONObject(0).optJSONObject("delta") == null ? ""
                            : ch.getJSONObject(0).optJSONObject("delta").optString("content", "");
                    if (!cp.isEmpty()) {
                        sb.append(cp);
                    }
                } catch (Throwable ignored) {
                }
            }
            br.close();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** 上报对话埋点（chat_request_send / response / message_send）。 */
    private static void reportChat(Context ctx, String key, String convId,
                                   String prompt, String txt) {
        try {
            String uid = uidFor(ctx, key);
            long now = System.currentTimeMillis();
            String rid = "cmb-" + java.util.UUID.randomUUID().toString().replace("-", "");
            String mid = "cmb-" + java.util.UUID.randomUUID().toString().replace("-", "");

            org.json.JSONArray arr = new org.json.JSONArray();
            arr.put(evt(uid, now, "chat_request_send", convId, rid, mid, prompt, txt, true));
            arr.put(evt(uid, now + 100, "chat_request_response", convId, rid, mid, prompt, txt,
                    false));
            arr.put(evt(uid, now + 50, "chat_message_send", convId, rid, mid, prompt, txt, false));

            HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/v2/report").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer " + accessFor(ctx, key));
            c.setRequestProperty("X-User-Id", uid);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", "WorkBuddyApp/2.8.0");
            OutputStream o = c.getOutputStream();
            try {
                o.write(arr.toString().getBytes("UTF-8"));
            } finally {
                o.close();
            }
            int code = c.getResponseCode();
            c.disconnect();
            AppTrace.add("wb", "上报埋点 HTTP " + code);
        } catch (Throwable t) {
            AppTrace.add("wb", "上报失败 " + t.getClass().getSimpleName());
        }
    }

    private static JSONObject evt(String uid, long ts, String eventCode, String convId,
                                  String rid, String mid, String prompt, String txt,
                                  boolean isSend) throws Exception {
        JSONObject e = new JSONObject();
        e.put("timestamp", ts);
        e.put("reportDelay", 0);
        e.put("userId", uid);
        e.put("userNickname", "");
        e.put("ideName", "WorkBuddy");
        e.put("ideType", "WorkBuddy");
        e.put("ideVersion", "2.8.0");
        e.put("machineId", deriveId(uid, "machine"));
        e.put("sessionId", deriveId(uid, "session"));
        e.put("mode", isSend ? "craft" : "CLOUD");
        e.put("userAgent", "WorkBuddyApp/2.8.0");
        e.put("os", "Win32");
        e.put("arch", "x64");
        e.put("osVersion", "10.0.28000");
        e.put("timezone", "Asia/Shanghai");
        e.put("product", "SaaS");
        e.put("eventCode", eventCode);
        e.put("conversationId", convId);
        e.put("requestId", rid);
        e.put("requestModelId", "glm-5.2");
        e.put("requestModelName", "GLM-5.2");
        if ("chat_request_send".equals(eventCode)) {
            e.put("inputLength", prompt.length());
            e.put("customAgentName", "");
        } else if ("chat_request_response".equals(eventCode)) {
            e.put("toolCallCount", 0);
            e.put("inputToken", Math.max(1, prompt.length() / 4));
            e.put("outputToken", Math.max(1, txt.length() / 4));
            e.put("totalToken", Math.max(2, (prompt.length() + txt.length()) / 4));
        } else {
            e.put("messageId", mid);
            e.put("historyCount", 1);
            e.put("isContextTruncated", false);
            e.put("currentStepCount", 1);
            e.put("traceId", rid);
            e.put("rootRequestId", rid);
            e.put("parentConversationId", convId);
            e.put("agentName", "cli");
            e.put("agentType", "main");
        }
        return e;
    }

    /** 稳定派生设备标识（与上游同算法：sha256(salt:uid)[:36]）。 */
    static String deriveId(String uid, String salt) {
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest((salt + ":" + uid).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 18; i++) {
                sb.append(String.format("%02x", h[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void release(Context ctx, String key, String convId) {
        try {
            JSONObject b = new JSONObject();
            b.put("action", "stop");
            postFor(ctx, key, "/console/webchat/conversations/" + convId, b);
        } catch (Throwable ignored) {
        }
    }

    /** 积分包明细（Packages 数组）。 */
    static org.json.JSONArray packages(Context ctx, String key) {
        JSONObject r = postFor(ctx, key, "/billing/meter/get-user-resource-summary",
                new JSONObject());
        if (r == null) {
            return null;
        }
        try {
            return r.getJSONObject("data").optJSONArray("Packages");
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // token 续期（绕开 magpie「不续期就判 lapsed」的检查）
    // ------------------------------------------------------------------

    /**
     * 用 refresh token 换一对新 token。
     *
     * <p>端点与头都是 WorkBuddy 插件自己在用的那套（实测可用）：
     * {@code POST /v2/plugin/auth/token/refresh} + {@code X-Refresh-Token}。
     * 不能用 {@link #request}，那条路径带的是 Bearer access token，用途不同。
     *
     * @return 响应里的 {@code data}（含 accessToken/refreshToken/expiresIn），失败返回 null
     */
    static JSONObject refreshTokens(Context ctx, String key) {
        JSONObject a = authFor(ctx, key);
        if (a == null) {
            return null;
        }
        String refresh = a.optString("refresh", "");
        if (refresh.isEmpty()) {
            return null;
        }
        HttpURLConnection c = null;
        try {
            URL u = new URL(BASE + "/v2/plugin/auth/token/refresh");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "WorkBuddy/5.9.3");
            c.setRequestProperty("X-Refresh-Token", refresh);
            c.setRequestProperty("X-Auth-Refresh-Source", "plugin");
            c.setRequestProperty("X-Domain",
                    a.optString("domain", "www.workbuddy.cn"));
            OutputStream o = c.getOutputStream();
            try {
                o.write(new byte[0]);
            } finally {
                o.close();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String txt = in == null ? "" : readAll(in);
            if (code >= 400 || txt.isEmpty()) {
                AppTrace.add("wb", "refresh HTTP " + code);
                return null;
            }
            JSONObject o2 = new JSONObject(txt);
            return o2.optJSONObject("data");
        } catch (Throwable t) {
            AppTrace.add("wb", "refresh 失败 " + t.getClass().getSimpleName());
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /**
     * 原子写回 plugin-auth.json。
     *
     * <p>先写同目录临时文件再 rename：magpie 内核可能同时在读这个文件，
     * 直接覆盖会让它读到半截 JSON（解析失败 → 把账号当没登录）。
     */
    static boolean saveAuth(Context ctx, JSONObject all) {
        File dir = GatewayService.dataDir(ctx);
        File f = new File(dir, "plugin-auth.json");
        File tmp = new File(dir, "plugin-auth.json.tmp-" + System.nanoTime());
        FileOutputStream o = null;
        try {
            o = new FileOutputStream(tmp);
            o.write(all.toString().getBytes("UTF-8"));
            o.close();
            o = null;
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return false;
            }
            return true;
        } catch (Throwable t) {
            AppTrace.add("wb", "写凭据失败 " + t.getClass().getSimpleName());
            if (o != null) {
                try {
                    o.close();
                } catch (Throwable ignored) {
                }
            }
            tmp.delete();
            return false;
        }
    }
}
