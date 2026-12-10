package com.agent2api.local;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 直接跟本机 Agent2API 的 HTTP 接口说话，绕开 WebView。
 *
 * <p>Agent2API 是 Rust 写的本地网关：面板与 API 同端口（默认 3065），
 * 鉴权用 {@code x-api-key}（值来自 {@code agent2api.env} 的
 * {@code AGENT2API_PROXY_API_KEY}，壳启动内核时写进环境，见 {@link A2aService}）。
 *
 * <p>接口清单（实测 v3.5/v3.6）：
 * <ul>
 *   <li>{@code GET /api/accounts} —— 账号 + 供应商目录，账号页的数据源</li>
 *   <li>{@code GET /api/routing/flow} —— 实时路由决定，路由页「实时」块</li>
 *   <li>{@code GET /api/routing/trace} —— 路由追踪记录（分页）</li>
 *   <li>{@code GET /api/routing/groups} —— 路由分组目录（含模型能力）</li>
 *   <li>{@code GET /api/system-info} —— 运行状态、容量、统计，概览/服务页</li>
 *   <li>{@code GET /api/logs} —— 日志流（分级/分类）</li>
 *   <li>{@code GET /api/accounts/usage} —— 账号额度（需登录态，常为空）</li>
 *   <li>{@code GET /v1/models} —— OpenAI 兼容模型列表</li>
 * </ul>
 *
 * <p><b>拿不到的</b>：{@code /api/usage} 需要「桌面端登录态」，纯本机 API 模式返回
 * 401（{@code 当前没有可用登录态：请先在桌面端完成登录}）。所以 token/费用这类
 * 统计在壳里做不出来，用量页已改成「服务」页。
 *
 * <p>这些是内部接口，不是稳定公开 API。每个方法只回 {@link Result}，
 * 解析失败由调用方兜底 —— 界面不能因为上游改了字段就整页白屏。
 */
final class A2aApi {

    private static final String TAG = "A2aApi";

    /** 单次响应读多大就停。Agent2API 的响应都小，32MB 足够。 */
    private static final int MAX_BODY = 32 << 20;

    /** 本机回环，连不上基本就是内核没起来。 */
    static final int CONNECT_MS = 6000;
    /** 普通 JSON。 */
    static final int READ_MS = 25000;
    /** 要问上游的（账号额度/刷新），本来就慢。 */
    static final int READ_SLOW_MS = 40000;

    private A2aApi() {
    }

    static final class Result {
        int code;
        String body;
        String error;
        boolean truncated;

        boolean ok() {
            return error == null && code == 200 && body != null && !truncated;
        }

        JSONObject json() {
            try {
                return new JSONObject(body);
            } catch (Exception e) {
                return null;
            }
        }

        JSONArray array() {
            try {
                return new JSONArray(body);
            } catch (Exception e) {
                return null;
            }
        }

        /** Agent2API 的响应统一是 {@code {"data":..., "success":true}}；取出 data。 */
        JSONObject data() {
            JSONObject o = json();
            if (o == null) {
                return null;
            }
            JSONObject d = o.optJSONObject("data");
            return d != null ? d : o;
        }

        String why() {
            if (error != null) {
                return error;
            }
            if (code == 401) {
                // Agent2API 用 401 表示「没有登录态」和「key 不对」两种，去掉歧义
                JSONObject o = json();
                if (o != null) {
                    Object err = o.opt("error");
                    if (err instanceof JSONObject) {
                        String m = ((JSONObject) err).optString("message", "");
                        if (!m.isEmpty()) {
                            return m;
                        }
                    }
                }
                return "网关拒绝了这次请求（密钥不对或缺少登录态）";
            }
            if (code != 200) {
                return "Agent2API 返回 " + code;
            }
            if (truncated) {
                return "返回内容超过 " + (MAX_BODY >> 20) + "MB 被截断";
            }
            return "返回内容读不出来";
        }
    }

    static String base(Context ctx) {
        return "http://127.0.0.1:" + A2aService.port(ctx);
    }

    // ------------------------------------------------------------------
    // 具体接口
    // ------------------------------------------------------------------

    /** 账号 + 供应商目录。账号页主数据。 */
    static Result accounts(Context ctx) {
        return get(ctx, "/api/accounts", READ_SLOW_MS);
    }

    /** 账号列表，可指定读超时（账号页网络阶段用）。 */
    static Result accounts(Context ctx, int readMs) {
        return get(ctx, "/api/accounts", readMs);
    }

    /** 账号列表缓存（供账号页首绘先铺上次数据）。 */
    static Result cachedAccounts(Context ctx) {
        Result r = new Result();
        try {
            String s = PageCache.get(ctx, "/api/accounts");
            if (s == null || s.isEmpty()) {
                return r;
            }
            r.code = 200;
            r.body = s;
        } catch (Throwable t) {
            Log.w(TAG, "cachedAccounts: " + t);
        }
        return r;
    }

