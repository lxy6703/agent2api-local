package com.agent2api.local;

import android.app.Dialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 「签到状态检查」面板：列出能签到的供应商，今天未签的醒目显示，支持单条/全部补签。
 * 只补「今天」这一签（上游不接受补历史）。
 */
final class CheckinPanel {

    private CheckinPanel() {
    }

    static void show(final NativeHome host) {
        final Ui ui = host.ui;
        final Dialog dlg = new Dialog(host, R.style.Theme_Magpie_Sheet);
        LinearLayout root = new LinearLayout(host);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ui.dialogBg());
        root.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));

        TextView title = ui.text("签到状态检查", 17, M3.ON_SURFACE, true);
        root.addView(title);
        final LinearLayout summaryBox = ui.column();
        root.addView(summaryBox);

        final LinearLayout listBox = ui.column();
        ScrollView sc = new ScrollView(host);
        sc.setVerticalScrollBarEnabled(false);
        sc.addView(listBox, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(360)));

        TextView note = ui.text("说明：只能补「今天」这一签；之前漏掉的上游不接受补签。",
                11, M3.ON_SURFACE_VARIANT, false);
        note.setPadding(0, ui.dp(8), 0, 0);
        root.addView(note);

        dlg.setContentView(root);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            android.util.DisplayMetrics dm = host.getResources().getDisplayMetrics();
            w.setLayout(Math.max(ui.dp(260), dm.widthPixels - ui.dp(48)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        dlg.show();

        final JSONObject[] stateRef = {null};
        final JSONObject[] provRef = {null};
        final Map<String, String> errs = new java.util.LinkedHashMap<>();
        final Runnable[] renderRef = new Runnable[1];

        listBox.addView(ui.text("正在读取…", 12, M3.ON_SURFACE_VARIANT, false));

        renderRef[0] = () -> {
            try {
                listBox.removeAllViews();
                summaryBox.removeAllViews();
                JSONObject state = stateRef[0];
                if (state == null) {
                    listBox.addView(ui.text("读不到签到状态。", 12, M3.ON_SURFACE_VARIANT, false));
                    return;
                }
                List<String> pids = collectPids(state, provRef[0]);
                int due = 0, done = 0, off = 0;
                for (String pid : pids) {
                    String st = safeStatus(state, pid);
                    if (isOff(state, pid)) {
                        off++;
                    } else if ("done".equals(st)) {
                        done++;
                    } else if (actionable(st) && Checkins.hasAccounts(state, pid)) {
                        due++;
                    }
                }
                // 顶部汇总 + 全部补签
                LinearLayout srow = new LinearLayout(host);
                srow.setOrientation(LinearLayout.HORIZONTAL);
                srow.setGravity(Gravity.CENTER_VERTICAL);
                TextView sum = ui.text("今天未签 " + due + " 家 · 已签 " + done + " 家 · 已停用 " + off + " 家",
                        12, M3.ON_SURFACE_VARIANT, false);
                srow.addView(sum, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                final int fdue = due;
                LinearLayout allBtn = ui.actionButton(0, "全部补签", 0, true);
                allBtn.setOnClickListener(v -> {
                    if (fdue <= 0) {
                        return;
                    }
                    allBtn.setEnabled(false);
                    ui.setActionEnabled(allBtn, false);
                    new Thread(() -> {
                        int ok = 0, bad = 0;
                        List<String> duePids = new ArrayList<>();
                        JSONObject st0 = stateRef[0];
                        for (String pid : collectPids(st0, provRef[0])) {
                            if (!isOff(st0, pid) && actionable(safeStatus(st0, pid))
                                    && Checkins.hasAccounts(st0, pid)) {
                                duePids.add(pid);
                            }
                        }
                        for (String pid : duePids) {
                            JSONObject[] out = {stateRef[0]};
                            String err = Checkins.checkinNow(host, pid, out);
                            if (err == null) {
                                ok++;
                                stateRef[0] = out[0];
                            } else {
                                bad++;
                                errs.put(pid, err);
                                AppTrace.add("ui", "checkin all " + pid + " !! " + err);
                            }
                        }
                        final int fo = ok, fb = bad;
                        host.post(() -> {
                            renderRef[0].run();
                            android.widget.Toast.makeText(host, "成功 " + fo + " 家，失败 " + fb + " 家",
                                    android.widget.Toast.LENGTH_LONG).show();
                        });
                    }, "magpie-checkin-all").start();
                });
                srow.addView(allBtn);
                summaryBox.addView(srow);

                if (pids.isEmpty()) {
                    listBox.addView(ui.text("没有可签到的供应商。", 12, M3.ON_SURFACE_VARIANT, false));
                    return;
                }

                for (final String pid : pids) {
                    try {
                        listBox.addView(buildRow(host, ui, state, provRef[0], pid, errs, renderRef,
                                stateRef));
                    } catch (Throwable t) {
                        AppTrace.add("ui", "checkin row " + pid + " !! " + t.getClass().getSimpleName());
                    }
                }
            } catch (Throwable t) {
                AppTrace.add("ui", "checkin render !! " + t.getClass().getSimpleName());
            }
        };

        host.bg(() -> {
            try {
                MagpieApi.Result st = MagpieApi.stateLast(host);
                if (!st.ok() || st.json() == null) {
                    host.post(() -> {
                        listBox.removeAllViews();
                        summaryBox.removeAllViews();
                        listBox.addView(ui.text("网关未运行，先启动网关。", 12,
                                M3.ON_SURFACE_VARIANT, false));
                    });
                    return;
                }
                MagpieApi.Result pr = MagpieApi.providersLast(host);
                final JSONObject state = st.json();
                disk = Checkins.diskRecords(host);
                final JSONObject prov = pr.ok() ? pr.json() : null;
                host.post(() -> {
                    stateRef[0] = state;
                    provRef[0] = prov;
                    renderRef[0].run();
                });
            } catch (Throwable t) {
                AppTrace.add("ui", "checkin load !! " + t.getClass().getSimpleName());
                host.post(() -> {
                    listBox.removeAllViews();
                    listBox.addView(ui.text("读取失败。", 12, M3.ON_SURFACE_VARIANT, false));
                });
            }
        });
    }

    private static View buildRow(final NativeHome host, final Ui ui, JSONObject state,
                                 JSONObject prov, final String pid, final Map<String, String> errs,
                                 final Runnable[] renderRef, final JSONObject[] stateRef) {
        LinearLayout item = ui.column();
        item.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        item.setPadding(0, ui.dp(6), 0, ui.dp(6));

        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        item.addView(row);

        String name = displayName(pid, prov);
        TextView nameView = ui.text(name, 13, M3.ON_SURFACE, true);
        nameView.setSingleLine(true);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(nameView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean off = isOff(state, pid);
        boolean noAcct = !Checkins.hasAccounts(state, pid);
        String st = safeStatus(state, pid);
        final String[] statusText = new String[1];
        int role = M3.ON_SURFACE_VARIANT;

        if (off) {
            statusText[0] = "已停用";
        } else if (noAcct) {
            statusText[0] = "无账号";
        } else if ("done".equals(st)) {
            String at = doneAt(state, pid);
            statusText[0] = at.isEmpty() ? "已签" : "已签 " + at;
        } else if ("due".equals(st)) {
            statusText[0] = "今天未签";
            role = M3.PRIMARY;
        } else {
            statusText[0] = "无记录 · 可补签";
        }

        final TextView statusView = ui.text(statusText[0], 12, role, false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = ui.dp(8);
        row.addView(statusView, slp);

        if (!off && !noAcct && actionable(st)) {
            final LinearLayout btn = ui.actionButton(0, "补签", 0, true);
            btn.setOnClickListener(v -> {
                ui.setActionEnabled(btn, false);
                host.bg(() -> {
                    JSONObject[] out = {stateRef[0]};
                    String err = Checkins.checkinNow(host, pid, out);
                    host.post(() -> {
                        if (err == null) {
                            stateRef[0] = out[0];
                            errs.remove(pid);
                            android.widget.Toast.makeText(host, "已补签",
                                    android.widget.Toast.LENGTH_SHORT).show();
                        } else {
                            errs.put(pid, err);
                            AppTrace.add("ui", "checkin " + pid + " !! " + err);
                        }
                        renderRef[0].run();
                    });
                });
            });
            row.addView(btn);
        }

        String err = errs.get(pid);
        if (err != null && !err.isEmpty()) {
            TextView e = ui.text(err, 11, M3.ERROR, false);
            e.setPadding(0, ui.dp(2), 0, 0);
            item.addView(e);
        }
        return item;
    }

    private static List<String> collectPids(JSONObject state, JSONObject prov) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        try {
            for (String[] b : Checkins.BUILTIN) {
                set.add(b[0]);
            }
            JSONArray ps = state.optJSONArray("checkinPlugins");
            if (ps != null) {
                for (int i = 0; i < ps.length(); i++) {
                    JSONObject p = NativeData.at(ps, i);
                    if (p != null) {
                        String id = NativeData.str(p, "id", "");
                        if (!id.isEmpty()) {
                            set.add(id);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            AppTrace.add("ui", "checkin pids !! " + t.getClass().getSimpleName());
        }
        List<String> out = new ArrayList<>();
        for (String pid : set) {
            try {
                if (Checkins.isCheckinVendor(state, pid)) {
                    out.add(pid);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String displayName(String pid, JSONObject prov) {
        for (int i = 0; i < Checkins.BUILTIN.length; i++) {
            if (Checkins.BUILTIN[i][0].equals(Checkins.vendorOf(pid))) {
                return Checkins.VENDOR_TITLES[i];
            }
        }
        if (prov != null) {
            JSONArray arr = NativeData.arr(prov, "providers");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = NativeData.at(arr, i);
                if (p != null && pid.equals(NativeData.str(p, "id", ""))) {
                    String n = NativeData.str(p, "name", "");
                    if (!n.isEmpty()) {
                        return n;
                    }
                }
            }
        }
        return pid;
    }

    /** 内核落盘的签到记录（plugin-checkin.json）；做成「今天谁签了」的唯一可信来源 */
    private static JSONObject disk = null;

    /** 未签或没记录都允许补一次（记录缺失时给用户自救入口） */
    private static boolean actionable(String st) {
        return "due".equals(st) || "none".equals(st);
    }

    private static String safeStatus(JSONObject state, String pid) {
        try {
            String d = Checkins.diskStatus(disk, pid);
            if (d != null) {
                return d;
            }
        } catch (Throwable ignored) {
        }

        try {
            return Checkins.statusOf(state, pid);
        } catch (Throwable t) {
            return "none";
        }
    }

    /** 今天已签的时间（尽力取；取不到返回空串）。 */
    private static String doneAt(JSONObject state, String pid) {
        try {
            String da = Checkins.diskAt(disk, pid);
            if (da != null && !da.isEmpty()) {
                return da;
            }
            String vendor = Checkins.vendorOf(pid);
            String api = Checkins.builtinApi(vendor);
            String today = Checkins.todayBeijing();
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
                    String id = vendor.substring("plugin:".length());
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
                return "";
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = NativeData.at(arr, i);
                if (c == null) {
                    continue;
                }
                if (today.equals(NativeData.str(c, "day", ""))
                        && !"failed".equals(NativeData.str(c, "outcome", ""))
                        && !NativeData.flag(c, "again")) {
                    String at = NativeData.str(c, "at", "");
                    if (at.isEmpty()) {
                        return "";
                    }
                    return at.indexOf('T') > 0 ? NativeData.clock(at) : at;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** settings.checkinOff 命中 vendor|account（JSONObject 键或数组字符串）。 */
    private static boolean isOff(JSONObject state, String pid) {
        try {
            JSONObject st = state.optJSONObject("settings");
            if (st == null) {
                return false;
            }
            String vendor = Checkins.vendorOf(pid);
            Object off = st.opt("checkinOff");
            if (off instanceof JSONObject) {
                JSONObject o = (JSONObject) off;
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (k.startsWith(vendor + "|") && o.optBoolean(k, false)) {
                        return true;
                    }
                }
            } else if (off instanceof JSONArray) {
                JSONArray a = (JSONArray) off;
                for (int i = 0; i < a.length(); i++) {
                    if (String.valueOf(a.opt(i)).startsWith(vendor + "|")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
