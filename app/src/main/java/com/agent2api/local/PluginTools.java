package com.agent2api.local;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 插件与登录相关的壳侧动作，从 MainActivity 抽出来给两个界面共用。
 *
 * <p>这里放的都是「必须由 Android 侧做」的事 —— 选文件夹、解压、写沙箱文件、
 * 调 magpie 的 HTTP 接口。magpie 自己在网页里做不了的才在这里做。
 *
 * <ul>
 *   <li>{@link #pickFolder} / {@link #onFolderPicked}：SAF 选文件夹导入本地插件</li>
 *   <li>{@link #promptMarvisCallback}：粘贴腾讯 Marvis 的登录回调地址</li>
 * </ul>
 */
final class PluginTools {

    private static final String TAG = "MagpiePlugins";

    /** SAF 选文件夹的请求码，Activity 侧 onActivityResult 用它认领。 */
    static final int REQ_PLUGIN_DIR = 40;

    /** 导入并发锁：连点两次只跑一个，避免并发写同一目录。 */
    private static final AtomicBoolean importing = new AtomicBoolean(false);

    private PluginTools() {
    }

    // ==================================================================
    // 导入本地插件
    // ==================================================================

    /** 弹系统文件夹选择器。 */
    static void pickFolder(Activity act) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivityForResult(i, REQ_PLUGIN_DIR);
        } catch (Exception e) {
            Toast.makeText(act, act.getString(R.string.plugin_import_failed,
                    "打不开文件夹选择器"), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 选好文件夹之后：列目录 → 勾选要导入的项 → 拷进沙箱 → 交给 magpie。
     *
     * @param style 对话框配色回调，可为 null
     */
    static void onFolderPicked(final Activity act, final Uri tree, final ShellUpdateFlow.Style style) {
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
        final List<String> names = new ArrayList<>();
        final List<String> ids = new ArrayList<>();
        final List<Boolean> dirs = new ArrayList<>();
        Cursor c = act.getContentResolver().query(childrenUri,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE},
                null, null, null);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    names.add(c.getString(1));
                    ids.add(c.getString(0));
                    dirs.add(DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2)));
                }
            } finally {
                c.close();
            }
        }
        if (names.isEmpty()) {
            // 空文件夹：不要当插件导入（旧逻辑会把空目录当插件，产生垃圾条目）
            Toast.makeText(act, "这个文件夹里没有可导入的插件", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] items = names.toArray(new String[0]);
        final boolean[] checked = new boolean[items.length];
        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle(R.string.plugin_pick_title)
                .setMultiChoiceItems(items, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.plugin_import_selected, (d, w) -> {
                    List<String> sn = new ArrayList<>();
                    List<String> si = new ArrayList<>();
                    List<Boolean> sd = new ArrayList<>();
                    for (int i = 0; i < items.length; i++) {
                        if (checked[i]) {
                            sn.add(names.get(i));
                            si.add(ids.get(i));
                            sd.add(dirs.get(i));
                        }
                    }
                    if (sn.isEmpty()) {
                        Toast.makeText(act, R.string.plugin_none_selected, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    importSelected(act, tree, si, sn, sd);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        if (style != null) {
            style.apply(dlg);
        }
        Ui.style(act, dlg);
        dlg.show();
    }

    private static void confirmSingle(final Activity act, final Uri tree, final String childId,
                                      final String name, final boolean dir,
                                      final ShellUpdateFlow.Style style) {
        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle(R.string.plugin_confirm_title)
                .setMessage(act.getString(R.string.plugin_confirm_msg, name))
                .setPositiveButton(R.string.plugin_confirm_ok, (d, w) -> importSelected(act, tree,
                        new ArrayList<>(java.util.Collections.singletonList(childId)),
                        new ArrayList<>(java.util.Collections.singletonList(name)),
                        new ArrayList<>(java.util.Collections.singletonList(dir))))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        if (style != null) {
            style.apply(dlg);
        }
        Ui.style(act, dlg);
        dlg.show();
    }

    /** 批量导入勾选的插件（文件或目录），后台线程跑。 */
    private static void importSelected(final Activity act, final Uri tree,
                                       final List<String> ids, final List<String> names,
                                       final List<Boolean> dirs) {
        // 并发保护：连点只跑一个
        if (!importing.compareAndSet(false, true)) {
            Toast.makeText(act, "正在导入，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        final ProgressDialog pd = new ProgressDialog(act);
        pd.setMessage(act.getString(R.string.plugin_importing));
        pd.setIndeterminate(true);
        pd.setCancelable(false);
        pd.show();
        new Thread(() -> {
            try {
                cleanRemovedPlugins(act);
                File pluginsDir = new File(GatewayService.dataDir(act), "plugins-local");
                if (!pluginsDir.isDirectory() && !pluginsDir.mkdirs()) {
                    throw new IOException("无法创建插件目录");
                }
                // 空间检查：低于 50MB 直接报错
                try {
                    StatFs sfs = new StatFs(pluginsDir.getAbsolutePath());
                    if (sfs.getAvailableBytes() < 50L * 1024 * 1024) {
                        throw new IOException("存储空间不足（<50MB），请清理后重试");
                    }
                } catch (IOException ioe) {
                    throw ioe;
                } catch (Throwable ignored) {
                }
                int ok = 0;
                final StringBuilder errs = new StringBuilder();
                for (int i = 0; i < ids.size(); i++) {
                    try {
                        importOne(act, tree, ids.get(i), names.get(i), dirs.get(i), pluginsDir);
                        ok++;
                    } catch (Exception e) {
                        errs.append(names.get(i)).append(": ")
                                .append(e.getMessage() == null ? e.toString() : e.getMessage())
                                .append('\n');
                    }
                }
                final int fok = ok;
                final String ferrs = errs.toString().trim();
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    if (ferrs.isEmpty()) {
                        Toast.makeText(act, act.getString(R.string.plugin_import_ok_count, fok),
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(act,
                                act.getString(R.string.plugin_import_partial, fok, ferrs),
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "导入插件失败: " + e);
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    Toast.makeText(act, act.getString(R.string.plugin_import_failed, msg),
                            Toast.LENGTH_LONG).show();
                });
            } finally {
                importing.set(false);
            }
        }, "magpie-plugin-import").start();
    }

    /**
     * 导入单个插件（原子替换）：目录递归拷贝；tar.gz/tgz/zip 解压；普通文件直接拷。
     *
     * <p>流程：拷/解到 {@code plugins-local/.<name>.tmp-<ts>} → 校验 package.json →
     * 旧目录改名 {@code .old-<ts>} → tmp 改名正式名 → POST /api/plugins/add → 回读校验 →
     * 成功才删 old。任一步失败都回滚，原插件目录保持可用。
     */
    private static void importOne(Activity act, Uri tree, String childId, String rawName,
                                  boolean dir, File pluginsDir) throws IOException {
        String name = sanitize(rawName);
        boolean archive = !dir && (name.endsWith(".tar.gz") || name.endsWith(".tgz")
                || name.endsWith(".zip"));
        String baseName = archive ? name.replaceFirst("\\.(tar\\.gz|tgz|zip)$", "") : name;
        if (baseName.isEmpty()) {
            baseName = "plugin";
        }
        long ts = System.currentTimeMillis();

        // 普通单文件：原子替换文件（不涉及 package.json 目录校验）
        if (!dir && !archive) {
            File dst = new File(pluginsDir, name);
            File tmpFile = new File(pluginsDir, "." + name + ".tmp-" + ts);
            File oldFile = new File(pluginsDir, "." + name + ".old-" + ts);
            deleteRecursive(tmpFile);
            deleteRecursive(oldFile);
            try {
                copyFile(act, DocumentsContract.buildDocumentUriUsingTree(tree, childId), tmpFile);
                boolean had = dst.exists();
                if (had) {
                    deleteRecursive(oldFile);
                    if (!dst.renameTo(oldFile)) {
                        throw new IOException("旧文件改名失败 " + name);
                    }
                }
                if (!tmpFile.renameTo(dst)) {
                    if (had && oldFile.exists()) {
                        oldFile.renameTo(dst);
                    }
                    throw new IOException("替换失败 " + name);
                }
                String err = postPluginAdd(act, dst.getAbsolutePath());
                if (err != null) {
                    rollback(dst, oldFile, had);
                    throw new IOException(err);
                }
                if (!pluginListed(act, dst.getAbsolutePath())) {
                    rollback(dst, oldFile, had);
                    throw new IOException("magpie 没有加载成功（回读不到 " + name + "）");
                }
                if (had) {
                    deleteRecursive(oldFile);
                }
                Prefs.addImportedPlugin(act, name);
                return;
            } catch (IOException e) {
                deleteRecursive(tmpFile);
                throw e;
            }
        }

        // 目录 / 压缩包：原子替换目录
        File dst = new File(pluginsDir, baseName);
        File tmp = new File(pluginsDir, "." + baseName + ".tmp-" + ts);
        File old = new File(pluginsDir, "." + baseName + ".old-" + ts);
        File archTmp = new File(pluginsDir, "." + baseName + ".arch-" + ts);
        deleteRecursive(tmp);
        deleteRecursive(archTmp);
        try {
            if (!tmp.mkdirs()) {
                throw new IOException("无法创建临时目录 " + tmp.getName());
            }
            if (dir) {
                copyTree(act, tree, childId, tmp);
            } else {
                copyFile(act, DocumentsContract.buildDocumentUriUsingTree(tree, childId), archTmp);
                if (name.endsWith(".zip")) {
                    unzip(archTmp, tmp);
                } else {
                    untar(archTmp, tmp);
                }
                deleteRecursive(archTmp);
            }
            validatePackageJson(tmp);
            boolean had = dst.exists();
            if (had) {
                deleteRecursive(old);
                if (!dst.renameTo(old)) {
                    throw new IOException("旧目录改名失败 " + baseName);
                }
            }
            if (!tmp.renameTo(dst)) {
                if (had && old.exists()) {
                    old.renameTo(dst);
                }
                throw new IOException("替换失败 " + baseName);
            }
            String err = postPluginAdd(act, dst.getAbsolutePath());
            if (err != null) {
                rollback(dst, old, had);
                throw new IOException(err);
            }
            if (!pluginListed(act, dst.getAbsolutePath())) {
                rollback(dst, old, had);
                throw new IOException("magpie 没有加载成功（回读不到 " + baseName + "）");
            }
            if (had) {
                deleteRecursive(old);
            }
            Prefs.addImportedPlugin(act, baseName);
        } catch (IOException e) {
            deleteRecursive(tmp);
            deleteRecursive(archTmp);
            throw e;
        }
    }

    /** 回滚到旧目录/旧文件；没有旧的就直接删掉新落地的。 */
    private static void rollback(File dst, File old, boolean had) {
        deleteRecursive(dst);
        if (had && old.exists()) {
            old.renameTo(dst);
        }
    }

    /** 校验目录里 package.json 存在、能解析、有 name。不合格抛 IOException。 */
    private static void validatePackageJson(File dir) throws IOException {
        File pj = new File(dir, "package.json");
        if (!pj.isFile()) {
            throw new IOException("这个文件夹不是 magpie 插件（缺 package.json）");
        }
        JSONObject o;
        try {
            o = new JSONObject(readTextFile(pj));
        } catch (Exception e) {
            throw new IOException("package.json 解析失败：" + e.getMessage());
        }
        if (o.optString("name", "").trim().isEmpty()) {
            throw new IOException("package.json 缺少 name 字段");
        }
    }

    /** 回读 /api/plugins，确认 spec 里确实出现了这个路径（导入成功校验）。 */
    private static boolean pluginListed(Context ctx, String specAbs) {
        try {
            MagpieApi.Result r = MagpieApi.get(ctx, "/api/plugins",
                    MagpieApi.CONNECT_MS, MagpieApi.READ_MS);
            if (!r.ok() || r.body == null) {
                return false;
            }
            JSONObject o = new JSONObject(r.body);
            if (!o.has("plugins")) {
                return false;
            }
            JSONArray arr = o.optJSONArray("plugins");
            if (arr == null) {
                return false;
            }
            String needle = stripSlash(specAbs);
            String tail = "/plugins-local/" + new File(needle).getName();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p == null) {
                    continue;
                }
                String s = stripSlash(p.optString("spec", ""));
                if (s.endsWith(needle) || s.endsWith(tail)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String stripSlash(String s) {
        String t = s == null ? "" : s.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String readTextFile(File f) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) != -1) {
                bos.write(b, 0, n);
            }
        }
        return new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    // ==================================================================
    // 与 magpie 说话
    // ==================================================================

    /** 调 magpie 的 POST /api/plugins/add，spec=沙箱绝对路径。返回 null 成功，否则错误文案。 */
    private static String postPluginAdd(Context ctx, String spec) {
        String body = "{\"spec\":\"" + jsonEscape(spec) + "\"}";
        MagpieApi.Result r = MagpieApi.post(ctx, "/api/plugins/add", body, MagpieApi.WRITE_MS);
        if (!r.ok()) {
            return "magpie 返回 " + (r.code != 0 ? r.code : r.why());
        }
        return null;
    }

    /**
     * 清残留：magpie 已移除的导入插件，把沙箱副本删掉。
     *
     * <p><b>保守</b>：必须 {@code r.ok()} 且 body 能解析成 JSONObject 且有 {@code plugins} 数组
     * （长度可为 0，但键必须存在），否则整体跳过、不删任何东西。匹配改成 spec 精确结尾匹配；
     * 只有「明确不在列表里」才删，并留日志。
     */
    private static void cleanRemovedPlugins(Context ctx) {
        File dir = new File(GatewayService.dataDir(ctx), "plugins-local");
        if (!dir.isDirectory()) {
            return;
        }
        Set<String> imported = Prefs.importedPlugins(ctx);
        if (imported.isEmpty()) {
            return;
        }
        MagpieApi.Result r = MagpieApi.get(ctx, "/api/plugins",
                MagpieApi.CONNECT_MS, MagpieApi.READ_MS);
        if (!r.ok() || r.body == null) {
            return; // 查不到就别清，避免误删
        }
        JSONObject o;
        try {
            o = new JSONObject(r.body);
        } catch (Throwable t) {
            return; // 解析失败：整体跳过
        }
        if (!o.has("plugins")) {
            return; // 没有 plugins 键：结构不明，整体跳过
        }
        JSONArray arr = o.optJSONArray("plugins");
        if (arr == null) {
            return;
        }
        Set<String> specs = new HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null) {
                String s = stripSlash(p.optString("spec", ""));
                if (!s.isEmpty()) {
                    specs.add(s);
                }
            }
        }
        for (String name : new HashSet<>(imported)) {
            String needle = "/plugins-local/" + name;
            boolean present = false;
            for (String s : specs) {
                if (s.endsWith(needle)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                GatewayService.appendLog("清理本地插件副本: " + name);
                deleteRecursive(new File(dir, name));
                Prefs.removeImportedPlugin(ctx, name);
            }
        }
    }

    // ==================================================================
    // Marvis 登录回调
    // ==================================================================

    /** 粘贴腾讯 Marvis 插件的登录回调地址（写进沙箱文件等插件来取）。 */
    static void promptMarvisCallback(final Activity act, final Ui ui,
                                     final ShellUpdateFlow.Style style) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ui.dp(20), ui.dp(4), ui.dp(20), 0);

        // 补丁状态：改成横幅（有图标 + 容器色底），比一行灰字清楚
        boolean patched = GatewayService.patchStatus(act).contains("已生效")
                || GatewayService.patchStatus(act).contains("已写入");
        View statusBanner = ui.banner(
                patched ? R.drawable.ic_check : R.drawable.ic_circle_alert,
                GatewayService.patchStatus(act));
        box.addView(statusBanner);

        TextView help = new TextView(act);
        help.setText(R.string.marvis_paste_help);
        help.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(12));
        help.setTextColor(ui.col(M3.ON_SURFACE_VARIANT));
        help.setLineSpacing(ui.dp(2), 1f);
        help.setPadding(0, ui.dp(12), 0, 0);
        box.addView(help);

        final EditText input = new EditText(act);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(10);
        input.setLayoutParams(lp);
        input.setHint(R.string.marvis_paste_hint);
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(12.5f));
        input.setMinLines(3);
        input.setMaxLines(6);
        input.setGravity(Gravity.TOP | Gravity.START);
        GradientDrawable field = ui.roundStroke(ui.col(M3.SURFACE_CONTAINER_HIGHEST), 12,
                ui.col(M3.OUTLINE_VARIANT), 1);
        input.setBackground(field);
        input.setTextColor(ui.col(M3.ON_SURFACE));
        input.setHintTextColor(ui.col(M3.ON_SURFACE_VARIANT));
        int inPad = ui.dp(12);
        input.setPadding(inPad, inPad, inPad, inPad);
        box.addView(input);

        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle(R.string.act_marvis_paste)
                .setView(box)
                .setPositiveButton(R.string.marvis_paste_ok, (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (url.isEmpty()) {
                        return;
                    }
                    if (writeMarvisCallback(act, url)) {
                        Toast.makeText(act, R.string.marvis_paste_done, Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(act, R.string.marvis_paste_failed, Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        if (style != null) {
            style.apply(dlg);
        }
        Ui.style(act, dlg);
        dlg.show();
    }

    private static boolean writeMarvisCallback(Context ctx, String url) {
        try {
            File dir = GatewayService.homeDir(ctx);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            File f = new File(dir, "marvis-login-url.txt");
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "marvis callback write failed: " + e);
            return false;
        }
    }

    // ==================================================================
    // 文件与解压工具
    // ==================================================================

    private static String folderNameOf(Context ctx, Uri tree, String docId) {
        String name = null;
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        Cursor nc = ctx.getContentResolver().query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
        if (nc != null) {
            try {
                if (nc.moveToFirst()) {
                    name = nc.getString(0);
                }
            } finally {
                nc.close();
            }
        }
        if (name == null || name.trim().isEmpty()) {
            name = docId.substring(docId.lastIndexOf('/') + 1);
        }
        return name;
    }

    private static void copyTree(Context ctx, Uri treeUri, String docId, File dstDir)
            throws IOException {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        Cursor c = ctx.getContentResolver().query(childrenUri,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE},
                null, null, null);
        if (c == null) {
            throw new IOException("读取目录失败: " + docId);
        }
        try {
            while (c.moveToNext()) {
                String childId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                // 内部文件名一律原样保留（不 sanitize，否则会改坏插件内部资源）；只拒绝含 / 或 NUL 的非法名
                if (name == null || name.isEmpty() || name.indexOf('/') >= 0
                        || name.indexOf('\0') >= 0) {
                    throw new IOException("非法文件名: " + name);
                }
                Uri childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    File sub = new File(dstDir, name);
                    if (!sub.isDirectory() && !sub.mkdirs()) {
                        throw new IOException("mkdir fail: " + name);
                    }
                    copyTree(ctx, treeUri, childId, sub);
                } else {
                    copyFile(ctx, childUri, new File(dstDir, name));
                }
            }
        } finally {
            c.close();
        }
    }

    private static void copyFile(Context ctx, Uri src, File dst) throws IOException {
        InputStream raw = ctx.getContentResolver().openInputStream(src);
        if (raw == null) {
            throw new IOException("打不开文件（openInputStream 返回 null）：" + src);
        }
        try (InputStream in = raw; FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (IOException e) {
            long free = -1;
            try {
                File p = dst.getParentFile();
                if (p != null) {
                    free = new StatFs(p.getAbsolutePath()).getAvailableBytes();
                }
            } catch (Throwable ignored) {
            }
            throw new IOException((e.getMessage() == null ? e.toString() : e.getMessage())
                    + (free >= 0 ? "（剩余空间 " + free + "）" : ""));
        }
    }

    /** 解压 zip 到 destDir（流式，防路径穿越）。 */
    private static void unzip(File zip, File destDir) throws IOException {
        try (InputStream fin = new FileInputStream(zip);
             java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(fin)) {
            byte[] buf = new byte[8192];
            java.util.zip.ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName().replace('\\', '/');
                while (name.startsWith("./")) {
                    name = name.substring(2);
                }
                // 防路径穿越：拒绝绝对路径/盘符/NUL；规范化后必须仍在 destDir 内。
                // 不再按字面 ".." 一刀切——否则 a..b.js 这类合法名会被误杀。
                boolean unsafe = name.isEmpty() || name.startsWith("/")
                        || name.matches("^[A-Za-z]:.*") || name.indexOf('\0') >= 0;
                File out = name.isEmpty() ? null : new File(destDir, name);
                if (!unsafe) {
                    try {
                        String base = destDir.getCanonicalPath();
                        String target = out.getCanonicalPath();
                        if (!target.equals(base) && !target.startsWith(base + File.separator)) {
                            unsafe = true;
                        }
                    } catch (IOException ex) {
                        unsafe = true;
                    }
                }
                if (unsafe) {
                    zin.closeEntry();
                    continue;
                }
                if (e.isDirectory()) {
                    if (!out.isDirectory()) {
                        out.mkdirs();
                    }
                    zin.closeEntry();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory()) {
                    parent.mkdirs();
                }
                try (FileOutputStream fo = new FileOutputStream(out)) {
                    int n;
                    while ((n = zin.read(buf)) != -1) {
                        fo.write(buf, 0, n);
                    }
                }
                zin.closeEntry();
            }
        }
    }

    /** 解压 tar.gz 到 destDir（仅普通文件和目录，支持长路径名）。 */
    private static void untar(File tarGz, File destDir) throws IOException {
        try (InputStream fin = new FileInputStream(tarGz);
             java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(fin)) {
            byte[] buf = new byte[8192];
            byte[] header = new byte[512];
            while (true) {
                int off = 0;
                int n;
                while (off < 512) {
                    n = gz.read(header, off, 512 - off);
                    if (n < 0) {
                        return;
                    }
                    off += n;
                }
                boolean allZero = true;
                for (byte b : header) {
                    if (b != 0) {
                        allZero = false;
                        break;
                    }
                }
                if (allZero) {
                    return;
                }
                String name = new String(header, 0, 100,
                        java.nio.charset.StandardCharsets.UTF_8).trim();
                long size = 0;
                String sizeStr = new String(header, 124, 12,
                        java.nio.charset.StandardCharsets.UTF_8).trim();
                try {
                    size = Long.parseLong(sizeStr, 8);
                } catch (Exception ignored) {
                    size = 0;
                }
                char type = (char) header[156];
                if (name.isEmpty()) {
                    continue;
                }
                name = name.replaceFirst("^\\./", "");
                // 防路径穿越：拒绝绝对路径、盘符、内嵌 NUL；规范化后必须仍在 destDir 内。
                boolean unsafe = name.startsWith("/") || name.matches("^[A-Za-z]:.*")
                        || name.indexOf('\0') >= 0;
                File out = new File(destDir, name);
                if (!unsafe) {
                    try {
                        String base = destDir.getCanonicalPath();
                        String target = out.getCanonicalPath();
                        if (!target.equals(base) && !target.startsWith(base + java.io.File.separator)) {
                            unsafe = true;
                        }
                    } catch (java.io.IOException e) {
                        unsafe = true;
                    }
                }
                if (unsafe) {
                    // 越界条目：不落盘，但必须把这条目的数据读掉，否则后面 header 会错位。
                    long remaining = size;
                    while (remaining > 0) {
                        int want = (int) Math.min((long) buf.length, remaining);
                        n = gz.read(buf, 0, want);
                        if (n < 0) {
                            return;
                        }
                        remaining -= n;
                    }
                } else if (type == '5') {
                    if (!out.isDirectory()) {
                        out.mkdirs();
                    }
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.isDirectory()) {
                        parent.mkdirs();
                    }
                    try (FileOutputStream fo = new FileOutputStream(out)) {
                        long remaining = size;
                        while (remaining > 0) {
                            int want = (int) Math.min((long) buf.length, remaining);
                            n = gz.read(buf, 0, want);
                            if (n < 0) {
                                break;
                            }
                            fo.write(buf, 0, n);
                            remaining -= n;
                        }
                    }
                }
                long pad = (512 - (size % 512)) % 512;
                while (pad > 0) {
                    int want = (int) Math.min((long) buf.length, pad);
                    n = gz.read(buf, 0, want);
                    if (n < 0) {
                        return;
                    }
                    pad -= n;
                }
            }
        }
    }

    static String sanitize(String name) {
        String s = name == null ? "" : name.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (s.isEmpty() || s.equals(".") || s.equals("..")) {
            s = "plugin";
        }
        return s;
    }

    static void deleteRecursive(File f) {
        if (f == null) {
            return;
        }
        // 符号链接：只删链接本身，绝不递归到链接目标（否则会删掉别人目录）
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            if (st != null && OsConstants.S_ISLNK(st.st_mode)) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                return;
            }
        } catch (Throwable ignored) {
        }
        if (!f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' || ch == '"') {
                sb.append('\\').append(ch);
            } else if (ch < 0x20) {
                sb.append(String.format("\\u%04x", (int) ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }
}
