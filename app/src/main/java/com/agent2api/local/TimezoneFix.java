package com.agent2api.local;

import android.content.Context;

import org.json.JSONObject;

import java.util.TimeZone;

/**
 * 时区自愈：把系统时区写进 magpie 的 settings.timeZone。
 *
 * <p>为什么需要：magpie 的 settings 里有个独立的 {@code timeZone} 字段，它<b>不读</b>
 * {@code TZ} 环境变量。这个字段为空时，它算"今天"会整体偏掉 8 小时
 * （实测 since 返回 {@code 00:00:00-01:00}，也就是北京时间 09:00 起），
 * 用量趋势的小时轴、今天/7天/30天 的统计窗口全跟着错位。
 *
 * <p>修法：网关就绪后读一次 settings，只有 timeZone 为空才写一次
 * {@code {timeZone: 系统时区, dayStart: 原值}}，写完记 Prefs 标记不再碰。
 * <b>注意 POST /api/settings 是全量覆盖</b>，不带 dayStart 会把它重置成 0，
 * 所以必须把读到的原值一起回传。
 */
final class TimezoneFix {

    private TimezoneFix() {
    }

    static void ensureAsync(final Context ctx) {
        if (Prefs.tzFixed(ctx)) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    fix(ctx);
                } catch (Throwable e) {
                    AppTrace.add("tz", "注入失败 " + e.getClass().getSimpleName());
                }
            }
        }, "magpie-tzfix");
        t.setDaemon(true);
        t.start();
    }

    private static void fix(Context ctx) {
        MagpieApi.Result st = MagpieApi.stateLast(ctx);
        if (!st.ok() || st.json() == null) {
            return;
        }
        JSONObject settings = st.json().optJSONObject("settings");
        String cur = settings == null ? "" : settings.optString("timeZone", "");
        if (cur != null && !cur.isEmpty()) {
            // 已经有值（可能是用户自己设的），尊重，不覆盖
            Prefs.setTzFixed(ctx, true);
            return;
        }
        String id = systemZoneId();
        if (id == null) {
            AppTrace.add("tz", "系统时区不是 IANA 格式，跳过");
            return;
        }
        int dayStart = settings == null ? 0 : settings.optInt("dayStart", 0);
        try {
            JSONObject body = new JSONObject();
            body.put("timeZone", id);
            body.put("dayStart", dayStart);
            MagpieApi.Result r = MagpieApi.post(ctx, "/api/settings", body.toString(), 15000);
            if (r.ok()) {
                Prefs.setTzFixed(ctx, true);
                AppTrace.add("tz", "已写入 timeZone=" + id + " dayStart=" + dayStart);
            } else {
                AppTrace.add("tz", "写入被拒 " + r.why());
            }
        } catch (Throwable e) {
            AppTrace.add("tz", "构造请求失败 " + e.getClass().getSimpleName());
        }
    }

    /** 取系统时区的 IANA id（magpie 用 Go 的 LoadLocation，只认 Asia/Shanghai 这类）。 */
    private static String systemZoneId() {
        try {
            String id = TimeZone.getDefault().getID();
            // GMT+08:00 这种 Go 不认，跳过（避免写进去更糟）
            if (id == null || id.isEmpty() || id.startsWith("GMT") || id.startsWith("UTC")) {
                return null;
            }
            return id.indexOf('/') > 0 ? id : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
