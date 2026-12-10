package com.agent2api.local;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 缓存清理：把 magpie 攒下来但已经不用的东西删掉。
 *
 * <p>为什么需要：magpie 自己的 cache 目录从不清理，实测在手机上能长到 350 MB+。
 * 里面主要是：
 * <ul>
 *   <li>{@code bun/<旧版本>/} —— Bun 升级后旧版本整个目录留着，每个约 108 MB</li>
 *   <li>{@code update/<hash>/} —— 内核更新包下载完的残留，几十 MB</li>
 *   <li>{@code astrlink-guard/<hash>/} —— 脱敏模型文件，关掉脱敏后仍在</li>
 *   <li>{@code models.json}、{@code plugin-github.json} —— 可重新下载的索引</li>
 * </ul>
 *
 * <p>这些都是**可再生**的：删了 magpie 下次用到会重新下载/重建。
 * 不碰 {@code data/} 下的配置、日志、使用记录。
 *
 * <p>面板分三块：当前占用、可清理项（带大小）、清理按钮。
 */
final class CacheCleaner {

    private static final String TAG = "MagpieCache";
    private static final String PREF = "cache_cleaner";
    private static final String KEY_INTERVAL_DAYS = "interval_days";   // 0=关
    private static final String KEY_LAST_RUN = "last_run";

    private CacheCleaner() {
    }

    // ==================================================================
    // 定时清理
    // ==================================================================

    /** 自动清理间隔（天），0=关。 */
    static int intervalDays(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getInt(KEY_INTERVAL_DAYS, 0);
    }

