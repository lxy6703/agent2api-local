package com.agent2api.local;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 「概览/用量」本地轻量缓存：把上次成功的 usage（及用量页第一页请求）JSON 原文
 * 存成文件，打开页面先画上次的数、后台再更新。只存字符串，不塞 SharedPreferences。
 */
final class UsageCache {

    private UsageCache() {
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getCacheDir(), "usage-cache");
        if (!d.isDirectory()) {
            d.mkdirs();
        }
        return d;
    }

    private static String fileName(String key) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] b = md.digest((key == null ? "" : key).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) {
                sb.append(Character.forDigit((x >> 4) & 0xf, 16));
                sb.append(Character.forDigit(x & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "k" + Integer.toHexString((key == null ? "" : key).hashCode());
        }
    }

    /** 读缓存字符串；读不到/损坏返回 null。 */
    static String get(Context ctx, String key) {
        try {
            File f = new File(dir(ctx), fileName(key));
            if (!f.isFile() || f.length() <= 0 || f.length() > 4 * 1024 * 1024) {
                return null;
            }
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[8192];
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** 写缓存（临时文件 + rename，避免半截）；失败静默。 */
    static void put(Context ctx, String key, String json) {
        if (json == null) {
            return;
        }
        try {
            File f = new File(dir(ctx), fileName(key));
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            OutputStream out = new FileOutputStream(tmp);
            try {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }
}
