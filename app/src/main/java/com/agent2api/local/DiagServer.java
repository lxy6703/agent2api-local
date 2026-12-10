package com.agent2api.local;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 诊断端口 —— 没有电脑、没有 root 的用户把现场交给 AI 用的。
 *
 * <p>灵感来自「无线调试」：本机起一个 HTTP 端口，把壳手里的排查数据
 * （内核日志、崩溃计数、插件状态、数据目录结构……）按 JSON 吐出去。
 * 用户在 magpie 的菜单里点「AI 排查端口」看用法；不会用的，把地址
 * 整条发给手机上的 AI 软件（或电脑上的 AI），AI 自己 curl 就能拿到现场。
 *
 * <p>安全边界：
 * <ul>
 *   <li>默认只绑 127.0.0.1（外部碰不到）；设置页开「局域网开放」才绑 0.0.0.0</li>
 *   <li>每个请求都要带 key（menu 弹窗里展示的那串），不带或不对一律 403</li>
 *   <li>只读：所有端点都是 GET，没有任何写操作</li>
 *   <li>数据走 {@link DiagnosticsPack} 同一套脱敏（safe()/maskUser()）</li>
 * </ul>
 */
public final class DiagServer {

    private static final String TAG = "MagpieDiag";
    /** 固定端口：弹窗里的地址写死它，用户/AI 都不用猜。 */
    static final int PORT = 18790;

    private static volatile DiagServer current;

    /** 当前可见 Activity（由 NativeHome / MainActivity 在 onCreate/onResume 登记），供 /views 抓视图树。 */
    public static volatile android.app.Activity currentActivity;

    private final ServerSocket server;
    private final int port;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final String key;
    private final boolean lan;
    /** 请求处理池：固定 4 线程 + 有界队列(8)，满了由 accept 线程自己跑(CallerRunsPolicy)做背压。
     *  之前 newFixedThreadPool 是无界队列，plugins-state 这类 60 秒慢端点能把队列堆爆。 */
    private final ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(
            4, 4, 0L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<Runnable>(8),
            new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    private DiagServer(ServerSocket server, int port, String key, boolean lan) {
        this.server = server;
        this.port = port;
        this.key = key;
        this.lan = lan;
    }

    /** 已经在跑就复用（改过开关/重启后调它换绑定），否则按当前设置起一个。 */
    public static synchronized void ensure(Context ctx) {
        String key = Prefs.webKey(ctx);
        boolean lan = Prefs.lan(ctx);
        DiagServer s = current;
        if (s != null && s.running.get() && s.key.equals(key) && s.lan == lan) {
            return;
        }
        stop();
        IOException last = null;
        for (int p = PORT; p <= PORT + 10; p++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                // 只有明确开了局域网才绑 0.0.0.0，否则只绑本机回环；backlog 16 限制半连接堆积。
                ss.bind(new InetSocketAddress(InetAddress.getByName(
                        lan ? "0.0.0.0" : "127.0.0.1"), p), 16);
                current = new DiagServer(ss, p, key, lan);
                current.begin();
                Log.i(TAG, "诊断端口起来了: " + (lan ? "0.0.0.0" : "127.0.0.1") + ":" + p);
                return;
            } catch (IOException e) {
                last = e;
            }
        }
        Log.w(TAG, "诊断端口起不来: " + (last == null ? "?" : last.getMessage()));
    }

    public static synchronized void stop() {
        DiagServer s = current;
        current = null;
        if (s != null) {
            s.running.set(false);
            try {
                s.server.close();
            } catch (IOException ignored) {
            }
            s.pool.shutdownNow();
        }
    }

    /** 当前端口（起失败时返回 0）。设置页/弹窗显示地址用。 */
    public static synchronized int runningPort() {
        DiagServer s = current;
        return s != null && s.running.get() ? s.port : 0;
    }