    static void setIntervalDays(Context ctx, int days) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putInt(KEY_INTERVAL_DAYS, days).apply();
    }

    /** 上次自动清理时间（毫秒），0=从没跑过。 */
    static long lastRun(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_LAST_RUN, 0);
    }

    /**
     * 网关起来后调一次：到点了就静默清一轮「可再生」项（索引/残留/旧 Bun），
     * 不动生成的图/视频（可能唯一副本）。清完记时间。
     *
     * @return 实际清理的项数；-1=没到时间或功能关着
     */
    static int autoCleanIfDue(Context ctx) {
        int days = intervalDays(ctx);
        if (days <= 0) {
            return -1;
        }
        long last = lastRun(ctx);
        long now = System.currentTimeMillis();
        if (last != 0 && now - last < days * 86_400_000L) {
            return -1;
        }
        List<Target> ts = targets(ctx, -1);
        // 双保险：bun 当前版本读不到时，绝不自动删任何 bun 目录。
        String bunCurrent = readBunCurrent(new File(cacheRoot(ctx), "bun"));
        int n = 0;
        long freed = 0;
        for (Target t : ts) {
            // 定时清理只清 kind=0 的可再生项，绝不自动动 usage/脱敏历史
            if (t.kind != 0) {
                continue;
            }
            // 只清可再生类：自动清理不碰生成的图/视频和识图缓存（损失不可逆）
            if (t.label.startsWith("生成图") || t.label.startsWith("识图缓存")) {
                continue;
            }
            if (t.label.startsWith("旧版 Bun") && bunCurrent.isEmpty()) {
                continue;
            }
            long sz = sizeOf(t.path);
            delete(t.path);
            if (!t.path.exists()) {
                freed += sz;
                n++;
            }
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putLong(KEY_LAST_RUN, now).apply();
        android.util.Log.i(TAG, "定时清理: " + n + " 项, 释放 " + human(freed));
        return n;
    }

    // ==================================================================
    // 清什么
    // ==================================================================

    /** 一个可清理的目标。 */
    private static final class Target {
        final String label;
        final String note;
        final File path;
        /** 是否「整目录删」，false 表示删单个文件。 */
        final boolean dir;
        /** 0=整删（原逻辑）；1=用量流水按天裁剪；2=脱敏日文件按天清理。 */
        final int kind;
        /** kind 1/2 用：保留最近多少天（0=全部，不清理）。 */
        final int keepDays;
        /** 算出来之前是 -1。 */
        long size = -1;
        /** 勾选状态（UI 用，默认全选）。 */
        boolean selected = true;

        Target(String label, String note, File path, boolean dir) {
            this(label, note, path, dir, 0, 0);
        }

        Target(String label, String note, File path, boolean dir, int kind, int keepDays) {
            this.label = label;
            this.note = note;
            this.path = path;
            this.dir = dir;
            this.kind = kind;
            this.keepDays = keepDays;
        }
    }

    /** magpie 的 cache 根：filesDir/magpie/data/cache。 */
    private static File cacheRoot(Context ctx) {
        return new File(GatewayService.dataDir(ctx), "cache");
    }

    /**
     * 列出所有可清理项。每次都重新扫，因为 Bun 版本号会变。
     */
    private static List<Target> targets(Context ctx, int keepDays) {
        File root = cacheRoot(ctx);
        List<Target> out = new ArrayList<>();

        // 1. Bun：只留 state.json 里 current 那个版本，其余全算垃圾
        //    注意：current 为空（state.json 缺失/解析失败）时整轮跳过 bun 清理——
        //    此时无法判断哪个是“当前运行时”，任何目录都不能当旧版删，否则会误删
        //    正在使用的 Bun（不可逆，magpie 直接起不来）。
        File bunRoot = new File(root, "bun");
        String current = readBunCurrent(bunRoot);
        File[] buns = bunRoot.listFiles();
        if (buns != null && !current.isEmpty()) {
            for (File d : buns) {
                if (!d.isDirectory()) {
                    continue;
                }
                if (d.getName().equals(current) || d.getName().equals("install-cache")) {
                    continue;
                }
                out.add(new Target("旧版 Bun " + d.getName(),
                        "升级后留下的旧运行时，当前用的是 " + current, d, true));
            }
        }

        // 2. update：内核更新包残留
        File update = new File(root, "update");
        File[] ups = update.listFiles();
        if (ups != null) {
            for (File d : ups) {
                out.add(new Target("更新包残留 " + d.getName(),
                        "内核/壳更新下载后没删的临时文件", d, true));
            }
        }

        // 3. astrlink-guard：脱敏模型（关掉脱敏就没用了）
        File guard = new File(root, "astrlink-guard");
        File[] gs = guard.listFiles();
        if (gs != null) {
            for (File d : gs) {
                if (d.getName().startsWith("found-")) {
                    continue; // 这个很小，留着
                }
                out.add(new Target("脱敏模型 " + d.getName(),
                        "关闭脱敏后不再使用；再开会在设置里重新下载", d, d.isDirectory()));
            }
        }

        // 4. 可重建的索引/缓存文件
        String[][] files = {
                {"models.json", "模型目录", "magpie 会重新拉一次"},
                {"plugin-github.json", "插件 GitHub 索引", "magpie 会重新拉一次"},
                {"plugin-npm.json", "插件 npm 索引", "magpie 会重新拉一次"},
                {"labs.json", "实验室数据", "magpie 会重新拉一次"},
                {"page-v1.json", "用量页快照", "打开用量页时重建"},
                {"log-v1.bin", "用量日志索引", "从 usage.jsonl 重建，可能慢几秒"},
        };
        for (String[] f : files) {
            File p = new File(root, f[0]);
            if (p.exists() && p.isFile()) {
                out.add(new Target(f[1], f[0] + " · " + f[2], p, false));
            }
        }

        // 5. 生成的图片/视频（AI 画的，永久保存没有任何自动清理）
        File home = GatewayService.homeDir(ctx);
        String[][] genDirs = {
                {"generated-images", "AI 生成的图片 · Agent 工作目录下"},
                {"generated-videos", "AI 生成的视频 · Agent 工作目录下"},
        };
        for (String[] g : genDirs) {
            File d = new File(home, g[0]);
            if (d.isDirectory()) {
                out.add(new Target("生成图 " + g[0].replace("generated-", ""),
                        g[1] + " · 厂商 URL 过期后这些是唯一副本，删前想清楚", d, true));
            }
        }
        // ~/Pictures/Magpie（Agent 在 HOME 根跑时的兜底目录）
        File pics = new File(home, "Pictures/Magpie");
        if (pics.isDirectory()) {
            out.add(new Target("生成图 Pictures/Magpie",
                    "Agent 在 HOME 根目录跑时的图片兜底目录", pics, true));
        }

        // 6. 插件工作目录（plugin-work，一般很小但可能残留）
        File pw = new File(root.getParentFile(), "plugin-work");
        if (pw.isDirectory()) {
            long sz = sizeOf(pw);
            if (sz > 1024 * 1024) { // 超过 1MB 才列
                out.add(new Target("插件工作目录",
                        "插件运行时的临时工作区 · 超过 1MB 才列出", pw, true));
            }
        }

        // 7. 图标缓存（icons 目录会随供应商数量增长）
        File icons = new File(root.getParentFile(), "icons");
        if (icons.isDirectory()) {
            long sz = sizeOf(icons);
            if (sz > 5 * 1024 * 1024) { // 超过 5MB 才列
                out.add(new Target("图标缓存",
                        "供应商图标 · 清了会重新拉，超过 5MB 才列出", icons, true));
            }
        }

        // 8. vision 缓存（识图缓存，会一直增长）
        File vc = new File(root.getParentFile(), "vision-cache.jsonl");
        if (vc.isFile()) {
            long sz = vc.length();
            if (sz > 1024 * 1024) { // 超过 1MB 才列
                out.add(new Target("识图缓存",
                        "图片识别结果缓存 · 清了下次识图重新算，超过 1MB 才列出", vc, false));
            }
        }

        // 9. 按时间清理：用量流水 / 脱敏日文件（keepDays<0 表示不参与，如定时清理）
        if (keepDays > 0) {
            File usageFile = new File(GatewayService.dataDir(ctx), "usage.jsonl");
            if (usageFile.isFile()) {
                out.add(new Target("用量记录",
                        "请求流水 · 保留最近 " + keepDays + " 天，更早的移入备份",
                        usageFile, false, 1, keepDays));
            }
            File maskingDir = new File(GatewayService.dataDir(ctx), "masking");
            if (maskingDir.isDirectory()) {
                out.add(new Target("脱敏记录", "脱敏记录 · 保留最近 " + keepDays + " 天",
                        maskingDir, true, 2, keepDays));
            }
        }

        return out;
    }

    /** 从 bun/state.json 读当前版本，读不到返回 ""。 */
    private static String readBunCurrent(File bunRoot) {
        File st = new File(bunRoot, "state.json");
        if (!st.isFile()) {
            return "";
        }
        try {
            String s = readAll(st);
            int i = s.indexOf("\"current\"");
            if (i < 0) {
                return "";
            }
            int q1 = s.indexOf('"', s.indexOf(':', i));
            if (q1 < 0) {
                return "";
            }
            int q2 = s.indexOf('"', q1 + 1);
            if (q2 < 0) {
                return "";
            }
            return s.substring(q1 + 1, q2);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(File f) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) {
                bos.write(b, 0, n);
            }
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** 递归算目录大小。 */
    private static long sizeOf(File f) {
        if (f == null || !f.exists()) {
            return 0;
        }
        if (f.isFile()) {
            return f.length();
        }
        long total = 0;
        File[] kids = f.listFiles();
        if (kids == null) {
            return 0;
        }
        for (File k : kids) {
            total += sizeOf(k);
        }
        return total;
    }

    private static void delete(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    delete(k);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double v = bytes;
        String[] u = {"KB", "MB", "GB"};
        int i = -1;
        do {
            v /= 1024;
            i++;
        } while (v >= 1024 && i < u.length - 1);
        return String.format(java.util.Locale.US, "%.1f %s", v, u[i]);
    }

    // ==================================================================
    // 面板
    // ==================================================================

    static void show(final Activity act, final Ui ui) {
        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = ui.dp(18);
        root.setPadding(pad, ui.dp(6), pad, pad);
        scroll.addView(root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- 标题 ----
        root.addView(ui.text("存储分析", 17, M3.ON_SURFACE, true));
        final TextView overview = ui.text("正在统计…", 16, M3.ON_SURFACE, true);
        overview.setPadding(0, ui.dp(6), 0, ui.dp(2));
        root.addView(overview);
        final int[] keepDays = {7};
        final Runnable[] loadRef = new Runnable[1];
        final Runnable[] reloadStorageRef = new Runnable[1];

        root.addView(ui.banner(R.drawable.ic_trash_2,
                "magpie 的缓存从不自动清理，实测能长到 350 MB 以上。"
                        + "下面这些都可以安全删掉——都是能重新下载或重建的东西，"
                        + "不会动你的配置、日志、使用记录。"));

        // ---- 一、当前占用 ----
        root.addView(ui.groupTitle(R.drawable.ic_chart_column, "当前占用"));
        final LinearLayout statusBox = ui.column();
        statusBox.setLayoutParams(ui.matchWrap(4));
        root.addView(statusBox);

        TextView refresh = ui.pill("重新扫描", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        refresh.setPadding(ui.dp(18), ui.dp(9), ui.dp(18), ui.dp(9));
        refresh.setLayoutParams(ui.matchWrap(8));
        root.addView(refresh);

        // ---- 保留最近（按时间清理用）----
        root.addView(ui.groupTitle(R.drawable.ic_clock, "保留最近"));
        final int[] keepVals = {1, 3, 7, 30, 0};
        final String[] keepLabels = {"1 天", "3 天", "7 天", "30 天", "全部"};
        final List<TextView> keepBtns = new ArrayList<>();
        final Runnable[] paintKeep = new Runnable[1];
        paintKeep[0] = () -> {
            for (int i = 0; i < keepBtns.size(); i++) {
                boolean on = keepVals[i] == keepDays[0];
                TextView b = keepBtns.get(i);
                b.setTextColor(ui.col(on ? M3.ON_PRIMARY : M3.ON_SURFACE_VARIANT));
                b.setBackground(on ? ui.round(ui.col(M3.PRIMARY), 999)
                        : ui.roundStroke(android.graphics.Color.TRANSPARENT, 999,
                        ui.col(M3.OUTLINE), 1f));
            }
        };
        LinearLayout keepRow = ui.row();
        for (int i = 0; i < keepVals.length; i++) {
            final int v = keepVals[i];
            TextView b = ui.text(keepLabels[i], 12, M3.ON_SURFACE_VARIANT, true);
            b.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
            b.setOnClickListener(x -> {
                keepDays[0] = v;
                paintKeep[0].run();
                if (loadRef[0] != null) {
                    loadRef[0].run();
                }
            });
            LinearLayout.LayoutParams lp = ui.wrap();
            lp.rightMargin = ui.dp(6);
            keepRow.addView(b, lp);
            keepBtns.add(b);
        }
        paintKeep[0].run();
        root.addView(keepRow, ui.matchWrap(10));
        TextView keepHint = ui.text("用量/脱敏记录只保留最近所选天数，更早的移入 Download 备份；「全部」则不清这两类。",
                11, M3.ON_SURFACE_VARIANT, false);
        keepHint.setLineSpacing(ui.dp(2), 1f);
        keepHint.setLayoutParams(ui.matchWrap(8));
        root.addView(keepHint);

        // ---- 二、可清理项 ----
        root.addView(ui.groupTitle(R.drawable.ic_trash_2, "可清理项"));
        final LinearLayout listBox = ui.column();
        listBox.setLayoutParams(ui.matchWrap(4));
        root.addView(listBox);

        // ---- 存储分析（目录树）----
        root.addView(ui.groupTitle(R.drawable.ic_folder_open, "存储分析"));
        final LinearLayout storageBox = ui.column();
        storageBox.setLayoutParams(ui.matchWrap(4));
        root.addView(storageBox);
        final java.util.Map<String, Long> sizeCache = new java.util.HashMap<>();
        final java.util.List<SNode>[] treeRef = new java.util.List[1];
        final TextView[] delBtnRef = new TextView[1];
        final Runnable[] renderStorage = new Runnable[1];
        renderStorage[0] = () -> {
            storageBox.removeAllViews();
            if (treeRef[0] == null) {
                storageBox.addView(ui.text("扫描中…", 11.5f, M3.ON_SURFACE_VARIANT, false));
                return;
            }
            renderStorageRows(act, ui, storageBox, treeRef[0], 0, renderStorage[0]);
            java.util.List<SNode> sel = new java.util.ArrayList<>();
            boolean[] bak = {false};
            collectSelected(treeRef[0], sel, false, bak);
            long total = 0;
            for (SNode n : sel) {
                total += n.size;
            }
            if (delBtnRef[0] != null) {
                delBtnRef[0].setText("删除选中（" + sel.size() + " 项，共 " + human(total) + "）");
            }
        };
        final Runnable[] reloadStorage = new Runnable[1];
        reloadStorage[0] = () -> {
            storageBox.removeAllViews();
            storageBox.addView(ui.text("扫描中…", 11.5f, M3.ON_SURFACE_VARIANT, false));
            new Thread(() -> {
                java.util.List<SNode> t = buildStorageTree(act, sizeCache);
                long dataS = 0, cacheS = 0;
                if (t.size() >= 3) {
                    dataS = t.get(0).size + t.get(1).size;
                    cacheS = t.get(2).size;
                }
                final long fd = dataS;
                final long fc = cacheS;
                final java.util.List<SNode> ft = t;
                act.runOnUiThread(() -> {
                    treeRef[0] = ft;
                    overview.setText("总占用 " + human(fd + fc) + "    缓存 " + human(fc)
                            + " · 数据 " + human(fd));
                    renderStorage[0].run();
                });
            }, "magpie-storage-scan").start();
        };
        TextView delBtn = ui.pill("删除选中（0 项，共 0 B）", M3.PRIMARY, M3.ON_PRIMARY);
        delBtn.setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(9));
        delBtn.setLayoutParams(ui.matchWrap(10));
        delBtnRef[0] = delBtn;
        root.addView(delBtn);
        delBtn.setOnClickListener(v -> {
            java.util.List<SNode> sel = new java.util.ArrayList<>();
            boolean[] bak = {false};
            collectSelected(treeRef[0], sel, false, bak);
            if (sel.isEmpty()) {
                android.widget.Toast.makeText(act, "先勾选要删除的项",
                        android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            long total = 0;
            for (SNode n : sel) {
                total += n.size;
            }
            String msg = "将删除 " + sel.size() + " 项，共 " + human(total)
                    + "，不可恢复（账号配置不在其中）。"
                    + (bak[0] ? "\n\n含 magpie.bak：删了就少一个内核回滚点。" : "");
            AlertDialog dd = new AlertDialog.Builder(act)
                    .setTitle("删除选中")
                    .setMessage(msg)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除", (d, w) -> new Thread(() -> {
                        long freed = 0;
                        int n = 0;
                        for (SNode node : sel) {
                            freed += deleteNode(node.file);
                            n++;
                        }
                        final long ff = freed;
                        final int fn = n;
                        act.runOnUiThread(() -> {
                            android.widget.Toast.makeText(act,
                                    "已删除 " + fn + " 项，释放 " + human(ff),
                                    android.widget.Toast.LENGTH_LONG).show();
                            sizeCache.clear();
                            reloadStorage[0].run();
                        });
                    }, "magpie-storage-del").start())
                    .create();
            styleDialog(act, ui, dd);
            dd.show();
        });
        reloadStorageRef[0] = reloadStorage[0];
        reloadStorage[0].run();

        // ---- 定时清理 ----
        root.addView(ui.groupTitle(R.drawable.ic_clock, "定时清理"));
        final android.widget.TextView autoHint = ui.text("", 11.5f,
                M3.ON_SURFACE_VARIANT, false);
        autoHint.setLineSpacing(ui.dp(2), 1f);
        autoHint.setLayoutParams(ui.matchWrap(6));
        root.addView(autoHint);

        Runnable updateAutoHint = () -> {
            int days = intervalDays(act);
            if (days <= 0) {
                autoHint.setText("当前：关闭。开启后每隔设定天数自动清一轮可再生项"
                        + "（索引/残留/旧 Bun），不碰生成的图和识图缓存。");
            } else {
                long last = lastRun(act);
                String lastS = last == 0 ? "还没跑过"
                        : new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                                .format(new java.util.Date(last));
                autoHint.setText("当前：每 " + days + " 天自动清一轮（上次 " + lastS + "）。");
            }
        };
        updateAutoHint.run();

        LinearLayout autoRow = ui.row();
        final android.widget.Switch autoSw = new android.widget.Switch(act);
        autoSw.setText("开启定时清理");
        autoSw.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13.5f));
        autoSw.setTextColor(ui.col(M3.ON_SURFACE));
        autoSw.setChecked(intervalDays(act) > 0);
        autoRow.addView(autoSw, ui.weight(1));

        final android.widget.TextView daysBtn = ui.pill(
                intervalDays(act) > 0 ? intervalDays(act) + " 天" : "间隔",
                M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        daysBtn.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        daysBtn.setOnClickListener(v -> {
            final android.widget.EditText input = new android.widget.EditText(act);
            input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            input.setHint("天数（1-90）");
            input.setText(String.valueOf(Math.max(1, intervalDays(act))));
            input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13f));
            AlertDialog dd = new AlertDialog.Builder(act)
                    .setTitle("自动清理间隔（天）")
                    .setView(input)
                    .setPositiveButton("保存", (d, w) -> {
                        try {
                            int days = Integer.parseInt(input.getText().toString().trim());
                            days = Math.max(1, Math.min(90, days));
                            setIntervalDays(act, days);
                            autoSw.setChecked(true);
                            updateAutoHint.run();
                        } catch (Exception ignored) {
                        }
                    })
                    .setNegativeButton("取消", null)
                    .create();
            styleDialog(act, ui, dd);
            dd.show();
        });
        autoRow.addView(daysBtn);
        root.addView(autoRow);
        autoSw.setOnCheckedChangeListener((b, checked) -> {
            setIntervalDays(act, checked ? 7 : 0);
            daysBtn.setText(checked ? "7 天" : "间隔");
            updateAutoHint.run();
        });

        // ---- 三、清理（勾选式）----
        root.addView(ui.groupTitle(R.drawable.ic_check, "清理"));
        TextView hint = ui.text("打勾选择要清的项，取消勾选的会保留。"
                + "清理过程中界面会卡一下，属正常。",
                12, M3.ON_SURFACE_VARIANT, false);
        hint.setLineSpacing(ui.dp(2), 1f);
        hint.setLayoutParams(ui.matchWrap(4));
        root.addView(hint);

        final TextView clean = ui.pill("清理勾选项", M3.PRIMARY_CONTAINER, M3.ON_PRIMARY_CONTAINER);
        clean.setPadding(ui.dp(18), ui.dp(9), ui.dp(18), ui.dp(9));
        clean.setLayoutParams(ui.matchWrap(10));
        root.addView(clean);

        AlertDialog dlg = new AlertDialog.Builder(act)
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        styleDialog(act, ui, dlg);
        dlg.show();

        // ---- 行为 ----
        final List<Target> liveTargets = new ArrayList<>();
        loadRef[0] = () -> {
            statusBox.removeAllViews();
            listBox.removeAllViews();
            statusBox.addView(ui.text("正在扫描…", 11.5f, M3.ON_SURFACE_VARIANT, false));

            new Thread(() -> {
                File cacheDir = cacheRoot(act);
                long total = sizeOf(cacheDir);
                List<Target> ts = targets(act, keepDays[0]);
                long junk = 0;
                for (Target t : ts) {
                    t.size = (t.kind == 0) ? sizeOf(t.path) : cleanableSize(t);
                    junk += t.size;
                }
                Collections.sort(ts, (a, b) -> Long.compare(b.size, a.size));
                synchronized (liveTargets) {
                    liveTargets.clear();
                    liveTargets.addAll(ts);
                }

                final long fTotal = total;
                final long fJunk = junk;
                final List<Target> fTs = ts;
                act.runOnUiThread(() -> {
                    statusBox.removeAllViews();
                    statusBox.addView(row(act, ui, "缓存目录总计", human(fTotal)));
                    statusBox.addView(row(act, ui, "可清理", human(fJunk)));
                    statusBox.addView(row(act, ui, "清理后剩余", human(Math.max(0, fTotal - fJunk))));

                    listBox.removeAllViews();
                    if (fTs.isEmpty()) {
                        listBox.addView(ui.text("没有可清理的东西。", 11.5f,
                                M3.ON_SURFACE_VARIANT, false));
                        clean.setEnabled(false);
                        return;
                    }
                    clean.setEnabled(true);
                    for (Target t : fTs) {
                        listBox.addView(checkableItem(act, ui, t));
                    }
                });
            }, "magpie-cache-scan").start();
        };

        refresh.setOnClickListener(v -> { loadRef[0].run(); if (reloadStorageRef[0] != null) reloadStorageRef[0].run(); });
        loadRef[0].run();

        clean.setOnClickListener(v -> {
            List<Target> picked = new ArrayList<>();
            synchronized (liveTargets) {
                for (Target t : liveTargets) {
                    if (t.selected && t.size >= 0) {
                        picked.add(t);
                    }
                }
            }
            if (picked.isEmpty()) {
                android.widget.Toast.makeText(act, "先勾选要清理的项",
                        android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            confirmClean(act, ui, dlg, loadRef[0], picked);
        });
    }

    private static void confirmClean(final Activity act, final Ui ui,
                                     final AlertDialog parent, final Runnable after,
                                     final List<Target> picked) {
        long willFree = 0;
        boolean hasKind1 = false;
        boolean hasTime = false;
        int timeDays = 0;
        for (Target t : picked) {
            willFree += t.size;
            if (t.kind == 1) {
                hasKind1 = true;
            }
            if (t.kind != 0) {
                hasTime = true;
                timeDays = Math.max(timeDays, t.keepDays);
            }
        }
        final boolean fk1 = hasKind1;
        final int ftimeDays = timeDays;
        StringBuilder msg = new StringBuilder();
        msg.append("清掉勾选的 ").append(picked.size()).append(" 项（约 ")
                .append(human(willFree)).append("）？\n\n");
        if (hasTime) {
            msg.append("用量/脱敏记录只保留最近 ").append(ftimeDays)
                    .append(" 天，更早的移入 Download 备份；清理用量会重启网关。\n\n");
        } else {
            msg.append("这些都是可再生数据。配置、日志、使用记录不受影响。\n\n");
        }
        msg.append("确认清理？");

        AlertDialog c = new AlertDialog.Builder(act)
                .setTitle("清理缓存")
                .setMessage(msg.toString())
                .setNegativeButton("取消", null)
                .setPositiveButton("清理", (d, w) -> {
                    new Thread(() -> {
                        long freed = 0;
                        int m = 0;
                        boolean backupFailed = false;
                        boolean gwNotExited = false;
                        // 需要动 usage.jsonl：先停网关并等进程退出（最多约 8s）
                        if (fk1) {
                            try {
                                GatewayService.stop(act);
                                // stop() 会把 process 置 null（isAlive 立刻 false），改用探测端口是否停止监听
                                String host = Prefs.browserHost(act);
                                int port = GatewayService.gatewayPort(act);
                                boolean exited = false;
                                for (int i = 0; i < 40; i++) {
                                    if (!GatewayService.portOpen(host, port)) {
                                        exited = true;
                                        break;
                                    }
                                    try {
                                        Thread.sleep(200);
                                    } catch (InterruptedException ignored) {
                                    }
                                }
                                if (!exited) {
                                    gwNotExited = true;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        for (Target t : picked) {
                            if (t.kind == 0) {
                                long sz = sizeOf(t.path);
                                delete(t.path);
                                if (!t.path.exists()) {
                                    freed += sz;
                                    m++;
                                }
                            } else if (t.kind == 1) {
                                long[] r = cleanUsage(act, t.keepDays);
                                freed += r[0];
                                m++;
                                if (r[1] == 0) {
                                    backupFailed = true;
                                }
                            } else if (t.kind == 2) {
                                long[] r = cleanMasking(act, t.keepDays);
                                freed += r[0];
                                m++;
                                if (r[1] == 0) {
                                    backupFailed = true;
                                }
                            }
                        }
                        if (fk1) {
                            try {
                                File root = cacheRoot(act);
                                delete(new File(root, "log-v1.bin"));
                                delete(new File(root, "page-v1.json"));
                            } catch (Throwable ignored) {
                            }
                            try {
                                delete(new File(act.getCacheDir(), "page-cache"));
                                delete(new File(act.getCacheDir(), "usage-cache"));
                            } catch (Throwable ignored) {
                            }
                            try {
                                GatewayService.restart(act);
                            } catch (Throwable ignored) {
                            }
                        }
                        final long fFreed = freed;
                        final int fN = m;
                        final boolean fBackupFailed = backupFailed;
                        final boolean fHasKind1 = fk1;
                        final boolean fGwNotExited = gwNotExited;
                        act.runOnUiThread(() -> {
                            String s = "已清理 " + fN + " 项，释放 " + human(fFreed);
                            if (fBackupFailed) {
                                s += "（备份失败，部分旧记录可能未备份）";
                            }
                            if (fHasKind1) {
                                s += "；已重启网关";
                            }
                            if (fGwNotExited) {
                                s += "（网关可能未完全退出）";
                            }
                            android.widget.Toast.makeText(act, s,
                                    android.widget.Toast.LENGTH_LONG).show();
                            if (after != null) {
                                after.run();
                            }
                        });
                    }, "magpie-cache-clean").start();
                })
                .create();
        styleDialog(act, ui, c);
        c.show();
    }

    /** 一个可清理项（带勾选框）：勾选状态写回 target.selected。 */
    private static LinearLayout checkableItem(Activity act, Ui ui, Target t) {
        LinearLayout box = item(act, ui, t.label, t.note + " · " + human(t.size));
        android.widget.CheckBox cb = new android.widget.CheckBox(act);
        cb.setChecked(t.selected);
        cb.setOnCheckedChangeListener((b, checked) -> t.selected = checked);
        // 整卡可点切换勾选
        box.setOnClickListener(v -> cb.toggle());
        LinearLayout wrap = new LinearLayout(act);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.setLayoutParams(ui.matchWrap(6));
        cb.setLayoutParams(new LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.addView(cb);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        box.setLayoutParams(clp);
        wrap.addView(box);
        return wrap;
    }

    // ==================================================================
    // 小部件
    // ==================================================================

    private static TextView sectionTitle(Activity act, Ui ui, String s) {
        TextView t = ui.text(s, 12.5f, M3.PRIMARY, true);
        t.setLayoutParams(ui.matchWrap(14));
        return t;
    }

    /** 一行「标签 —— 值」。 */
    private static LinearLayout row(Activity act, Ui ui, String label, String value) {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setLayoutParams(ui.matchWrap(4));

        TextView l = ui.text(label, 11.5f, M3.ON_SURFACE_VARIANT, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        r.addView(l, lp);

        TextView v = ui.text(value, 12, M3.ON_SURFACE, true);
        r.addView(v);
        return r;
    }

    /** 一个可清理项：标题 + 说明。 */
    private static LinearLayout item(Activity act, Ui ui, String title, String sub) {
        LinearLayout box = ui.column();
        box.setBackground(ui.roundStroke(ui.col(M3.SURFACE_CONTAINER), 12,
                ui.col(M3.OUTLINE_VARIANT), 1));
        int p = ui.dp(10);
        box.setPadding(p, p, p, p);
        box.setLayoutParams(ui.matchWrap(6));

        box.addView(ui.text(title, 12, M3.ON_SURFACE, true));
        TextView s = ui.text(sub, 10.5f, M3.ON_SURFACE_VARIANT, false);
        s.setPadding(0, ui.dp(2), 0, 0);
        box.addView(s);
        return box;
    }

    // ---- 按时间清理的辅助 ----

    /** kind 1/2 的「将清理掉的字节数」。 */
    private static long cleanableSize(Target t) {
        try {
            long cutoff = System.currentTimeMillis() - (long) t.keepDays * 86_400_000L;
            if (t.kind == 1) {
                if (!t.path.isFile()) {
                    return 0;
                }
                String all = readAll(t.path);
                long sum = 0;
                for (String line : all.split("\n")) {
                    if (line.isEmpty()) {
                        continue;
                    }
                    long ts = parseLineTime(line);
                    if (ts > 0 && ts < cutoff) {
                        sum += line.getBytes("UTF-8").length + 1;
                    }
                }
                return sum;
            } else if (t.kind == 2) {
                File[] fs = t.path.listFiles();
                if (fs == null) {
                    return 0;
                }
                long sum = 0;
                for (File f : fs) {
                    String n = f.getName();
                    if (!n.matches("\\d{4}-\\d{2}-\\d{2}\\.jsonl")) {
                        continue;
                    }
                    long day = parseDay(n);
                    if (day > 0 && day < cutoff) {
                        sum += f.length();
                    }
                }
                return sum;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    /** kind=1：裁剪 usage.jsonl 里早于 cutoff 的行，备份后原子写回。返回 {释放字节, 备份ok(1/0)}。 */
    private static long[] cleanUsage(Activity act, int keepDays) {
        long freed = 0;
        boolean backupOk = true;
        try {
            File f = new File(GatewayService.dataDir(act), "usage.jsonl");
            if (!f.isFile()) {
                return new long[]{0, 1};
            }
            long cutoff = System.currentTimeMillis() - (long) keepDays * 86_400_000L;
            StringBuilder keep = new StringBuilder();
            StringBuilder removed = new StringBuilder();
            // 逐行读，避免大文件全量进内存（OOM）
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty()) {
                        continue;
                    }
                    long ts = parseLineTime(line);
                    if (ts > 0 && ts < cutoff) {
                        removed.append(line).append('\n');
                        freed += line.getBytes("UTF-8").length + 1;
                    } else {
                        keep.append(line).append('\n');
                    }
                }
            } finally {
                br.close();
            }
            if (removed.length() > 0) {
                backupOk = backupToDownload("usage-archive", removed.toString());
            }
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            java.io.FileOutputStream o = new java.io.FileOutputStream(tmp);
            try {
                o.write(keep.toString().getBytes("UTF-8"));
            } finally {
                o.close();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
            }
        } catch (Exception e) {
            backupOk = false;
        }
        return new long[]{freed, backupOk ? 1 : 0};
    }

    /** kind=2：把 masking/ 下早于 cutoff 的 YYYY-MM-DD.jsonl 移入备份（失败则删）。返回 {释放字节, 备份ok}。 */
    private static long[] cleanMasking(Activity act, int keepDays) {
        long freed = 0;
        boolean backupOk = true;
        try {
            File dir = new File(GatewayService.dataDir(act), "masking");
            File[] fs = dir.listFiles();
            if (fs == null) {
                return new long[]{0, 1};
            }
            long cutoff = System.currentTimeMillis() - (long) keepDays * 86_400_000L;
            File bdir = new File("/sdcard/Download/magpie-backup");
            for (File f : fs) {
                if (!f.isFile()) {
                    continue;
                }
                String n = f.getName();
                if (!n.matches("\\d{4}-\\d{2}-\\d{2}\\.jsonl")) {
                    continue;
                }
                long day = parseDay(n);
                if (day <= 0 || day >= cutoff) {
                    continue;
                }
                long len = f.length();
                boolean copied = false;
                try {
                    if (!bdir.isDirectory()) {
                        bdir.mkdirs();
                    }
                    copied = copyFile(f, new File(bdir, "masking-" + n));
                } catch (Throwable ignored) {
                }
                if (copied) {
                    f.delete();   // 备份成功才删源，绝不因跨分区失败而丢记录
                } else {
                    backupOk = false;   // 备份失败：保留源文件
                }
                if (!f.exists()) {
                    freed += len;
                }
            }
        } catch (Exception e) {
            backupOk = false;
        }
        return new long[]{freed, backupOk ? 1 : 0};
    }

    /** 从 jsonl 一行里抠 "t":"ISO" 的时间，失败返回 0。 */
    private static long parseLineTime(String line) {
        int i = line.indexOf("\"t\"");
        if (i < 0) {
            return 0;
        }
        int c = line.indexOf(':', i);
        if (c < 0) {
            return 0;
        }
        int q1 = line.indexOf('"', c);
        if (q1 < 0) {
            return 0;
        }
        int q2 = line.indexOf('"', q1 + 1);
        if (q2 < 0) {
            return 0;
        }
        return NativeData.parseTime(line.substring(q1 + 1, q2));
    }

    /** 从文件名 YYYY-MM-DD.jsonl 解析当天 0 点的毫秒；失败 0。 */
    private static long parseDay(String name) {
        try {
            java.time.LocalDate d = java.time.LocalDate.parse(name.substring(0, 10));
            return d.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 复制文件（8k 缓冲，finally close），成功返回 true。 */
    private static boolean copyFile(File src, File dst) {
        java.io.FileInputStream in = null;
        java.io.FileOutputStream out = null;
        try {
            in = new java.io.FileInputStream(src);
            out = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Exception ignored) {
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 把一段文本写到 /sdcard/Download/magpie-backup/<prefix>-<时间>.jsonl，成功 true。 */
    private static boolean backupToDownload(String prefix, String content) {
        try {
            File dir = new File("/sdcard/Download/magpie-backup");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                    .format(new java.util.Date());
            File f = new File(dir, prefix + "-" + ts + ".jsonl");
            java.io.FileOutputStream o = new java.io.FileOutputStream(f);
            try {
                o.write(content.getBytes("UTF-8"));
            } finally {
                o.close();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ==================================================================
    // 存储分析：目录树扫描 / 保护名单 / 删除
    // ==================================================================

    private static final class SNode {
        final java.io.File file;
        final String name;
        final String rel;
        final boolean dir;
        final boolean prot;
        long size;
        boolean expanded;
        boolean selected;
        final java.util.List<SNode> children = new java.util.ArrayList<>();

        SNode(java.io.File f, String name, String rel, boolean dir, boolean prot) {
            this.file = f;
            this.name = name;
            this.rel = rel;
            this.dir = dir;
            this.prot = prot;
        }
    }

    /** 保护名单：账号/配置/内核，禁止删除。 */
    private static boolean isProtected(Context ctx, java.io.File f) {
        try {
            String abs = f.getAbsolutePath();
            java.io.File data = GatewayService.dataDir(ctx).getAbsoluteFile();
            String dp = data.getAbsolutePath();
            if (abs.equals(dp) || abs.startsWith(dp + java.io.File.separator)) {
                String rel = abs.substring(dp.length() + 1);
                String base = f.getName();
                if (base.equals("plugin-auth.json") || base.startsWith("plugin-auth.json.")) return true;
                if (base.startsWith("logins.json")) return true;
                if (base.startsWith("providers.json")) return true;
                if (base.startsWith("settings.json")) return true;
                if (base.startsWith("plugins.json")) return true;
                if (base.startsWith("plugins.yml")) return true;
                if (base.startsWith("caller-keys.json")) return true;
                if (base.equals("redact.key")) return true;
                if (base.equals("usage.jsonl")) return true;
                if (base.equals("quota-history.json")) return true;
                if (base.equals("affinity.json")) return true;
                if (base.equals("plugin-providers.json")) return true;
                if (base.equals("plugins-local")) return true;
            }
            java.io.File root = GatewayService.rootDir(ctx).getAbsoluteFile();
            String rp = root.getAbsolutePath();
            if (abs.equals(new java.io.File(root, "magpie").getAbsolutePath())) return true;
            // magpie.bak 允许删除（删前单独二次确认，见删除逻辑），不列入保护
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 递归算体积（千进制显示用 human），带文件数预算防卡。 */
    private static long computeSize(java.io.File f, java.util.Map<String, Long> cache, int[] budget) {
        if (f == null || !f.exists()) return 0;
        String key = f.getAbsolutePath();
        Long c = cache.get(key);
        if (c != null) return c;
        if (budget[0] <= 0) return 0;
        long total = 0;
        try {
            if (f.isFile()) {
                total = f.length();
            } else {
                java.io.File[] kids = f.listFiles();
                if (kids != null) {
                    for (java.io.File k : kids) {
                        if (budget[0]-- <= 0) break;
                        total += computeSize(k, cache, budget);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        cache.put(key, total);
        return total;
    }

    private static SNode buildNode(Context ctx, java.io.File f, String name, String rel,
                                   int depth, int maxDepth, java.util.Map<String, Long> cache,
                                   int[] budget) {
        boolean dir = f.isDirectory();
        SNode n = new SNode(f, name, rel, dir, isProtected(ctx, f));
        if (dir && depth < maxDepth) {
            java.io.File[] kids = f.listFiles();
            if (kids != null) {
                java.util.Arrays.sort(kids, (a, b) -> {
                    boolean ad = a.isDirectory(), bd = b.isDirectory();
                    if (ad != bd) return ad ? -1 : 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                for (java.io.File k : kids) {
                    if (budget[0] <= 0) break;
                    n.children.add(buildNode(ctx, k, k.getName(), rel + "/" + k.getName(),
                            depth + 1, maxDepth, cache, budget));
                }
            }
        }
        n.size = computeSize(f, cache, budget);
        return n;
    }

    private static java.util.List<SNode> buildStorageTree(Context ctx, java.util.Map<String, Long> cache) {
        java.util.List<SNode> roots = new java.util.ArrayList<>();
        try {
            int[] b1 = {20000};
            roots.add(buildNode(ctx, GatewayService.dataDir(ctx), "magpie 数据", "magpie/data",
                    0, 3, cache, b1));
            int[] b2 = {20000};
            roots.add(buildNode(ctx, GatewayService.homeDir(ctx), "Agent 工作目录", "home",
                    0, 2, cache, b2));
            int[] b3 = {20000};
            roots.add(buildNode(ctx, ctx.getCacheDir(), "App 缓存", "cache", 0, 3, cache, b3));
        } catch (Throwable t) {
            AppTrace.add("ui", "storage scan !! " + t.getClass().getSimpleName());
        }
        return roots;
    }

    /** 递归渲染存储树（默认收起，只列第 1 层；展开的才渲染子项）。 */
    private static void renderStorageRows(final Activity act, final Ui ui, final LinearLayout parent,
                                          final java.util.List<SNode> nodes, final int depth,
                                          final Runnable rerender) {
        if (nodes == null) return;
        for (final SNode n : nodes) {
            try {
                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.setMargins(ui.dp(depth * 12), ui.dp(2), 0, ui.dp(2));
                row.setLayoutParams(rlp);

                android.widget.CheckBox cb = new android.widget.CheckBox(act);
                cb.setChecked(n.selected);
                cb.setEnabled(!n.prot);
                cb.setOnCheckedChangeListener((b, checked) -> n.selected = checked && !n.prot);
                row.addView(cb);

                if (n.dir && !n.children.isEmpty()) {
                    TextView arrow = ui.text(n.expanded ? "\u25BE" : "\u25B8", 12,
                            M3.ON_SURFACE_VARIANT, false);
                    arrow.setPadding(0, 0, ui.dp(6), 0);
                    arrow.setOnClickListener(v -> {
                        n.expanded = !n.expanded;
                        rerender.run();
                    });
                    row.addView(arrow);
                }

                LinearLayout texts = new LinearLayout(act);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                row.addView(texts, tlp);
                TextView name = ui.text(n.name + (n.prot ? "（账号/配置，禁止删除）" : ""), 12.5f,
                        n.prot ? M3.ON_SURFACE_VARIANT : M3.ON_SURFACE, false);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                texts.addView(name);
                TextView rel = ui.text(n.rel, 10.5f, M3.ON_SURFACE_VARIANT, false);
                rel.setSingleLine(true);
                rel.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                texts.addView(rel);

                TextView size = ui.text(human(n.size), 11.5f, M3.ON_SURFACE_VARIANT, false);
                row.addView(size);

                parent.addView(row);
                if (n.dir && n.expanded) {
                    renderStorageRows(act, ui, parent, n.children, depth + 1, rerender);
                }
            } catch (Throwable t) {
                AppTrace.add("ui", "storage row !! " + t.getClass().getSimpleName());
            }
        }
    }

    /** 收集“最上层”被勾选且未保护的文件/目录（选中父项就跳过其子项）。 */
    private static void collectSelected(java.util.List<SNode> nodes, java.util.List<SNode> out,
                                        boolean hasBak, boolean[] bak) {
        if (nodes == null) return;
        for (SNode n : nodes) {
            if (n.selected && !n.prot) {
                out.add(n);
                if (n.file.getName().equals("magpie.bak")) bak[0] = true;
            } else {
                collectSelected(n.children, out, hasBak, bak);
            }
        }
    }

    private static long deleteNode(java.io.File f) {
        if (f == null || !f.exists()) return 0;
        long sz = 0;
        try {
            if (f.isDirectory()) {
                java.io.File[] kids = f.listFiles();
                if (kids != null) {
                    for (java.io.File k : kids) sz += deleteNode(k);
                }
            } else {
                sz = f.length();
            }
            f.delete();
        } catch (Throwable ignored) {
        }
        return sz;
    }

    private static void styleDialog(Activity act, Ui ui, AlertDialog dlg) {
        try {
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(ui.dialogBg());
            }
        } catch (Exception ignored) {
        }
    }
}
