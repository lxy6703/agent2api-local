package com.agent2api.local;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 托管 Agent2API 网关内核。
 *
 * <h3>内核形态：静态 musl</h3>
 * 用的是自己用 {@code cargo-zigbuild} 编的 {@code aarch64-unknown-linux-musl} 静态版：
 * <pre>
 *   ELF 64-bit LSB executable, ARM aarch64, statically linked, stripped
 *   INTERP 段：无（不依赖 ld-linux / libc.so.6）
 * </pre>
 * 静态的好处是<b>不需要 glibc、不需要 proot、不需要自带 loader</b>——
 * 单文件直接 exec 就行。
 *
 * <h3>为什么能直接 exec（不再需要 proot）</h3>
 * 之前用官方动态链接 glibc 的包时，App 进程的 seccomp 过滤器会随 fork 继承，
 * glibc 有若干 syscall 不在白名单里，一启动就 SIGSYS(159)。静态 musl 只走
 * 少数几个基础 syscall，全部在白名单内，所以能直接跑。
 *
 * <h3>目录约定</h3>
 * <pre>
 *   nativeLibraryDir/liba2acore.so   内核真身（随 APK 安装，system 所有、可执行）
 *   filesDir/a2a-root/data/          数据目录（AGENT2API_PROXY_HOME）：库、配置、日志、插件
 *   filesDir/a2a-root/ui/            Web 面板静态文件（从 assets/a2a-ui 解出）
 *   filesDir/a2a-root/resolv.conf     DNS 配置（Android 没有这个文件）
 * </pre>
 *
 * <h3>升级内核</h3>
 * 上游出新版时换 {@code liba2acore.so} 重新打包即可。也可以在 App 内更新页
 * 下载 {@code agent2api-server-aarch64-musl.tar.gz} 换掉它（见 {@link Updater}）。
 */
public class A2aService extends Service {

    private static final String TAG = "A2aService";

    /** filesDir 下的运行目录。 */
    static final String ROOT = "a2a-root";

    /** 默认端口。 */
    static final int DEFAULT_PORT = 3188;
    /** 默认网关 Key（首次启动写进 SP，之后可改）。 */
    static final String DEFAULT_API_KEY = "sk-a2a-local";

    private static final int NOTIF_ID = 0x4A32;
    private static final String CHANNEL = "a2a-gateway";
    private static final String ACTION_RESTART = "com.agent2api.local.RESTART";

    private static final Object LOCK = new Object();
    private static Process process;
    private static volatile boolean starting;
    private static volatile boolean ready;
    private static String bootError = "";
    private static final AtomicBoolean stopping = new AtomicBoolean(false);

    /** 最近日志尾巴（给界面「查看日志」用）。 */
    private static final StringBuilder tail = new StringBuilder();

    // ------------------------------------------------------------------
    // 路径
    // ------------------------------------------------------------------

    /** nativeLibraryDir：内核真身在这里。 */
    static File nativeDir(Context ctx) {
        try {
            String dir = ctx.getApplicationInfo().nativeLibraryDir;
            if (dir != null && dir.length() > 0) {
                return new File(dir);
            }
        } catch (Throwable ignored) {
        }
        return new File(ctx.getFilesDir(), "lib");
    }

    static File rootDir(Context ctx) {
        return new File(ctx.getFilesDir(), ROOT);
    }

    /**
     * 内核 ELF。
     *
     * <p><b>优先用私有目录里的那份</b>：{@code nativeLibraryDir} 属主是 system、
     * App 写不了，所以 App 内更新只能把新内核放到 {@code filesDir/a2a-core/}，
     * 这里先看它、没有再回落到 APK 自带的。
     *
     * <p>私有目录这份要能 exec：targetSdk 28 不受 Android 10+ 的 W^X 限制，
     * 静态 ELF 也不需要额外 loader。
     */
    static File kernel(Context ctx) {
        File updated = new File(new File(ctx.getFilesDir(), "a2a-core"), "liba2acore.so");
        if (updated.isFile() && updated.length() > 1024 * 1024) {
            return updated;
        }
        return new File(nativeDir(ctx), "liba2acore.so");
    }

