package com.agent2api.local;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/**
 * App 侧内存环形轨迹：给诊断包补「请求 / 代理 / 渲染」的运行足迹。
 *
 * <p>最近 {@link #MAX} 条，每条 = 时间戳 + tag + 文本；线程安全（synchronized）。
 * 写入与导出时都会脱敏：{@code k=} / {@code key=} 的值、{@code Bearer} token 一律替换成 {@code ***}。
 * 诊断包（DiagServer /pack）取 {@link #dump()} 拼成多行文本，方便看 App 端到底有没有请求失败、
 * 慢在哪、渲染有没有抛异常。
 */
final class AppTrace {

    private static final int MAX = 200;
    private static final Deque<String> BUF = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private AppTrace() {
    }

    /** 记一条轨迹。tag 如 api/proxy/render；msg 会在写入前脱敏。 */
    static void add(String tag, String msg) {
        synchronized (BUF) {
            String line = FMT.format(new Date()) + " [" + (tag == null ? "" : tag) + "] " + sanitize(msg);
            if (BUF.size() >= MAX) {
                BUF.removeFirst();
            }
            BUF.addLast(line);
        }
    }

    /** 最近若干条拼成多行文本（已脱敏）。 */
    static String dump() {
        StringBuilder sb = new StringBuilder();
        synchronized (BUF) {
            for (String s : BUF) {
                sb.append(sanitize(s)).append('\n');
            }
        }
        return sb.toString();
    }

    /** 计时起点（配合 {@link #msSince}）。 */
    static long mark() {
        return System.nanoTime();
    }

    /** 距 mark() 过去了多少毫秒。 */
    static long msSince(long t0) {
        return (System.nanoTime() - t0) / 1_000_000L;
    }

    /** 脱敏：{@code ?k=} / {@code &key=} 的值、Bearer token 一律 ***。 */
    static String sanitize(String s) {
        if (s == null) {
            return "";
        }
        String out = s.replaceAll("(?i)([?&](?:k|key)=)[^&\\s\"']+", "$1***");
        out = out.replaceAll("(?i)(bearer\\s+)[^\\s,\"']+", "$1***");
        return out;
    }
}
