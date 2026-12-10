package com.agent2api.local;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 签到站的任务执行记录（本地，按天）。
 *
 * <p>记录「哪个账号、什么时候、做了什么任务、成功没有、拿到多少奖励」，
 * 用于「任务积分明细」页。只保留最近 3 天，避免无限增长。
 */
final class WbLog {

    private static final int KEEP_DAYS = 3;

    static final class Item {
        String account, task, time;
        boolean ok;
        int reward;
    }

    private WbLog() {
    }

    private static String key() {
        return "day";
    }

    static void add(Context ctx, String account, String task, boolean ok, int reward) {
        try {
            JSONArray old = read(ctx);
            JSONObject o = new JSONObject();
            o.put("day", today());
            o.put("ts", System.currentTimeMillis());
            o.put("account", account == null ? "" : account);
            o.put("task", task == null ? "" : task);
            o.put("ok", ok);
            o.put("reward", reward);
            JSONArray arr = new JSONArray();
            arr.put(o);
            for (int i = 0; i < old.length() && i < 400; i++) {
                arr.put(old.get(i));
            }
            Prefs.setWbLog(ctx, arr.toString());
        } catch (Throwable ignored) {
        }
    }

    static List<Item> today(Context ctx) {
        List<Item> out = new ArrayList<Item>();
        String d = today();
        JSONArray arr = read(ctx);
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.getDefault());
        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = arr.getJSONObject(i);
                if (!d.equals(o.optString("day", ""))) {
                    continue;
                }
                Item it = new Item();
                it.account = o.optString("account", "");
                it.task = o.optString("task", "");
                it.ok = o.optBoolean("ok", false);
                it.reward = o.optInt("reward", 0);
                it.time = f.format(new Date(o.optLong("ts", 0)));
                out.add(it);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 今天是否已经成功做过某个任务（用于自动模式判重）。 */
    static boolean doneToday(Context ctx, String account, String task) {
        String d = today();
        JSONArray arr = read(ctx);
        for (int i = 0; i < arr.length(); i++) {
            try {
                JSONObject o = arr.getJSONObject(i);
                if (d.equals(o.optString("day", ""))
                        && account.equals(o.optString("account", ""))
                        && task.equals(o.optString("task", ""))
                        && o.optBoolean("ok", false)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static JSONArray read(Context ctx) {
        try {
            String s = Prefs.wbLog(ctx);
            if (s == null || s.isEmpty()) {
                return new JSONArray();
            }
            return new JSONArray(s);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }
}