    /** App 内更新时新内核落地的目录。 */
    static File updatedCoreDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "a2a-core");
        if (!d.isDirectory()) {
            d.mkdirs();
        }
        return d;
    }

    /** 数据目录（AGENT2API_PROXY_HOME）。 */
    static File dataDir(Context ctx) {
        File f = new File(rootDir(ctx), "data");
        if (!f.isDirectory()) {
            f.mkdirs();
        }
        return f;
    }

    /** Web 面板目录。 */
    static File uiDir(Context ctx) {
        return new File(rootDir(ctx), "ui");
    }

    // ------------------------------------------------------------------
    // 端口 / Key
    // ------------------------------------------------------------------

    static int port(Context ctx) {
        return Prefs.port(ctx);
    }

    static String apiKey(Context ctx) {
        String k = Prefs.webKey(ctx);
        return k == null || k.isEmpty() ? DEFAULT_API_KEY : k;
    }

    static String bindHost(Context ctx) {
        return Prefs.lan(ctx) ? "0.0.0.0" : "127.0.0.1";
    }

    static String webUrl(Context ctx) {
        return "http://127.0.0.1:" + port(ctx) + "/";
    }

    // ------------------------------------------------------------------
    // 状态
    // ------------------------------------------------------------------

    /**
     * 网关是否可用。
     *
     * <p><b>不能只看内存里的 {@code process}</b>：那是进程内状态，App 被系统回收
     * 再打开时它是 null，而内核其实还在后台跑（Android 不会连带杀掉子进程）。
     * 那时候页面显示「已停止」，可实际上端口通、接口能用，用户会被误导。
     *
     * <p>所以判据是「进程还活着」**或**「端口能连上」——后者才是真正的可用性。
     */
    static boolean isRunning() {
        synchronized (LOCK) {
            if (process != null && process.isAlive() && ready) {
                return true;
            }
        }
        // 进程引用没了（App 重启过）也要看端口：通了就是能用。
        // 无参版本没有 Context 拿不到端口，用内核实际绑定的那个。
        return portReachable(boundPort);
    }

    /** 带 Context 的精确版本（端口以设置为准）。 */
    static boolean isRunning(Context ctx) {
        synchronized (LOCK) {
            if (process != null && process.isAlive() && ready) {
                return true;
            }
        }
        return portReachable(port(ctx));
    }

    /** 端口探测，带 3 秒缓存，避免主页频繁重绘时反复建连。 */
    static boolean portReachable(int p) {
        long now = System.currentTimeMillis();
        if (now - lastPortProbeAt < 3000 && p == lastPort) {
            return lastPortProbeOk;
        }
        lastPortProbeAt = now;
        lastPort = p;
        try {
            java.net.Socket s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", p), 800);
            s.close();
            lastPortProbeOk = true;
        } catch (Throwable t) {
            lastPortProbeOk = false;
        }
        return lastPortProbeOk;
    }

    private static long lastPortProbeAt;
    private static boolean lastPortProbeOk;
    private static int lastPort;
    /** 内核实际绑定的端口，启动时写。 */
    static volatile int boundPort;

    /** 调试用：ready 标志当前值。 */
    static boolean isReadyFlag() {
        synchronized (LOCK) {
            return ready;
        }
    }

    /** 调试用：进程引用是否还活着。 */
    static boolean processAlive() {
        synchronized (LOCK) {
            return process != null && process.isAlive();
        }
    }

    static boolean isStarting() {
        return starting;
    }

    static String lastError() {
        return bootError;
    }

    static String tailLog(int max) {
        synchronized (tail) {
            int n = tail.length();
            return n <= max ? tail.toString() : tail.substring(n - max);
        }
    }

    static void appendLog(String line) {
        String s = "[" + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date()) + "] " + line + "\n";
        synchronized (tail) {
            tail.append(s);
            if (tail.length() > 200_000) {
                tail.delete(0, tail.length() - 160_000);
            }
        }
        android.util.Log.i(TAG, line);
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, notification(this,
                isRunning() ? R.string.a2a_running : R.string.a2a_starting));

        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            restart(this);
            return START_STICKY;
        }
        synchronized (LOCK) {
            if (process != null && process.isAlive()) {
                return START_STICKY;
            }
            if (starting) {
                return START_STICKY;
            }
            starting = true;
            ready = false;
            bootError = "";
        }
        Thread t = new Thread(this::boot, "a2a-boot");
        t.setDaemon(true);
        t.start();
        return START_STICKY;
    }

    static void start(Context ctx) {
        Intent i = new Intent(ctx, A2aService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    static void stop(Context ctx) {
        stopping.set(true);
        synchronized (LOCK) {
            if (process != null && process.isAlive()) {
                process.destroy();
            }
            process = null;
            ready = false;
            starting = false;
        }
        LocalProxy.stop();
        try {
            ctx.stopService(new Intent(ctx, A2aService.class));
        } catch (Throwable ignored) {
        }
        stopping.set(false);
    }

    static void restart(Context ctx) {
        synchronized (LOCK) {
            if (process != null && process.isAlive()) {
                process.destroy();
            }
            process = null;
            ready = false;
        }
        Intent i = new Intent(ctx, A2aService.class);
        i.setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    // ------------------------------------------------------------------
    // 启动
    // ------------------------------------------------------------------

    private void boot() {
        try {
            File core = ensureBinary(this);
            File data = dataDir(this);
            unpackUi(this);

            String proxyAddr = "";
            try {
                proxyAddr = LocalProxy.ensure(); // 单例：已经在跑就复用
            } catch (IOException e) {
                appendLog("本地代理起不来（" + e.getMessage() + "），域名解析可能失败");
            }

            List<String> cmd = new ArrayList<>();
            cmd.add(core.getAbsolutePath());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(data);
            pb.redirectErrorStream(true);

            Map<String, String> env = pb.environment();
            env.put("AGENT2API_PROXY_HOME", data.getAbsolutePath());
            env.put("AGENT2API_HOST", bindHost(this));
            boundPort = port(this);
            env.put("AGENT2API_PROXY_PORT", String.valueOf(boundPort));
            env.put("AGENT2API_PROXY_API_KEY", apiKey(this));
            env.put("AGENT2API_CAPTCHA_ENABLED", "0");
            // Web 面板目录：不给的话它找不到 ui/，所有非 API 路径都 404
            env.put("AGENT2API_UI_DIR", uiDir(this).getAbsolutePath());
            env.put("HOME", data.getAbsolutePath());
            env.put("PATH", "/system/bin");
            env.put("LANG", "C.UTF-8");
            env.put("LC_ALL", "C.UTF-8");
            env.put("TZ", java.util.TimeZone.getDefault().getID());
            // ── DNS ──────────────────────────────────────────────
            // 静态 musl 自己读 resolv.conf 解析域名，读不到就退回 127.0.0.1:53
            // （Android 上没人监听）。而 /etc 是只读的 /system/etc，写不进去。
            //
            // 破解办法是给自己编的 musl 打了补丁：它先读环境变量
            // AGENT2API_RESOLV_CONF 指定的路径（见仓库的 build-static.yml）。
            // 这里把**固定的四家公共 DNS**写进 filesDir，再把变量指过去。
            //
            // 注意不要改回「用 ConnectivityManager 拿系统 DNS」：家用路由器的
            // DNS 并发能力很差，批量装插件时几十个解析同时打过去就丢包，
            // 表现为「单个能装、批量必挂」。详见 docs/05-已知问题与坑.md 第 1 条。
            File resolv = writeResolvConf(this);
            if (resolv != null) {
                env.put("AGENT2API_RESOLV_CONF", resolv.getAbsolutePath());
            }

            appendLog("启动：" + core.getName() + "（静态，无 proot）");

            Process p;
            try {
                p = pb.start();
                appendLog("已 exec 启动");
            } catch (IOException direct) {
                appendLog("直接 exec 被拒（" + direct.getMessage() + "），改用 /system/bin/linker64");
                List<String> alt = new ArrayList<>();
                alt.add("/system/bin/linker64");
                alt.addAll(cmd);
                ProcessBuilder pb2 = new ProcessBuilder(alt);
                pb2.directory(data);
                pb2.redirectErrorStream(true);
                pb2.environment().putAll(env);
                p = pb2.start();
            }

            synchronized (LOCK) {
                process = p;
            }
            pump(p);
            startupGuard(this, p);

        } catch (Throwable t) {
            bootError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            appendLog("启动失败：" + bootError);
            synchronized (LOCK) {
                starting = false;
                ready = false;
            }
            postState(this, R.string.a2a_failed);
        }
    }

    /** 读子进程输出写进日志尾巴。 */
    private void pump(final Process p) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    appendLog(line);
                }
            } catch (Throwable ignored) {
            }
            int code = -1;
            try {
                code = p.waitFor();
            } catch (Throwable ignored) {
            }
            synchronized (LOCK) {
                if (process == p) {
                    ready = false;
                    if (!starting) {
                        bootError = "内核退出（exit " + code + "）";
                    }
                }
            }
            if (!stopping.get()) {
                appendLog("内核退出，exit=" + code);
                postState(A2aService.this, R.string.a2a_stopped);
            }
        }, "a2a-log");
        t.setDaemon(true);
        t.start();
    }

    /** 启动后等端口响应，最多 35 秒。 */
    private void startupGuard(final Context ctx, final Process p) {
        Thread t = new Thread(() -> {
            long end = System.currentTimeMillis() + 35_000;
            while (System.currentTimeMillis() < end) {
                if (p != null && !p.isAlive()) {
                    synchronized (LOCK) {
                        starting = false;
                        ready = false;
                    }
                    postState(ctx, R.string.a2a_stopped);
                    return;
                }
                A2aApi.Result r = A2aApi.get(ctx, "/api/system-info", 3000);
                // 200 或 401 都算「起来了」：401 只表示面板要登录，端口已在应答
                if (r.code == 200 || r.code == 401) {
                    synchronized (LOCK) {
                        starting = false;
                        ready = true;
                        bootError = "";
                    }
                    appendLog("网关就绪，端口 " + port(ctx) + "（HTTP " + r.code + "）");
                    postState(ctx, R.string.a2a_running);
                    return;
                }
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    return;
                }
            }
            synchronized (LOCK) {
                starting = false;
                ready = false;
                bootError = "启动超时（35 秒内端口没响应）";
            }
            appendLog("启动超时");
            postState(ctx, R.string.a2a_failed);
        }, "a2a-guard");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 把系统 DNS 写进一个可写文件，供打了补丁的 musl 读取。
     *
     * <p>为什么需要：静态 musl 的 {@code getaddrinfo} 只认 {@code /etc/resolv.conf}，
     * 而 Android 的 {@code /etc} 是只读的 {@code /system/etc}、且没有这个文件。
     * 读不到就退回 {@code 127.0.0.1:53}（无人监听），所有域名解析都会失败。
     *
     * <p>我们编译的 musl 打了补丁：优先读环境变量 {@code AGENT2API_RESOLV_CONF}
     * 指定的路径。这里把 {@link ConnectivityManager} 拿到的真实 DNS 写出来。
     *
     * @return 写好的文件；拿不到 DNS 时返回 null
     */
    private static File writeResolvConf(Context ctx) {
        try {
            // 只用公共 DNS，不读路由器的。
            //
            // 原因：家用路由器的 DNS 并发能力很差。批量装插件时会同时发起
            // 几十个域名解析，路由器直接丢包，musl 重试一次就放弃了，报
            // `failed to lookup address information: Try again` —— 这正是
            // 「单个能装、批量装挂」的根因。
            //
            // 阿里 + 腾讯 + 114，三家互备：任一家的解析异常都能被下一家兜住，
            // 而且它们的 QPS 上限远高于家用路由器。
            java.util.List<String> servers = new java.util.ArrayList<>();
            servers.add("223.5.5.5");     // 阿里 DNS
            servers.add("223.6.6.6");     // 阿里 DNS 备用
            servers.add("119.29.29.29");  // 腾讯 DNSPod
            servers.add("114.114.114.114"); // 114 DNS

            StringBuilder sb = new StringBuilder();
            for (String ip : servers) {
                sb.append("nameserver ").append(ip).append('\n');
            }
            File f = new File(rootDir(ctx), "resolv.conf");
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return null;
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            appendLog("DNS 已写入：" + servers);
            return f;
        } catch (Throwable t) {
            appendLog("写 resolv.conf 失败：" + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 内核
    // ------------------------------------------------------------------

    /**
     * 确认内核可用。
     *
     * <p>内核随 APK 装在 {@code nativeLibraryDir}（system 所有、可执行），
     * 不需要复制到私有目录 —— 那是为了绕 W^X，而 targetSdk 28 本来就没这个限制，
     * 且静态 ELF 也不需要额外 loader。
     */
    static File ensureBinary(Context ctx) throws IOException {
        File core = kernel(ctx);
        if (!core.isFile() || core.length() < 1024 * 1024) {
            throw new IOException("APK 里没有内核（" + core + "）。"
                    + "确认 jniLibs/arm64-v8a/liba2acore.so 已打进包，且 ABI 是 arm64-v8a。");
        }
        if (!looksLikeElf(core)) {
            throw new IOException("内核不是 ELF：" + core);
        }
        return core;
    }

    private static boolean looksLikeElf(File f) {
        if (f == null || !f.exists() || f.length() < 4) {
            return false;
        }
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] h = new byte[4];
            return in.read(h) == 4 && h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F';
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // UI / DNS
    // ------------------------------------------------------------------

    /**
     * 把 APK 里的 Web 面板（assets/a2a-ui）解到 filesDir/a2a-root/ui。
     *
     * <p>Agent2API 靠 {@code AGENT2API_UI_DIR} 或可执行文件旁的 {@code ui/} 找面板，
     * 找不到就不托管界面 —— 表现是所有非 API 路径都 404，但服务本身是好的。
     *
     * <p>用 APK 的 lastUpdateTime 当版本标记，避免每次启动重解 20 MB。
     */
    private static void unpackUi(Context ctx) {
        File ui = uiDir(ctx);
        File marker = new File(rootDir(ctx), ".ui-version");
        String version = uiVersion(ctx);
        if (ui.isDirectory() && marker.isFile()) {
            try (BufferedReader r = new BufferedReader(new java.io.FileReader(marker))) {
                if (version.equals(r.readLine())) {
                    return; // 已解过这个版本
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            appendLog("解压 Web 面板（首次或版本变化，约 20 MB）…");
            deleteTree(ui);
            copyAssetTree(ctx, "a2a-ui", ui);
            try (FileOutputStream out = new FileOutputStream(marker)) {
                out.write((version + "\n").getBytes(StandardCharsets.UTF_8));
            }
            appendLog("Web 面板就绪：" + ui);
        } catch (Throwable t) {
            appendLog("解压 Web 面板失败：" + t);
        }
    }

    /** UI 版本标记取 APK 的 lastUpdateTime —— App 升级换了 assets 就重解一次。 */
    private static String uiVersion(Context ctx) {
        try {
            return String.valueOf(ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime);
        } catch (Throwable t) {
            return "0";
        }
    }

    private static void copyAssetTree(Context ctx, String assetDir, File dst)
            throws IOException {
        String[] names = ctx.getAssets().list(assetDir);
        if (names == null || names.length == 0) {
            return;
        }
        if (!dst.isDirectory() && !dst.mkdirs()) {
            throw new IOException("无法创建目录 " + dst);
        }
        for (String name : names) {
            String childAsset = assetDir + "/" + name;
            File child = new File(dst, name);
            String[] sub = ctx.getAssets().list(childAsset);
            if (sub != null && sub.length > 0) {
                copyAssetTree(ctx, childAsset, child);
                continue;
            }
            File parent = child.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("无法创建目录 " + parent);
            }
            try (InputStream in = new BufferedInputStream(ctx.getAssets().open(childAsset), 1 << 16);
                 OutputStream out = new FileOutputStream(child)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteTree(k);
            }
        }
        f.delete();
    }

    // ------------------------------------------------------------------
    // 回滚
    // ------------------------------------------------------------------

    /**
     * 把 {@code liba2acore.so.bak} 换回来并重启。
     *
     * @return 空串表示成功
     */
    static String rollbackKernel(Context ctx) {
        File core = kernel(ctx);
        File bak = new File(core.getParentFile(), core.getName() + ".bak");
        if (!bak.isFile() || bak.length() < 1024 * 1024) {
            return "没有可用的备份（.bak 不存在或太小）";
        }
        try {
            stop(ctx);
            Thread.sleep(1000);
            File tmp = new File(core.getParentFile(), core.getName() + ".rollback");
            android.system.Os.rename(bak.getAbsolutePath(), tmp.getAbsolutePath());
            core.delete();
            android.system.Os.rename(tmp.getAbsolutePath(), core.getAbsolutePath());
            start(ctx);
            return "";
        } catch (Throwable t) {
            return t.getMessage() == null ? t.toString() : t.getMessage();
        }
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------

    private static void createChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                ctx.getString(R.string.a2a_channel), NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private static Notification notification(Context ctx, int textRes) {
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL)
                : new Notification.Builder(ctx);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0,
                new Intent(ctx, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.setContentTitle(ctx.getString(R.string.app_name))
                .setContentText(ctx.getString(textRes))
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }

    static void postState(Context ctx, int textRes) {
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, notification(ctx, textRes));
            }
        } catch (Throwable ignored) {
        }
    }
}