    /** 账号额度（需登录态，没有就返回空 results）。 */
    static Result accountsUsage(Context ctx) {
        return get(ctx, "/api/accounts/usage", READ_SLOW_MS);
    }

    /** 实时路由决定：进行中的请求、候选账号、会话数。 */
    static Result routingFlow(Context ctx) {
        return get(ctx, "/api/routing/flow", READ_MS);
    }

    /** 路由追踪记录，offset 分页。 */
    static Result routingTrace(Context ctx, int limit, int offset) {
        return get(ctx, "/api/routing/trace?limit=" + limit + "&offset=" + offset, READ_MS);
    }

    /** 路由分组目录：供应商 × 模型 × 能力。 */
    static Result routingGroups(Context ctx) {
        return get(ctx, "/api/routing/groups", READ_MS);
    }

    /** 运行状态 / 容量 / 统计。概览与服务页的主数据。 */
    static Result systemInfo(Context ctx) {
        return get(ctx, "/api/system-info", READ_MS);
    }

    /** 日志流（分级 + 分类 + entries）。 */
    static Result logs(Context ctx) {
        return get(ctx, "/api/logs", READ_MS);
    }

    /**
     * 网关 Key 列表。
     *
     * <p>返回 {@code sk-a2a-...} 这种给客户端用的密钥，跟内核启动参数里那个
     * 内部 key 不是一回事 —— 主页要显示的是这个，用户要粘给别的 App 的也是这个。
     */
    static Result keys(Context ctx) {
        return get(ctx, "/api/keys", READ_MS);
    }

    /** 网关配置（含 apiKey 是否已设、默认模型、语言）。 */
    static Result config(Context ctx) {
        return get(ctx, "/api/config", READ_MS);
    }

    /** OpenAI 兼容模型列表。 */
    static Result models(Context ctx) {
        return get(ctx, "/v1/models", READ_SLOW_MS);
    }

    // ------------------------------------------------------------------
    // 传输层
    // ------------------------------------------------------------------

    static Result get(Context ctx, String path, int readMs) {
        return req(ctx, "GET", path, null, CONNECT_MS, readMs);
    }

    static Result post(Context ctx, String path, String json, int readMs) {
        return req(ctx, "POST", path, json, CONNECT_MS, readMs);
    }

    private static Result req(Context ctx, String method, String path, String body,
                              int connectMs, int readMs) {
        Result r = new Result();
        long t0 = System.nanoTime();
        HttpURLConnection c = null;
        try {
            URL url = new URL(base(ctx) + path);
            c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod(method);
            // Agent2API 的鉴权头是 x-api-key（面板与 v1 都认）
            c.setRequestProperty("x-api-key", A2aService.apiKey(ctx));
            c.setRequestProperty("Accept", "application/json");
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream(1 << 16);
                r.truncated = readInto(in, buf);
                r.body = buf.toString(StandardCharsets.UTF_8.name());
            } else {
                r.body = "";
            }
            AppTrace.add("a2a", method + " " + path + " -> " + r.code + " "
                    + AppTrace.msSince(t0) + "ms");
            // GET 成功就落盘缓存：下次进页面先铺上次内容，不用干等网络。
            // 只缓存 GET，且只缓存数据接口（/api/* 或 /v1/*），别把登录页 HTML 写进来。
            if ("GET".equals(method) && r.ok()
                    && (path.startsWith("/api/") || path.startsWith("/v1/"))) {
                try {
                    PageCache.put(ctx, path, r.body);
                } catch (Throwable ignored) {
                    // 缓存写失败不影响本次结果
                }
            }
        } catch (Throwable t) {
            r.error = t instanceof OutOfMemoryError
                    ? "内容太大，内存不足"
                    : message(t);
            Log.w(TAG, method + " " + path + " 失败: " + r.error);
            AppTrace.add("a2a", method + " " + path + " !! " + t.getClass().getSimpleName()
                    + " " + AppTrace.msSince(t0) + "ms (" + r.error + ")");
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        return r;
    }

    /** 把 in 读完塞进 buf；超过上限就停并返回 true。 */
    private static boolean readInto(InputStream in, ByteArrayOutputStream buf) throws Exception {
        byte[] b = new byte[1 << 15];
        int n;
        try {
            while ((n = in.read(b)) != -1) {
                buf.write(b, 0, n);
                if (buf.size() > MAX_BODY) {
                    return true;
                }
            }
            return false;
        } finally {
            in.close();
        }
    }

    private static String message(Throwable e) {
        if (e instanceof java.net.SocketTimeoutException) {
            return "网关响应超时";
        }
        if (e instanceof java.net.ConnectException) {
            return "连不上网关（内核可能没起来）";
        }
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
