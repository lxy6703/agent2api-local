package com.agent2api.local;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

/**
 * 壳的「允许局域网访问」与 magpie 自己的 {@code settings.LAN} 对齐。
 *
 * <p>壳这一侧 {@link Prefs#lan} 决定启动子进程的 {@code MAGPIE_ADDR}；magpie 那一侧
 * 的 {@code settings.json → lan} 决定它要不要对外服务、并生成默认网关密钥。这个类把
 * 壳当成一个开关，写的时候两处一起写。
 *
 * <p>三个关键点（对应线上报障）：
 * <ul>
 *   <li><b>密钥缺失要补</b>：开启时若没有可用密钥（从没生成 / 已被撤销 sk-magpie-revoked-）
 *       就传 {@code newKey:true} 让 magpie 重新生成；有则 {@code newKey:false}（别每次换，避免踢掉已配对远端）。</li>
 *   <li><b>失败重试</b>：POST 失败按 1s/3s/8s 指数退避重试 3 次，仍失败标记「待同步」。</li>
 *   <li><b>壳的意图优先</b>：{@link #hasPending()} 为真时，设置页不该用 magpie 旧值回写壳。</li>
 * </ul>
 */
final class LanSync {

    private static final String TAG = "MagpieLan";

    /** 串行执行器：所有对 magpie 的局域网写请求都在这一条线程里排队，避免快速 on→off 乱序。 */
    private static final java.util.concurrent.ScheduledExecutorService SERIAL =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "magpie-lan-set");
                t.setDaemon(true);
                return t;
            });
    /** 最近一次想要的开关值（去抖：同一时刻多次切换只发最后一次）。 */
    private static volatile boolean latest;
    /** 是否已有一个待发的去抖任务。 */
    private static volatile boolean pending;
    /** 是否有「尚未成功同步到 magpie」的意图（失败/在途都为 true）。 */
    private static volatile boolean dirty;
    /** 最近一次用户拨动开关的时间戳（30s 内以壳为准，不被 magpie 旧值回写）。 */
    private static volatile long lastUserActionAt;

    private LanSync() {
    }

    /**
     * 读 magpie 现在的 {@code settings.LAN}。
     *
     * @return true/false；网关没起来或读不到时返回 null（调用方别据此改状态）
     */
    static Boolean current(Context ctx) {
        MagpieApi.Result r = MagpieApi.get(ctx, "/api/settings?last=1",
                MagpieApi.CONNECT_MS, MagpieApi.READ_MS);
        if (!r.ok()) {
            return null;
        }
        JSONObject o = r.json();
        if (o == null) {
            return null;
        }
        // settings.LAN 带 omitempty：关着的时候字段根本不在 JSON 里
        return o.optBoolean("lan", false);
    }

    /** 壳是否有「待同步到 magpie」的意图：有就不该被 magpie 旧值覆盖（设置页据此决定方向）。 */
    static boolean hasPending() {
        return dirty || (System.currentTimeMillis() - lastUserActionAt < 30_000L);
    }

    /**
     * 用户在壳里拨了开关：先落壳这一侧（下次启动生效），再异步写 magpie 那一侧
     * （立刻生效；没有可用密钥且要开启时生成新的）。
     */
    static void set(final Context ctx, final boolean on) {
        Prefs.setLan(ctx, on);
        latest = on;
        dirty = true;
        lastUserActionAt = System.currentTimeMillis();
        synchronized (LanSync.class) {
            if (pending) {
                return; // 已有一次待发：同刻多次切换只发最后一次
            }
            pending = true;
        }
        final Context app = ctx.getApplicationContext();
        SERIAL.schedule(() -> {
            synchronized (LanSync.class) {
                pending = false;
            }
            postLan(app, latest);
        }, 150, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 网关就绪后调一次：把壳里的值推给 magpie（幂等，值一样就不发请求）。
     * 开关有可能是在网关没起来时拨的（那时 POST 会失败），这里补一次；失败会走重试。
     */
    static void pushIfNeeded(final Context ctx) {
        final boolean want = Prefs.lan(ctx);
        final Context app = ctx.getApplicationContext();
        SERIAL.execute(() -> {
            Boolean now = current(app);
            if (now == null) {
                return;
            }
            if (now == want) {
                dirty = false;
                return;
            }
            Log.i(TAG, "网关就绪对齐局域网 now=" + now + " want=" + want);
            postLan(app, want);
        });
    }

    /**
     * 把 {@code want} 同步到 magpie：没有可用密钥且要开启时 {@code newKey:true}；
     * 失败按 1s/3s/8s 指数退避重试 3 次（共最多 4 次请求），全部失败标记「待同步」。
     */
    private static boolean postLan(Context app, boolean want) {
        final boolean newKey = want && !LanInfo.hasUsableLanKey(app);
        Boolean before = null;
        try {
            before = current(app);
        } catch (Throwable ignored) {
        }
        final long[] delays = {1000L, 3000L, 8000L};
        for (int attempt = 0; attempt <= delays.length; attempt++) {
            try {
                String body = "{\"on\":" + want + ",\"newKey\":" + newKey + "}";
                MagpieApi.Result r = MagpieApi.post(app, "/api/settings/lan", body, MagpieApi.WRITE_MS);
                if (r.ok()) {
                    dirty = false;
                    Log.i(TAG, "局域网同步成功 want=" + want
                            + " magpieBefore=" + before + " newKey=" + newKey);
                    AppTrace.add("lan", "sync ok want=" + want + " before=" + before + " newKey=" + newKey);
                    return true;
                }
                Log.w(TAG, "局域网同步失败(第" + (attempt + 1) + "次) want=" + want
                        + " magpieBefore=" + before + " newKey=" + newKey + " err=" + r.why());
            } catch (Exception e) {
                Log.w(TAG, "局域网同步异常(第" + (attempt + 1) + "次)：" + e.getMessage());
            }
            if (attempt < delays.length) {
                try {
                    Thread.sleep(delays[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        dirty = true;
        Log.w(TAG, "局域网同步重试 3 次仍失败，标记待同步（网关就绪/进设置页会再补）");
        AppTrace.add("lan", "sync FAIL want=" + want + " newKey=" + newKey + " (will retry later)");
        return false;
    }
}