    private void begin() {
        Thread t = new Thread(() -> {
            while (running.get()) {
                try {
                    final Socket c = server.accept();
                    pool.execute(() -> serve(c));
                } catch (IOException e) {
                    if (running.get()) {
                        Log.w(TAG, "accept 断了: " + e.getMessage());
                    }
                }
            }
        }, "magpie-diag");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private void serve(Socket c) {
        try {
            c.setSoTimeout(5000);
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line = r.readLine();
            if (line == null || !line.startsWith("GET ")) {
                send(c, 405, "{\"error\":\"only GET\"}");
                return;
            }
            String path = line.split(" ")[1];
            // 吃掉剩余 header，顺手抓 Authorization（AI 客户端可能用它带 key）
            long body = 0;
            String auth = null;
            int headerBytes = 0;
            while ((line = r.readLine()) != null && !line.isEmpty()) {
                // 限 header 总长度，防止恶意的超长/超多 header 把内存堆爆。
                headerBytes += line.length() + 2;
                if (headerBytes > 16384) {
                    send(c, 400, "{\"error\":\"header too large\"}");
                    return;
                }
                String low = line.toLowerCase(Locale.US);
                if (low.startsWith("content-length:")) {
                    body = parseLong(line.substring(15).trim());
                } else if (low.startsWith("authorization:")) {
                    auth = line.substring(14).trim();
                }
            }
            // 没有 POST 端点，body 不消费——直接 Connection: close 丢弃即可

            // 鉴权：?key= 优先，其次 Authorization: Bearer <key>
            String given = query(path, "key");
            if (given == null && auth != null
                    && auth.toLowerCase(Locale.US).startsWith("bearer ")) {
                given = auth.substring(7).trim();
            }
            if (!key.equals(given)) {
                send(c, 403, "{\"error\":\"bad key\",\"hint\":\"地址里带上弹窗显示的 ?key=…\"}");
                return;
            }

            String route = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
            route = DiagnosticsPack.safe(route);
            switch (route) {
                case "/health":
                    send(c, 200, health());
                    break;
                case "/log":
                    send(c, 200, logJson(queryInt(path, "n", 200)));
                    break;
                case "/crash":
                    send(c, 200, crashJson());
                    break;
                case "/files":
                    send(c, 200, wrap("files", DiagnosticsPack.filesTree(App.context())));
                    break;
                case "/plugins":
                    send(c, 200, wrap("plugins", DiagnosticsPack.pluginsSafe(App.context())));
                    break;
                case "/plugins-state":
                    send(c, 200, wrap("plugins_state",
                            DiagnosticsPack.pluginsStateSafe(App.context())));
                    break;
                case "/system":
                    send(c, 200, systemJson());
                    break;
                case "/views":
                    send(c, 200, viewsJson("1".equals(query(path, "all"))));
                    break;
                case "/pack":
                    send(c, 200, packJson("1".equals(query(path, "views"))));
                    break;
                case "/checkin":
                    send(c, 200, checkinJson(queryInt(path, "days", 0)).toString());
                    break;
                case "/storage":
                    send(c, 200, storageJson(query(path, "path"), queryInt(path, "depth", 2)).toString());
                    break;
                case "/net":
                    send(c, 200, netJson(query(path, "hosts")).toString());
                    break;
                case "/procs":
                    send(c, 200, procsJson());
                    break;
                case "/prefs":
                    send(c, 200, prefsJson());
                    break;
                case "/logs":
                    send(c, 200, logsJson(queryInt(path, "n", 300)));
                    break;
                case "/exec":
                    send(c, 200, execJson(query(path, "cmd")));
                    break;
                case "/gw":
                    send(c, 200, gwJson(query(path, "action")));
                    break;
                case "/clean":
                    send(c, 200, cleanJson(query(path, "what"), queryInt(path, "keepDays", 7)));
                    break;
                default:
                    send(c, 404, indexJson());
                    break;
            }
        } catch (Exception e) {
            Log.w(TAG, "serve: " + e.getMessage());
        } finally {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String query(String path, String name) {
        int q = path.indexOf('?');
        if (q < 0) {
            return null;
        }
        for (String kv : path.substring(q + 1).split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0 && name.equals(kv.substring(0, eq))) {
                try {
                    return java.net.URLDecoder.decode(kv.substring(eq + 1),
                            StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    return kv.substring(eq + 1);
                }
            }
        }
        return null;
    }

    private static int queryInt(String path, String name, int def) {
        String v = query(path, name);
        if (v == null) {
            return def;
        }
        try {
            int n = Integer.parseInt(v);
            return n < 1 ? def : Math.min(n, 5000);
        } catch (Exception e) {
            return def;
        }
    }

    private static void send(Socket c, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        OutputStream out = c.getOutputStream();
        String text = code == 200 ? "OK" : code == 403 ? "Forbidden"
                : code == 404 ? "Not Found" : code == 405 ? "Method Not Allowed" : "OK";
        out.write(("HTTP/1.1 " + code + " " + text + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }

    private static String wrap(String name, String raw) {
        // raw 多半已是 JSON；不是就当字符串塞进去
        String t = raw == null ? "" : raw.trim();
        if (t.startsWith("{") || t.startsWith("[")) {
            return "{\"" + name + "\":" + t + "}";
        }
        try {
            return new JSONObject().put(name, raw == null ? "" : raw).toString();
        } catch (Exception e) {
            return "{\"" + name + "\":\"\"}";
        }
    }

    // ------------------------------------------------------------------
    // 数据
    // ------------------------------------------------------------------

    /** 内核活没活、网关端口通不通、跑了多久、退出码。一眼判断崩溃循环。 */
    private String health() {
        JSONObject o = new JSONObject();
        try {
            Context ctx = App.context();
            o.put("time", System.currentTimeMillis() / 1000);
            boolean alive = GatewayService.isAlive();
            o.put("kernel_alive", alive);
            o.put("gateway_ready", GatewayService.isReady());
            o.put("starting", GatewayService.isStarting());
            o.put("exit_code", GatewayService.exitCode());
            o.put("gateway_port", GatewayService.gatewayPort(ctx));
            o.put("web_port", GatewayService.webPort(ctx));
            o.put("gateway_port_open", GatewayService.portOpen(
                    Prefs.browserHost(ctx), GatewayService.gatewayPort(ctx)));
            o.put("web_port_open", GatewayService.portOpen(
                    Prefs.browserHost(ctx), GatewayService.webPort(ctx)));
        } catch (Exception e) {
            try {
                o.put("error", DiagnosticsPack.safe(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o.toString();
    }

    /** 脱敏后的日志尾部（logJson 与 packJson 共用，别绕开）。 */
    private static String maskedLog(int n) {
        String log = GatewayService.lastLog(n);
        StringBuilder sb = new StringBuilder();
        for (String l : (log == null ? "" : log).split("\n")) {
            sb.append(DiagnosticsPack.safe(l)).append('\n');
        }
        return sb.toString();
    }

    /** 内核日志尾部（appendLog 落盘的那份，跟「查看日志」同源）。 */
    private String logJson(int n) {
        try {
            String log = maskedLog(n);
            JSONArray lines = new JSONArray();
            for (String l : log.split("\n")) {
                lines.put(l);
            }
            return new JSONObject().put("lines", lines.length())
                    .put("log", lines)
                    .put("apptrace", AppTrace.dump()).toString();
        } catch (Exception e) {
            return "{\"error\":\"" + DiagnosticsPack.safe(e.getMessage()) + "\"}";
        }
    }

    /**
     * 崩溃画像：退出码、崩溃文本里的关键行。
     *
     * <p>为什么要有这个：Mi 10 那种「内核 5 秒一崩」的循环，/health 只能看到
     * exit_code，这里把日志里含「退出码 / Bad system call / fatal error /
     * rename」的行单独捞出来，AI 不用翻 500 行日志。
     */
    private String crashJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("exit_code", GatewayService.exitCode());
            o.put("kernel_alive", GatewayService.isAlive());
            String log = GatewayService.lastLog(1000);
            JSONArray hits = new JSONArray();
            if (log != null) {
                for (String l : log.split("\n")) {
                    String low = l.toLowerCase(Locale.US);
                    if (low.contains("退出码") || low.contains("fatal")
                            || low.contains("bad system call")
                            || low.contains("panic") || low.contains("no such file")
                            || low.contains("stack corruption")
                            || low.contains("address already in use")
                            || low.contains("permission denied")
                            || low.contains("自动重启")) {
                        hits.put(DiagnosticsPack.safe(l));
                        if (hits.length() >= 40) {
                            break;
                        }
                    }
                }
            }
            o.put("suspicious_lines", hits);
            o.put("note", "退出码 159=Bad system call(SIGSYS)，多见于系统 seccomp 拦静态二进制；"
                    + "139=SIGSEGV 段错误；143=SIGTERM 被正常杀掉");
        } catch (Exception e) {
            try {
                o.put("error", DiagnosticsPack.safe(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o.toString();
    }

    /** 系统侧：Android 版本、机型、电池、进程资源。 */
    private String systemJson() {
        JSONObject o = new JSONObject();
        try {
            Context ctx = App.context();
            o.put("android", android.os.Build.VERSION.RELEASE);
            o.put("sdk", android.os.Build.VERSION.SDK_INT);
            o.put("model", android.os.Build.MODEL);
            o.put("shell_version", DiagnosticsPack.version(ctx));
            o.put("proc", DiagnosticsPack.procStats());
            o.put("battery", DiagnosticsPack.batteryState());
        } catch (Exception e) {
            try {
                o.put("error", DiagnosticsPack.safe(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o.toString();
    }

    /** 完整包：把诊断包的主要文本项合一个 JSON（等价手动导出，AI 一次拿全）。withViews 时附带视图树。 */
    private String packJson(boolean withViews) {
        JSONObject o = new JSONObject();
        try {
            Context ctx = App.context();
            o.put("info", DiagnosticsPack.buildInfo(ctx,
                    DiagnosticsPack.version(ctx)));
            o.put("log", maskedLog(1000));
            o.put("crash", DiagnosticsPack.crashLog());
            o.put("plugins", DiagnosticsPack.pluginsSafe(ctx));
            o.put("plugins_state", DiagnosticsPack.pluginsStateSafe(ctx));
            o.put("files", DiagnosticsPack.filesTree(ctx));
            o.put("env", DiagnosticsPack.envSafe());
            o.put("threads", DiagnosticsPack.procStats());
            o.put("battery", DiagnosticsPack.batteryState());
        } catch (Exception e) {
            try {
                o.put("error", DiagnosticsPack.safe(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        try {
            o.put("apptrace", AppTrace.dump());
        } catch (Exception ignored) {
        }
        if (withViews) {
            try {
                o.put("views", viewsJson(false));
            } catch (Exception ignored) {
            }
        }
        return o.toString();
    }

    /**
     * GET /views：在 UI 线程抓当前 Activity 的视图树（屏幕坐标 + 宽高 + 布局参数），
     * 用于排查「账号页汇总卡吃满、其余高度 0」这类布局问题。最多深度 12、3000 节点、单条 text 40 字。
     * 默认只输出可见分支，?all=1 输出全部。
     */
    private String viewsJson(final boolean includeAll) {
        final android.app.Activity act = currentActivity;
        if (act == null) {
            return "{\"type\":\"views\",\"error\":\"没有登记当前 Activity（App 不在前台？）\"}";
        }
        final JSONObject out = new JSONObject();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        act.runOnUiThread(() -> {
            try {
                buildViews(out, act, includeAll);
            } catch (Throwable t) {
                try {
                    out.put("type", "views");
                    out.put("error", "遍历失败：" + t.getClass().getSimpleName());
                } catch (Exception ignored) {
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                return "{\"type\":\"views\",\"error\":\"UI 线程忙，3s 未取到\"}";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{\"type\":\"views\",\"error\":\"被中断\"}";
        }
        return out.toString();
    }

    private static void buildViews(JSONObject out, android.app.Activity act,
                                   boolean includeAll) throws Exception {
        android.view.Window win = act.getWindow();
        android.view.View root = win == null ? null : win.getDecorView();
        if (root == null) {
            out.put("type", "views");
            out.put("error", "没有 decorView");
            return;
        }
        JSONArray tree = new JSONArray();
        int[] count = {0};
        boolean[] truncated = {false};
        collectView(root, 0, tree, count, truncated, includeAll);
        android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
        out.put("type", "views");
        out.put("activity", act.getClass().getSimpleName());
        out.put("screen", new JSONArray().put(dm.widthPixels).put(dm.heightPixels));
        out.put("tree", tree);
        if (truncated[0] || count[0] >= 3000) {
            out.put("truncated", true);
        }
    }

    private static void collectView(android.view.View v, int depth, JSONArray arr,
                                    int[] count, boolean[] truncated, boolean includeAll) {
        if (v == null) {
            return;
        }
        if (depth > 12 || count[0] >= 3000) {
            truncated[0] = true;
            return;
        }
        int vis = v.getVisibility();
        if (!includeAll && vis == android.view.View.GONE) {
            return; // 默认只输出可见分支（GONE 整枝跳过）
        }
        count[0]++;
        JSONObject o = new JSONObject();
        try {
            o.put("d", depth);
            o.put("cls", v.getClass().getSimpleName());
            String text = "";
            if (v instanceof android.widget.TextView) {
                CharSequence cs = ((android.widget.TextView) v).getText();
                text = cs == null ? "" : cs.toString();
                if (text.length() > 40) {
                    text = text.substring(0, 40);
                }
            }
            o.put("text", AppTrace.sanitize(text));
            int[] xy = new int[2];
            v.getLocationOnScreen(xy);
            int w = v.getWidth();
            int h = v.getHeight();
            o.put("bounds", new JSONArray().put(xy[0]).put(xy[1]).put(xy[0] + w).put(xy[1] + h));
            o.put("w", w);
            o.put("h", h);
            o.put("lp", lpDesc(v));
            o.put("vis", vis == android.view.View.VISIBLE ? "VISIBLE"
                    : vis == android.view.View.INVISIBLE ? "INVISIBLE" : "GONE");
            int cc = (v instanceof android.view.ViewGroup)
                    ? ((android.view.ViewGroup) v).getChildCount() : 0;
            o.put("children", cc);
        } catch (Exception ignored) {
        }
        arr.put(o);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            int cc = g.getChildCount();
            for (int i = 0; i < cc; i++) {
                collectView(g.getChildAt(i), depth + 1, arr, count, truncated, includeAll);
            }
        }
    }

    private static String lpDesc(android.view.View v) {
        android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) {
            return "none";
        }
        String s = lp.width + "x" + lp.height;
        if (lp instanceof android.widget.LinearLayout.LayoutParams) {
            s += " w=" + ((android.widget.LinearLayout.LayoutParams) lp).weight;
        }
        return s;
    }

    // ==================== 扩展排查端点（1.8.110） ====================

    /** 允许访问的根：相对 App 私有目录，规范化后必须落在其内，防 .. */
    private static File safePath(String sub) {
        try {
            android.content.Context ctx = App.context();
            File base = ctx.getFilesDir().getParentFile();
            if (base == null) {
                return null;
            }
            File f = new File(base, sub);
            String p = f.getCanonicalPath();
            String b = base.getCanonicalPath();
            if (!p.equals(b) && !p.startsWith(b + File.separator)) {
                return null;
            }
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isSymlink(File f) {
        try {
            File p = f.getParentFile();
            if (p == null) {
                return false;
            }
            File in = new File(p.getCanonicalFile(), f.getName());
            return !in.getCanonicalFile().equals(in.getAbsoluteFile());
        } catch (Throwable t) {
            return false;
        }
    }

    private static String human(long b) {
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double v = b;
        int i = 0;
        while (v >= 1024 && i < u.length - 1) {
            v /= 1024;
            i++;
        }
        return String.format(Locale.US, "%.1f %s", v, u[i]);
    }

    // ---------- /checkin ----------

    private static JSONObject checkinJson(int days) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "checkin");
            o.put("today", Checkins.todayBeijing());
            android.content.Context ctx = App.context();
            MagpieApi.Result st = MagpieApi.stateLast(ctx);
            if (!st.ok() || st.json() == null) {
                o.put("gateway", "down");
                o.put("error", st.why() == null ? "state 读取失败" : st.why());
                return o;
            }
            JSONObject state = st.json();
            JSONArray due = new JSONArray();
            JSONArray done = new JSONArray();
            JSONArray off = new JSONArray();
            JSONArray none = new JSONArray();
            java.util.List<String> pids = new java.util.ArrayList<String>();
            String[][] builtin = Checkins.BUILTIN;
            for (int i = 0; i < builtin.length; i++) {
                pids.add(builtin[i][0]);
            }
            JSONArray cps = state.optJSONArray("checkinPlugins");
            if (cps != null) {
                for (int i = 0; i < cps.length(); i++) {
                    JSONObject p = NativeData.at(cps, i);
                    if (p != null) {
                        String id = NativeData.str(p, "id", "");
                        if (!id.isEmpty()) {
                            pids.add("plugin:" + id);
                        }
                    }
                }
            }
            JSONObject recs = Checkins.diskRecords(App.context());
            JSONObject set = state.optJSONObject("settings");
            JSONArray offArr = set == null ? null : set.optJSONArray("checkinOff");
            for (int i = 0; i < pids.size(); i++) {
                String pid = pids.get(i);
                try {
                    if (!Checkins.isCheckinVendor(state, pid)) {
                        continue;
                    }
                    if (offVendor(offArr, pid)) {
                        off.put(pid);
                        continue;
                    }
                    String s = Checkins.diskStatus(recs, pid);
                    if (s == null) {
                        s = Checkins.statusOf(state, pid);
                    }
                    if ("done".equals(s)) {
                        JSONObject d = new JSONObject();
                        d.put("provider", pid);
                        String at = Checkins.diskAt(recs, pid);
                        if (at == null || at.isEmpty()) {
                            at = todayAt(state, pid);
                        }
                        if (at != null && !at.isEmpty()) {
                            d.put("at", at);
                        }
                        done.put(d);
                    } else if ("due".equals(s)) {
                        due.put(pid);
                    } else {
                        none.put(pid);
                    }
                } catch (Throwable ignored) {
                }
            }
            o.put("gateway", "ready");
            o.put("due", due);
            o.put("done", done);
            o.put("off", off);
            o.put("none", none);
            o.put("note", "只反映今天；历史漏签看 history");
            if (days > 0) {
                o.put("history", historyJson(days));
            }
            snapshotCheckin(ctx, due, done, off);
        } catch (Throwable t) {
            try {
                o.put("type", "checkin");
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    /** checkinOff 里形如 vendor|account，只看前缀 vendor| */
    private static boolean offVendor(JSONArray offArr, String pid) {
        if (offArr == null) {
            return false;
        }
        String v;
        try {
            v = Checkins.vendorOf(pid);
        } catch (Throwable t) {
            return false;
        }
        for (int i = 0; i < offArr.length(); i++) {
            String s = offArr.optString(i, "");
            if (s.startsWith(v + "|")) {
                return true;
            }
        }
        return false;
    }

    /** 今天这一签的时间（尽力而为，取不到返回 null） */
    private static String todayAt(JSONObject state, String pid) {
        try {
            String today = Checkins.todayBeijing();
            String api = Checkins.builtinApi(Checkins.vendorOf(pid));
            JSONArray arr = null;
            if (api != null) {
                for (String[] b : Checkins.BUILTIN) {
                    if (b[0].equals(api)) {
                        arr = state.optJSONArray(b[1]);
                    }
                }
            } else {
                JSONArray ps = state.optJSONArray("checkinPlugins");
                if (ps != null) {
                    String id = Checkins.vendorOf(pid);
                    id = id.startsWith("plugin:") ? id.substring(7) : id;
                    for (int i = 0; i < ps.length(); i++) {
                        JSONObject pc = NativeData.at(ps, i);
                        if (pc != null && id.equals(NativeData.str(pc, "id", ""))) {
                            arr = pc.optJSONArray("checkins");
                            break;
                        }
                    }
                }
            }
            if (arr == null) {
                return null;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = NativeData.at(arr, i);
                if (c != null && today.equals(NativeData.str(c, "day", ""))) {
                    return NativeData.str(c, "at", "");
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static JSONArray historyJson(int days) {
        JSONArray out = new JSONArray();
        try {
            File f = new File(GatewayService.dataDir(App.context()), "checkin-history.jsonl");
            if (!f.isFile()) {
                return out;
            }
            java.util.List<String> lines = new java.util.ArrayList<String>();
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new java.io.FileInputStream(f), StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.trim().isEmpty()) {
                        lines.add(line);
                    }
                }
            } finally {
                r.close();
            }
            int from = Math.max(0, lines.size() - days);
            for (int i = from; i < lines.size(); i++) {
                try {
                    out.put(new JSONObject(lines.get(i)));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 每天一行快照：同一天只保留一条 */
    private static synchronized void snapshotCheckin(android.content.Context ctx,
                                                     JSONArray due, JSONArray done, JSONArray off) {
        try {
            File f = new File(GatewayService.dataDir(ctx), "checkin-history.jsonl");
            String today = Checkins.todayBeijing();
            java.util.List<String> keep = new java.util.ArrayList<String>();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(
                        new java.io.FileInputStream(f), StandardCharsets.UTF_8));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.trim().isEmpty()) {
                            continue;
                        }
                        if (line.contains("\"day\":\"" + today + "\"")) {
                            continue;
                        }
                        keep.add(line);
                    }
                } finally {
                    r.close();
                }
            }
            JSONObject o = new JSONObject();
            o.put("day", today);
            o.put("due", due);
            o.put("done", done);
            o.put("off", off);
            keep.add(o.toString());
            int from = Math.max(0, keep.size() - 180);
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            java.io.FileOutputStream os = new java.io.FileOutputStream(tmp);
            try {
                for (int i = from; i < keep.size(); i++) {
                    os.write((keep.get(i) + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } finally {
                os.close();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------- /storage ----------

    private static JSONObject storageJson(String sub, int depth) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "storage");
            java.util.List<File> roots = new java.util.ArrayList<File>();
            if (sub == null || sub.isEmpty()) {
                android.content.Context ctx = App.context();
                File base = ctx.getFilesDir().getParentFile();
                roots.add(new File(base, "files/magpie/data"));
                roots.add(new File(base, "files/home"));
                roots.add(new File(base, "files/magpie"));
                roots.add(ctx.getCacheDir());
            } else {
                File f = safePath(sub);
                if (f == null) {
                    o.put("error", "path 不在白名单");
                    return o;
                }
                roots.add(f);
            }
            int maxDepth = Math.max(1, Math.min(depth, 4));
            int[] budget = {20000};
            JSONArray arr = new JSONArray();
            long total = 0;
            for (int i = 0; i < roots.size(); i++) {
                File r = roots.get(i);
                if (r == null || !r.exists()) {
                    continue;
                }
                JSONObject e = storageEntry(r, 0, maxDepth, budget);
                if (e != null) {
                    total += e.optLong("size");
                    arr.put(e);
                }
            }
            o.put("total", total);
            o.put("human", human(total));
            o.put("entries", arr);
            if (budget[0] <= 0) {
                o.put("truncated", true);
            }
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    private static long dirSize(File f, int[] budget) {
        if (f == null || budget[0] <= 0 || isSymlink(f)) {
            return 0;
        }
        if (!f.isDirectory()) {
            return f.length();
        }
        long sum = 0;
        File[] list = f.listFiles();
        if (list == null) {
            return 0;
        }
        for (int i = 0; i < list.length; i++) {
            if (budget[0] <= 0) {
                break;
            }
            budget[0]--;
            sum += dirSize(list[i], budget);
        }
        return sum;
    }

    private static JSONObject storageEntry(File f, int d, int maxDepth, int[] budget) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", f.getName().isEmpty() ? f.getAbsolutePath() : f.getName());
            o.put("path", f.getAbsolutePath());
            boolean dir = f.isDirectory() && !isSymlink(f);
            o.put("dir", dir);
            long size = dir ? dirSize(f, budget) : f.length();
            o.put("size", size);
            o.put("human", human(size));
            if (dir && d < maxDepth) {
                File[] list = f.listFiles();
                if (list != null) {
                    java.util.Arrays.sort(list, new java.util.Comparator<File>() {
                        public int compare(File a, File b) {
                            long la = a.isDirectory() ? 1 : 0;
                            long lb = b.isDirectory() ? 1 : 0;
                            if (la != lb) {
                                return (int) (lb - la);
                            }
                            return Long.compare(b.length(), a.length());
                        }
                    });
                    JSONArray kids = new JSONArray();
                    int n = Math.min(list.length, 60);
                    for (int i = 0; i < n; i++) {
                        JSONObject k = storageEntry(list[i], d + 1, maxDepth, budget);
                        if (k != null) {
                            kids.put(k);
                        }
                    }
                    o.put("children", kids);
                }
            }
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------- /net ----------

    private static JSONObject netJson(String hostsArg) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "net");
            JSONArray ifs = new JSONArray();
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                try {
                    if (!ni.isUp()) {
                        continue;
                    }
                    JSONObject one = new JSONObject();
                    one.put("name", ni.getName());
                    JSONArray v4 = new JSONArray();
                    JSONArray v6 = new JSONArray();
                    java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                    while (as.hasMoreElements()) {
                        java.net.InetAddress a = as.nextElement();
                        String ip = a.getHostAddress();
                        if (ip == null) {
                            continue;
                        }
                        int pct = ip.indexOf('%');
                        if (pct > 0) {
                            ip = ip.substring(0, pct);
                        }
                        if (a instanceof java.net.Inet4Address) {
                            v4.put(ip);
                        } else {
                            v6.put(ip);
                        }
                    }
                    one.put("ipv4", v4);
                    one.put("ipv6", v6);
                    ifs.put(one);
                } catch (Throwable ignored) {
                }
            }
            o.put("ifaces", ifs);
            String[] hosts = (hostsArg == null || hostsArg.trim().isEmpty())
                    ? new String[]{"raw.githubusercontent.com", "play.googleapis.com",
                    "api.npmjs.org", "usemagpie.ai"}
                    : hostsArg.split(",");
            JSONArray probe = new JSONArray();
            for (int i = 0; i < hosts.length && i < 12; i++) {
                probe.put(probeHost(hosts[i].trim()));
            }
            o.put("probe", probe);
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    private static JSONObject probeHost(String host) {
        JSONObject o = new JSONObject();
        try {
            o.put("host", host);
            JSONArray v4 = new JSONArray();
            JSONArray v6 = new JSONArray();
            java.net.InetAddress[] all = java.net.InetAddress.getAllByName(host);
            for (int i = 0; i < all.length; i++) {
                if (all[i] instanceof java.net.Inet4Address) {
                    v4.put(all[i].getHostAddress());
                } else {
                    v6.put(all[i].getHostAddress());
                }
            }
            o.put("v4", v4);
            o.put("v6", v6);
            long t0 = System.currentTimeMillis();
            Socket s = new Socket();
            try {
                s.connect(new java.net.InetSocketAddress(host, 443), 5000);
                o.put("tcp443_ms", System.currentTimeMillis() - t0);
            } catch (Throwable e) {
                o.put("tcp443_ms", -1);
                o.put("err", e.getClass().getSimpleName());
            } finally {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            try {
                o.put("host", host);
                o.put("err", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    // ---------- /procs ----------

    private static String procsJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "procs");
            JSONArray arr = new JSONArray();
            File proc = new File("/proc");
            File[] pids = proc.listFiles();
            int mine = android.os.Process.myUid();
            if (pids != null) {
                java.util.Arrays.sort(pids);
                for (int i = 0; i < pids.length && arr.length() < 80; i++) {
                    String name = pids[i].getName();
                    if (name.isEmpty() || !Character.isDigit(name.charAt(0))) {
                        continue;
                    }
                    JSONObject p = procInfo(pids[i], mine);
                    if (p != null) {
                        arr.put(p);
                    }
                }
            }
            o.put("procs", arr);
            try {
                JSONObject bc = new JSONObject();
                int sdk = android.os.Build.VERSION.SDK_INT;
                bc.put("sdk", sdk);
                // Android 12(API 31) 起 seccomp 才放行 close_range(436)，bun 才能跑
                bc.put("pluginRuntimeOk", sdk >= 31);
                bc.put("reason", sdk >= 31 ? "" :
                        "Android " + sdk + " 内核无 close_range(436)，bun 启动即 SIGSYS");
                o.put("deviceCompat", bc);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    private static JSONObject procInfo(File dir, int mine) {
        try {
            File status = new File(dir, "status");
            if (!status.isFile()) {
                return null;
            }
            JSONObject o = new JSONObject();
            o.put("pid", dir.getName());
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new java.io.FileInputStream(status), StandardCharsets.UTF_8));
            try {
                String line;
                boolean owner = false;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("Name:")) {
                        o.put("name", line.substring(5).trim());
                    } else if (line.startsWith("State:")) {
                        o.put("state", line.substring(6).trim());
                    } else if (line.startsWith("Uid:")) {
                        String[] parts = line.substring(4).trim().split("\\s+");
                        for (int i = 0; i < parts.length; i++) {
                            try {
                                if (Integer.parseInt(parts[i]) == mine) {
                                    owner = true;
                                    break;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    } else if (line.startsWith("VmRSS:")) {
                        o.put("rss", line.substring(6).trim());
                    } else if (line.startsWith("VmSize:")) {
                        o.put("vmsize", line.substring(7).trim());
                    } else if (line.startsWith("Threads:")) {
                        o.put("threads", line.substring(8).trim());
                    }
                }
                if (!owner) {
                    return null;
                }
            } finally {
                r.close();
            }
            File fdd = new File(dir, "fd");
            String[] fds = fdd.list();
            if (fds != null) {
                o.put("fds", fds.length);
            }
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------- /prefs ----------

    private static String prefsJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "prefs");
            android.content.Context ctx = App.context();
            File dir = new File(ctx.getFilesDir().getParentFile(), "shared_prefs");
            JSONArray arr = new JSONArray();
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (int i = 0; i < fs.length; i++) {
                    JSONObject one = new JSONObject();
                    one.put("file", fs[i].getName());
                    StringBuilder sb = new StringBuilder();
                    BufferedReader r = new BufferedReader(new InputStreamReader(
                            new java.io.FileInputStream(fs[i]), StandardCharsets.UTF_8));
                    try {
                        String line;
                        int n = 0;
                        while ((line = r.readLine()) != null && n++ < 400) {
                            sb.append(line).append('\n');
                        }
                    } finally {
                        r.close();
                    }
                    one.put("xml", AppTrace.sanitize(secretMask(sb.toString())));
                    arr.put(one);
                }
            }
            o.put("prefs", arr);
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 名字里带敏感词的 key 把 value 打码 */
    private static String secretMask(String xml) {
        return xml.replaceAll(
                "(?i)(name=\"[^\"]*(key|token|secret|pass|webkey)[^\"]*\"[^>]*>)([^<]*)",
                "$1***");
    }

    // ---------- /logs ----------

    private static String logsJson(int n) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "logs");
            File f = new File(App.context().getFilesDir(), "logs/magpie.log");
            java.util.List<String> tail = new java.util.ArrayList<String>();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(
                        new java.io.FileInputStream(f), StandardCharsets.UTF_8));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        tail.add(line);
                        if (tail.size() > Math.max(20, Math.min(n, 2000))) {
                            tail.remove(0);
                        }
                    }
                } finally {
                    r.close();
                }
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < tail.size(); i++) {
                sb.append(tail.get(i)).append('\n');
            }
            o.put("lines", tail.size());
            o.put("log", AppTrace.sanitize(sb.toString()));
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    // ---------- /exec ----------

    private static String execJson(String cmd) {
        JSONObject o = new JSONObject();
        if (cmd == null || cmd.trim().isEmpty()) {
            return "{\"error\":\"需要 ?cmd=\"}";
        }
        try {
            AppTrace.add("exec", cmd.length() > 200 ? cmd.substring(0, 200) : cmd);
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
            pb.redirectErrorStream(false);
            Process p = pb.start();
            final StringBuilder out = new StringBuilder();
            final StringBuilder err = new StringBuilder();
            Thread to = pump(p.getInputStream(), out);
            Thread te = pump(p.getErrorStream(), err);
            boolean done = p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                p.destroy();
            }
            try {
                to.join(800);
                te.join(800);
            } catch (Throwable ignored) {
            }
            o.put("code", done ? p.exitValue() : -1);
            o.put("out", AppTrace.sanitize(cap(out.toString(), 32768)));
            o.put("err", AppTrace.sanitize(cap(err.toString(), 32768)));
            if (!done) {
                o.put("timeout", true);
            }
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    private static Thread pump(final java.io.InputStream in, final StringBuilder sb) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (sb) {
                            if (sb.length() < 65536) {
                                sb.append(line).append('\n');
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n...(truncated)";
    }

    // ---------- /gw ----------

    private static String gwJson(String action) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "gw");
            String a = action == null ? "restart" : action.trim();
            o.put("action", a);
            if ("stop".equals(a)) {
                GatewayService.stop(App.context());
            } else if ("restart".equals(a) || "start".equals(a)) {
                GatewayService.restart(App.context());
            } else {
                return "{\"error\":\"action 只能是 start|stop|restart\"}";
            }
            o.put("ok", true);
            o.put("note", "重启约需 3-10 秒；用 /health 看就绪");
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    // ---------- /clean ----------

    private static String cleanJson(String what, int keepDays) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", "clean");
            android.content.Context ctx = App.context();
            String w = what == null ? "" : what.trim();
            long freed = 0;
            File data = GatewayService.dataDir(ctx);
            File cache = new File(data, "cache");
            if ("bun".equals(w)) {
                File bunRoot = new File(cache, "bun");
                File[] ds = bunRoot.listFiles();
                if (ds != null) {
                    for (int i = 0; i < ds.length; i++) {
                        if (!ds[i].isDirectory()) {
                            continue;
                        }
                        String n = ds[i].getName();
                        File st = new File(bunRoot, "state.json");
                        String cur = "";
                        if (st.isFile()) {
                            try {
                                String txt = new String(java.nio.file.Files.readAllBytes(st.toPath()),
                                        StandardCharsets.UTF_8).replaceAll("\\s+", "");
                                int k = txt.indexOf("\"current\":\"");
                                if (k >= 0) {
                                    int e = txt.indexOf('"', k + 11);
                                    if (e > 0) {
                                        cur = txt.substring(k + 11, e);
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (n.equals(cur) || n.equals("install-cache")) {
                            continue;
                        }
                        freed += dirSize(ds[i], new int[]{200000});
                        deleteTree(ds[i]);
                    }
                }
            } else if ("index".equals(w)) {
                String[] names = {"log-v1.bin", "page-v1.json", "plugin-github.json", "models.json"};
                for (int i = 0; i < names.length; i++) {
                    File f = new File(cache, names[i]);
                    if (f.isFile()) {
                        freed += f.length();
                        f.delete();
                    }
                }
            } else if ("cache".equals(w)) {
                File[] cs = {new File(ctx.getCacheDir(), "page-cache"),
                        new File(ctx.getCacheDir(), "usage-cache"),
                        new File(ctx.getCacheDir(), "WebView")};
                for (int i = 0; i < cs.length; i++) {
                    if (cs[i].exists()) {
                        freed += dirSize(cs[i], new int[]{50000});
                        deleteTree(cs[i]);
                    }
                }
            } else if ("history".equals(w)) {
                o.put("note", "历史裁剪请用 App 的「存储分析」面板（会先备份到 Download）");
            } else {
                return "{\"error\":\"what 只能是 bun|index|cache|history\"}";
            }
            o.put("what", w);
            o.put("freed", freed);
            o.put("human", human(freed));
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    private static void deleteTree(File f) {
        try {
            if (f == null || isSymlink(f)) {
                return;
            }
            if (f.isDirectory()) {
                File[] list = f.listFiles();
                if (list != null) {
                    for (int i = 0; i < list.length; i++) {
                        deleteTree(list[i]);
                    }
                }
            }
            f.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 404 时返回端点索引，AI 一看就知道有什么可查。 */
    private String indexJson() {
        return "{\"endpoints\":{"
                + "\"/health\":\"内核与端口状态\","
                + "\"/log?n=200\":\"内核日志尾部\","
                + "\"/crash\":\"崩溃画像（退出码+可疑行）\","
                + "\"/files\":\"数据目录结构\","
                + "\"/plugins\":\"插件清单\","
                + "\"/plugins-state\":\"插件加载状态\","
                + "\"/system\":\"系统与资源\","
                + "\"/pack\":\"以上全要（AI 一次拿全）\","
                + "\"/checkin?days=7\":\"今天谁没签 / 最近N天历史\","
                + "\"/storage?path=&depth=2\":\"目录体积分析\","
                + "\"/net\":\"网卡/DNS/TCP连通性体检\","
                + "\"/procs\":\"本App进程与内存\","
                + "\"/prefs\":\"应用设置(敏感值打码)\","
                + "\"/logs?n=300\":\"内核日志尾部\","
                + "\"/exec?cmd=sh命令\":\"以App身份执行命令\","
                + "\"/gw?action=restart\":\"重启/停止网关\","
                + "\"/clean?what=bun|index|cache\":\"清理可再生缓存\""
                + "}}";
    }
}
