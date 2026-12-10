package com.agent2api.local;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 主页：网关地址 + 一键复制 + 启停开关。
 *
 * <p>这一页只做三件事：
 * <ol>
 *   <li>告诉你现在网关在哪（本机地址、局域网地址、端口、API Key）</li>
 *   <li>点一下就把地址/密钥复制走，直接粘进别的 App</li>
 *   <li>开关网关、重启、打开网页面板</li>
 * </ol>
 *
 * <p>刻意不做「用量统计 / 账号管理」这类东西 —— 那些在网页面板里有完整版，
 * 原生页只保留高频操作，避免信息过载。
 */
final class NativePageHome extends NativePage {

    /** 网关 Key 页里的那条 {@code sk-a2a-...}，异步拉一次后缓存在这。 */
    private volatile String gatewayKey;
    /** 已经拉过没（避免每次轮询都打接口）。 */
    private volatile boolean gwKeyLoaded;

    NativePageHome(NativeHome host) {
        super(host);
    }

    @Override
    String name() {
        return "主页";
    }

    /** 状态轮询：网关起来了/挂了都要自己反映到按钮上，不能等用户手动刷。 */
    private Runnable ticker;

    @Override
    void load() {
        // 主页几乎不依赖网络：状态直接读本地服务状态，立刻能画
        host.post(() -> {
            render();
            painted = true;
            loading = false;
            rechecksDone();
        });
    }

    @Override
    void onAttach() {
        super.onAttach();
        startTicker();
    }

    @Override
    void onDetach() {
        super.onDetach();
        stopTicker();
    }

    /**
     * 每秒对一次状态。
     *
     * <p>为什么必须有它：点「启动网关」之后内核是在后台线程里慢慢起来的
     * （日志显示约 0.6–2 秒），而按钮文案由 {@link A2aService#isRunning}
     * 决定。只在点完刷一次的话，那一刻 {@code ready} 还是 false，页面就
     * 一直卡在「网关已停止」，哪怕地址早就通了。
     */
    private void startTicker() {
        stopTicker();
        ticker = new Runnable() {
            @Override
            public void run() {
                if (!isAttached()) {
                    return;
                }
                render();
                host.postDelayed(this, 1500);
            }
        };
        host.postDelayed(ticker, 1500);
    }

    private void stopTicker() {
        if (ticker != null) {
            host.cancel(ticker);
            ticker = null;
        }
    }

    /**
     * 从 {@code /api/keys} 取一条可用的网关 Key。
     *
     * <p>为什么要单独拉：内核启动参数里那个 key（{@code A2aService.apiKey}）
     * 是本地进程之间用的，用户真正要粘进别的客户端的是面板「网关 Key」那一页
     * 生成的 {@code sk-a2a-...}。两者内核都认，但后者才是给人看的。
     */
    private void loadGatewayKey() {
        gwKeyLoaded = true;
        host.bg(() -> {
            A2aApi.Result r = A2aApi.keys(host);
            if (!r.ok()) {
                // 失败就允许下次再试
                gwKeyLoaded = false;
                return;
            }
            org.json.JSONObject d = r.data();
            org.json.JSONArray list = d == null ? null : d.optJSONArray("keys");
            if (list == null) {
                return;
            }
            for (int i = 0; i < list.length(); i++) {
                org.json.JSONObject k = list.optJSONObject(i);
                if (k == null || !k.optBoolean("enabled", true)) {
                    continue;
                }
                String v = k.optString("key", "");
                if (v != null && v.startsWith("sk-") && v.length() > 8) {
                    gatewayKey = v;
                    host.post(this::render);
                    return;
                }
            }
        });
    }

    /** 供外部（网关状态变化时）刷新。 */
    void render() {
        content.removeAllViews();

        boolean running = A2aService.isRunning(host);
        android.util.Log.i("MagpieHome", "render running=" + running
                + " ready=" + A2aService.isReadyFlag()
                + " procAlive=" + A2aService.processAlive()
                + " port=" + A2aService.port(host)
                + " reach=" + A2aService.portReachable(A2aService.port(host)));
        int port = A2aService.port(host);
        String localUrl = "http://127.0.0.1:" + port;
        String lanIp = LanInfo.localIp();
        String lanUrl = "http://" + (lanIp.isEmpty() ? "0.0.0.0" : lanIp) + ":" + port;
        boolean lanOn = Prefs.lan(host);
        // 优先显示网关 Key 页里那条（sk-a2a-…，就是给客户端粘的）；
        // 还没拉到就先用内核实际用的那个，避免页面空着。
        String key = gatewayKey != null ? gatewayKey : A2aService.apiKey(host);

        // ── 状态卡 ──
        LinearLayout st = card();
        LinearLayout head = new LinearLayout(host);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        View dot = ui.dot(running ? M3.PRIMARY : M3.ERROR, 10);
        head.addView(dot);

        TextView title = ui.text(running ? "网关运行中" : "网关已停止",
                17, running ? M3.ON_SURFACE : M3.ERROR, true);
        LinearLayout.LayoutParams tlp = ui.wrap();
        tlp.leftMargin = ui.dp(8);
        head.addView(title, tlp);

        LinearLayout.LayoutParams hlp = ui.matchWrap(0);
        hlp.bottomMargin = ui.dp(12);
        st.addView(head, hlp);

        // 开关按钮
        TextView toggle = pill(running ? "停止网关" : "启动网关",
                running ? M3.ERROR_CONTAINER : M3.PRIMARY,
                running ? M3.ON_ERROR_CONTAINER : M3.ON_PRIMARY);
        toggle.setOnClickListener(v -> {
            if (A2aService.isRunning()) {
                A2aService.stop(host);
            } else {
                A2aService.start(host);
            }
            host.postDelayed(this::render, 600);
        });
        st.addView(toggle, ui.matchWrap(6));

        if (running) {
            TextView panel = pill("打开网页面板", M3.SECONDARY_CONTAINER, M3.ON_SECONDARY_CONTAINER);
            panel.setOnClickListener(v -> host.openWebView(null));
            st.addView(panel, ui.matchWrap(6));

            TextView restart = pill("重启网关", M3.SURFACE_VARIANT, M3.ON_SURFACE_VARIANT);
            restart.setOnClickListener(v -> {
                A2aService.restart(host);
                host.toastPublic("正在重启…");
                host.postDelayed(this::render, 1200);
            });
            st.addView(restart, ui.matchWrap(0));
        }

        String err = A2aService.lastError();
        if (!running && err != null && !err.isEmpty()) {
            TextView e = ui.text(err, 11.5f, M3.ERROR, false);
            e.setLayoutParams(ui.matchWrap(8));
            st.addView(e);
        }
        content.addView(st);

        // ── 地址卡 ──
        LinearLayout addr = card();
        addr.addView(sectionTitle("接入地址"));

        row(addr, "本机地址", localUrl, localUrl);
        if (lanOn) {
            row(addr, "局域网地址", lanUrl, lanUrl);
        }
        row(addr, "API 密钥", mask(key), key);
        if (!gwKeyLoaded) {
            loadGatewayKey();
        }
        row(addr, "接口前缀", localUrl + "/v1", localUrl + "/v1");

        TextView tip = ui.text(lanOn
                        ? "局域网已开启：同一 WiFi 下的其他设备也能连。"
                        : "局域网未开启：只有这台手机上的 App 能连。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        tip.setLayoutParams(ui.matchWrap(10));
        addr.addView(tip);
        content.addView(addr);
    }

    // ------------------------------------------------------------------

    /** 一行：左标签，中间值，点整行复制。 */
    private void row(LinearLayout parent, String label, String shown, String copyValue) {
        LinearLayout line = new LinearLayout(host);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, ui.dp(9), 0, ui.dp(9));

        TextView l = ui.text(label, 12.5f, M3.ON_SURFACE_VARIANT, false);
        line.addView(l, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = ui.text(shown, 12.5f, M3.ON_SURFACE, false);
        v.setGravity(Gravity.END);
        v.setMaxLines(1);
        v.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        line.addView(v);

        TextView copy = ui.text("复制", 12, M3.PRIMARY, true);
        LinearLayout.LayoutParams clp = ui.wrap();
        clp.leftMargin = ui.dp(10);
        line.addView(copy, clp);

        line.setOnClickListener(x -> copyToClip(label, copyValue));
        parent.addView(line);
    }

    private void copyToClip(String label, String value) {
        try {
            ClipboardManager cm = (ClipboardManager)
                    host.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, value));
                host.toastPublic("已复制" + label);
            }
        } catch (Throwable t) {
            host.toastPublic("复制失败");
        }
    }

    private static String mask(String key) {
        if (key == null || key.isEmpty()) {
            return "（未设置）";
        }
        if (key.length() <= 8) {
            return key;
        }
        return key.substring(0, 4) + "…" + key.substring(key.length() - 4);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(host);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ui.col(M3.SURFACE_CONTAINER));
        bg.setCornerRadius(ui.dp(16));
        c.setBackground(bg);
        c.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(12);
        lp.leftMargin = ui.dp(14);
        lp.rightMargin = ui.dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView sectionTitle(String s) {
        TextView t = ui.text(s, 13, M3.ON_SURFACE_VARIANT, true);
        t.setPadding(0, 0, 0, ui.dp(4));
        return t;
    }

    private TextView pill(String label, int bgRole, int fgRole) {
        TextView t = ui.text(label, 13.5f, fgRole, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, ui.dp(11), 0, ui.dp(11));
        t.setBackground(ui.round(ui.col(bgRole), 999));
        return t;
    }
}
