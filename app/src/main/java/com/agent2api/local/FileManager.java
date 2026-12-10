package com.agent2api.local;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 壳内的「文件管理器」：浏览、导入、删除、复制 magpie 私有目录里的文件。
 *
 * <p>根是 magpie 的 HOME（{@link GatewayService#homeDir}），也就是子进程里
 * 的 {@code $HOME}。插件（比如 magpie-purge）读的人设/技能目录
 * {@code ~/.magpie/purge/imports}、以及各种配置/缓存都在这一棵树下。
 * 壳直接读写这个目录，不需要 root、不需要 SAF 持久授权。
 *
 * <p>所以「把外部文件导入给插件用」= 把文件复制进这棵树的对应子目录。
 */
final class FileManager {

    private static final String TAG = "MagpieFiles";

    /** SAF 选文件的请求码。 */
    static final int REQ_IMPORT_FILE = 41;

    private FileManager() {
    }

    /** 根目录：magpie 的 $HOME（filesDir/home）。 */
    static File root(Context ctx) {
        return GatewayService.homeDir(ctx);
    }

    /**
     * 能往上走到的最高一级：App 私有数据根 {@code /data/user/0/包名}。
     *
     * <p>原来上限是 {@link #root}（filesDir/home），到 home 就没有「上级目录」了，
     * 看不到 files/ 以外的东西（databases、shared_prefs、lib 这些）。提到 dataDir
     * 之后能从 home 一路往上翻到整个私有目录，再往上（files 的父级之外）仍然拦住，
     * 不会走到 /data/user/0 或 /data/data 去。
     */
    static File ceiling(Context ctx) {
        try {
            File d = ctx.getDataDir();
            if (d != null && d.isDirectory()) {
                return d;
            }
        } catch (Throwable ignored) {
        }
        return root(ctx);
    }

    /** a 是否在 base 之下（按路径段比较，避免 /a/bbc 误匹配 /a/b）。 */
    private static boolean under(File base, File a) {
        if (base == null || a == null) {
            return false;
        }
        String b = canonical(base).getAbsolutePath();
        String x = canonical(a).getAbsolutePath();
        return x.equals(b) || x.startsWith(b + File.separator);
    }

    // ==================================================================
    // 打开管理器
    // ==================================================================

    /** 打开文件管理器，初始停在哪一级。 */
    static void open(final Activity act, final Ui ui, final File dir) {
        try {
            show(act, ui, dir);
        } catch (Exception e) {
            Log.w(TAG, "open file manager failed", e);
            Toast.makeText(act, "打不开文件管理器：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 当前打开着的目录弹窗（浏览层级切换时 dismiss 上一层，防止层层叠着）。 */
    private static AlertDialog current;

    private static void show(final Activity act, final Ui ui, final File dir) {
        AlertDialog dlg = build(act, ui, dir, false);
        if (dlg != null) {
            AlertDialog old = current;
            current = dlg;
            // 旧的等新的起来再收，避免闪一下空白
            dlg.setOnShowListener(d -> {
                if (old != null && old.isShowing()) {
                    old.dismiss();
                }
            });
            dlg.show();
        }
    }

    private static AlertDialog build(final Activity act, final Ui ui, final File dir,
                                     final boolean reuse) {
        final File cur = canonical(dir);
        final File ceil = ceiling(act);

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = ui.dp(16);
        box.setPadding(pad, ui.dp(4), pad, pad);
        scroll.addView(box, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 当前路径
        TextView path = ui.mono(displayPath(act, cur), 11.5f, M3.ON_SURFACE_VARIANT);
        path.setSingleLine(false);
        path.setPadding(0, 0, 0, ui.dp(10));
        box.addView(path);

        // 工具行：导入文件 / 新建文件夹
        LinearLayout tools = ui.row();
        tools.setPadding(0, 0, 0, ui.dp(10));

        TextView imp = ui.pill("导入文件", M3.PRIMARY_CONTAINER, M3.ON_PRIMARY_CONTAINER);
        imp.setPadding(ui.dp(12), ui.dp(7), ui.dp(12), ui.dp(7));
        imp.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                act.startActivityForResult(i, REQ_IMPORT_FILE);
                pendingImport = cur;
            } catch (Exception e) {
                Toast.makeText(act, "打不开文件选择器：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        tools.addView(imp);

        TextView mk = ui.pill("新建文件夹", M3.SECONDARY_CONTAINER, M3.ON_SECONDARY_CONTAINER);
        mk.setPadding(ui.dp(12), ui.dp(7), ui.dp(12), ui.dp(7));
        LinearLayout.LayoutParams mkLp = ui.wrap();
        mkLp.leftMargin = ui.dp(8);
        mk.setOnClickListener(v -> {
            final EditText input = new EditText(act);
            input.setHint("文件夹名");
            input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13f));
            input.setBackground(ui.roundStroke(ui.col(M3.SURFACE_CONTAINER_HIGHEST), 12,
                    ui.col(M3.OUTLINE_VARIANT), 1));
            input.setTextColor(ui.col(M3.ON_SURFACE));
            input.setHintTextColor(ui.col(M3.ON_SURFACE_VARIANT));
            int p = ui.dp(12);
            input.setPadding(p, p, p, p);
            AlertDialog mkDlg = new AlertDialog.Builder(act)
                    .setTitle("新建文件夹")
                    .setView(input)
                    .setPositiveButton("创建", (d, w) -> {
                        String name = PluginTools.sanitize(input.getText().toString().trim());
                        if (name.isEmpty()) {
                            return;
                        }
                        File f = new File(cur, name);
                        if (f.exists()) {
                            Toast.makeText(act, "已经存在：" + name, Toast.LENGTH_SHORT).show();
                        } else if (f.mkdirs()) {
                            Toast.makeText(act, "已创建 " + name, Toast.LENGTH_SHORT).show();
                            reopen(act, ui, cur);
                        } else {
                            Toast.makeText(act, "创建失败", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();
            styleDialog(act, ui, mkDlg);
            mkDlg.show();
        });
        tools.addView(mk, mkLp);

        // 导出此目录（打包成 zip 存到下载目录）
        TextView exp = ui.pill("导出此目录", M3.TERTIARY_CONTAINER, M3.ON_TERTIARY_CONTAINER);
        exp.setPadding(ui.dp(12), ui.dp(7), ui.dp(12), ui.dp(7));
        LinearLayout.LayoutParams expLp = ui.wrap();
        expLp.leftMargin = ui.dp(8);
        exp.setOnClickListener(v -> exportDir(act, ui, cur));
        tools.addView(exp, expLp);
        box.addView(tools);

        // 上级目录（不越过 HOME 根）
        File parent = cur.getParentFile();
        // 上限到 dataDir：home → files → 包名根，都能一路往上；再往上就拦住
        if (parent != null && under(ceil, cur) && under(ceil, parent)) {
            box.addView(row(act, ui, "⬆ 上级目录", null, () -> reopen(act, ui, parent), true));
        }

        // 子项
        File[] children = cur.listFiles();
        List<File> list = new ArrayList<>();
        if (children != null) {
            Collections.addAll(list, children);
        }
        Collections.sort(list, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        if (list.isEmpty()) {
            TextView empty = ui.text("（空目录）", 12, M3.ON_SURFACE_VARIANT, false);
            empty.setPadding(0, ui.dp(20), 0, 0);
            box.addView(empty);
        } else {
            for (final File f : list) {
                box.addView(row(act, ui, f.isDirectory() ? "📁 " + f.getName() : "📄 " + f.getName(),
                        f.isDirectory() ? null : humanSize(f.length()),
                        () -> onItem(act, ui, f), false));
            }
        }

        final AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle("文件管理器")
                .setView(scroll)
                .create();
        // 「关闭/返回上级」做成 view 内自绘底栏（不用 AlertDialog 按钮体系：
        // MIUI 上占位按钮反复出幺蛾子——1.8.16 消失、1.8.17 空白，自绘的想怎么画怎么画）。
        // 两态：根目录=真关闭；子目录=返回上一级，文案跟着变。
        boolean atRoot = !under(ceil, cur.getParentFile());
        TextView bottomBtn = ui.pill(atRoot ? "关闭" : "↑ 返回上级",
                M3.PRIMARY_CONTAINER, M3.ON_PRIMARY_CONTAINER);
        bottomBtn.setPadding(ui.dp(22), ui.dp(11), ui.dp(22), ui.dp(11));
        bottomBtn.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = ui.dp(10);
        bottomBtn.setOnClickListener(v -> {
            if (atRoot) {
                dlg.dismiss();
                if (current == dlg) {
                    current = null;
                }
            } else {
                File up = cur.getParentFile();
                if (up != null) {
                    dlg.dismiss();
                    show(act, ui, up);
                } else {
                    dlg.dismiss();
                }
            }
        });
        box.addView(bottomBtn, blp);
        styleDialog(act, ui, dlg);
        return dlg;
    }

    private static void reopen(final Activity act, final Ui ui, final File dir) {
        // 直接重开一个对话框，比在原对话框里重建视图简单可靠
        show(act, ui, dir);
    }

    /** 点一个目录或文件。 */
    private static void onItem(final Activity act, final Ui ui, final File f) {
        if (f.isDirectory()) {
            reopen(act, ui, f);
            return;
        }
        // 文件：导出 / 复制路径 / 重命名 / 删除
        final String[] actions = {"导出到下载目录", "复制绝对路径", "重命名", "删除"};
        // 卡片式底部弹层（与全 App 弹窗样式统一）
        android.app.Dialog dlg = new android.app.Dialog(act, R.style.Theme_Magpie_Sheet);
        LinearLayout root = ui.column();
        GradientDrawable bg = ui.round(ui.pageBg(), 28);
        bg.setCornerRadii(new float[]{
                ui.dp(28), ui.dp(28), ui.dp(28), ui.dp(28), 0, 0, 0, 0});
        root.setBackground(bg);
        root.setPadding(ui.dp(16), ui.dp(14), ui.dp(16),
                ui.dp(16) + MainActivity.barHeightOf(act, "navigation_bar_height"));

        root.addView(ui.text(f.getName(), 19, M3.ON_SURFACE, true));

        Runnable[] runs = {
                () -> exportFile(act, ui, f),
                () -> copyToClipboard(act, f.getAbsolutePath()),
                () -> rename(act, ui, f),
                () -> confirmDelete(act, ui, f),
        };
        for (int i = 0; i < actions.length; i++) {
            final Runnable run = runs[i];
            TextView row = ui.text(actions[i], 15, M3.ON_SURFACE, false);
            row.setPadding(ui.dp(12), ui.dp(13), ui.dp(12), ui.dp(13));
            GradientDrawable rbg = ui.roundStroke(ui.pageBg(),
                    14, ui.col(M3.OUTLINE_VARIANT), 1);
            ui.clickable(row, rbg);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, 0, 0, ui.dp(6));
            row.setOnClickListener(v -> {
                dlg.dismiss();
                run.run();
            });
            root.addView(row, rlp);
        }
        dlg.setContentView(root);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(android.view.Gravity.BOTTOM);
        }
        dlg.show();
    }

    // ---------------------- 导出到下载目录 ----------------------

    /** 导出单个文件到下载目录（后台线程，完成后主线程 Toast 实际路径）。 */
    private static void exportFile(final Activity act, final Ui ui, final File f) {
        new Thread(() -> {
            try {
                File out = ExportUtil.saveToDownload(act, f, f.getName(), mimeOf(f));
                act.runOnUiThread(() -> Toast.makeText(act,
                        "已导出到 " + out.getAbsolutePath(), Toast.LENGTH_LONG).show());
            } catch (Throwable t) {
                final String m = t.getMessage() == null ? t.toString() : t.getMessage();
                act.runOnUiThread(() -> Toast.makeText(act, "导出失败：" + m, Toast.LENGTH_LONG).show());
            }
        }, "magpie-export-file").start();
    }

    private static String mimeOf(File f) {
        String n = f.getName().toLowerCase(Locale.US);
        if (n.endsWith(".md")) return "text/markdown";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".mjs") || n.endsWith(".js")) return "text/javascript";
        if (n.endsWith(".txt") || n.endsWith(".log")) return "text/plain";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    /** 导出当前目录：>50MB 先确认，然后后台打包 zip 存下载目录。 */
    private static void exportDir(final Activity act, final Ui ui, final File dir) {
        final long size = dirSize(dir);
        if (size > 50L * 1024 * 1024) {
            AlertDialog dlg = new AlertDialog.Builder(act)
                    .setTitle("导出此目录")
                    .setMessage("这个目录约 " + human(size) + "，打包可能需要一会儿，确定吗？")
                    .setPositiveButton("打包导出", (d, w) -> doExportDir(act, ui, dir))
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();
            styleDialog(act, ui, dlg);
            dlg.show();
            return;
        }
        doExportDir(act, ui, dir);
    }

    private static void doExportDir(final Activity act, final Ui ui, final File dir) {
        final ProgressDialog pd = new ProgressDialog(act);
        pd.setMessage("正在打包…");
        pd.setCancelable(false);
        pd.show();
        new Thread(() -> {
            File tmp = null;
            try {
                String safe = safeName(dir.getName());
                String stamp = new SimpleDateFormat("MMdd-HHmm", Locale.US).format(new Date());
                String zipName = safe + "-" + stamp + ".zip";
                tmp = new File(act.getCacheDir(), zipName);
                final int[] c = new int[3]; // files, skipped, entries
                try (ZipOutputStream z = new ZipOutputStream(
                        new java.io.BufferedOutputStream(new FileOutputStream(tmp)))) {
                    walkZip(dir, dir, z, c, true);
                }
                if (c[2] == 0) {
                    final File ftmp = tmp;
                    act.runOnUiThread(() -> {
                        pd.dismiss();
                        Toast.makeText(act, "这个目录是空的", Toast.LENGTH_SHORT).show();
                    });
                    if (ftmp != null) {
                        ftmp.delete();
                    }
                    return;
                }
                final int nFiles = c[0];
                final int nSkip = c[1];
                File out = ExportUtil.saveToDownload(act, tmp, zipName, "application/zip");
                final String path = out.getAbsolutePath();
                final File ftmp = tmp;
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    String msg = "已导出 " + nFiles + " 个文件到 " + path;
                    if (nSkip > 0) {
                        msg += "（" + nSkip + " 个文件读不到，已跳过）";
                    }
                    Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
                });
                if (ftmp != null) {
                    ftmp.delete();
                }
            } catch (Throwable t) {
                final String m = t.getMessage() == null ? t.toString() : t.getMessage();
                final File ftmp = tmp;
                act.runOnUiThread(() -> {
                    pd.dismiss();
                    Toast.makeText(act, "导出失败：" + m, Toast.LENGTH_LONG).show();
                });
                if (ftmp != null) {
                    ftmp.delete();
                }
            }
        }, "magpie-export-dir").start();
    }

    /** 递归统计目录大小（跳过符号链接，避免循环/跟进目标）。 */
    private static long dirSize(File f) {
        if (f == null) {
            return 0;
        }
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getAbsolutePath());
            if (st != null && android.system.OsConstants.S_ISLNK(st.st_mode)) {
                return 0;
            }
        } catch (Throwable ignored) {
        }
        if (!f.exists()) {
            return 0;
        }
        if (f.isFile()) {
            return f.length();
        }
        long total = 0;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                total += dirSize(k);
            }
        }
        return total;
    }

    /** 递归打包；跳过符号链接（不跟进）、不可读文件计数跳过。c={files,skipped,entries}。 */
    private static void walkZip(File root, File f, ZipOutputStream z, int[] c, boolean isRoot) {
        if (f == null) {
            return;
        }
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getAbsolutePath());
            if (st != null && android.system.OsConstants.S_ISLNK(st.st_mode)) {
                c[1]++; // 符号链接：跳过，绝不跟进
                return;
            }
        } catch (Throwable ignored) {
        }
        if (f.isDirectory()) {
            if (!isRoot) {
                String rel = relPath(root, f);
                if (!rel.isEmpty()) {
                    try {
                        z.putNextEntry(new ZipEntry(rel.endsWith("/") ? rel : rel + "/"));
                        z.closeEntry();
                        c[2]++;
                    } catch (Throwable ignored) {
                    }
                }
            }
            File[] kids = f.listFiles();
            if (kids != null) {
                java.util.Arrays.sort(kids);
                for (File k : kids) {
                    walkZip(root, k, z, c, false);
                }
            }
        } else {
            String rel = relPath(root, f);
            try (InputStream in = new FileInputStream(f)) {
                z.putNextEntry(new ZipEntry(rel));
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) != -1) {
                    z.write(buf, 0, n);
                }
                z.closeEntry();
                c[0]++;
                c[2]++;
            } catch (Throwable t) {
                c[1]++; // 读不到：跳过
            }
        }
    }

    /** 相对 root 的 zip 路径（用 / 分隔）。 */
    private static String relPath(File root, File f) {
        String r = root.getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.equals(r)) {
            return "";
        }
        String s = p.substring(Math.min(p.length(), r.length()));
        if (s.startsWith(File.separator)) {
            s = s.substring(1);
        }
        return s.replace(File.separatorChar, '/');
    }

    private static String safeName(String n) {
        if (n == null) {
            return "magpie-export";
        }
        String s = n.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (s.isEmpty()) {
            return "magpie-export";
        }
        return s;
    }

    private static String human(long b) {
        if (b < 1024) {
            return b + " B";
        }
        if (b < 1024 * 1024) {
            return String.format(Locale.US, "%.1f KB", b / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }

    private static View row(final Activity act, final Ui ui, String name, String size,
                            Runnable action, boolean isParent) {
        LinearLayout r = ui.row();
        GradientDrawable bg = ui.roundStroke(ui.col(M3.SURFACE_CONTAINER), 12,
                ui.col(M3.OUTLINE_VARIANT), 1);
        ui.clickable(r, bg);
        r.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = ui.dp(6);
        r.setLayoutParams(lp);

        TextView t = ui.text(name, 13, isParent ? M3.PRIMARY : M3.ON_SURFACE, isParent);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        r.addView(t, ui.weight(1));

        if (size != null) {
            TextView s = ui.mono(size, 11, M3.ON_SURFACE_VARIANT);
            s.setPadding(ui.dp(8), 0, 0, 0);
            r.addView(s);
        }
        r.setOnClickListener(v -> action.run());
        return r;
    }

    // ==================================================================
    // 操作
    // ==================================================================

    /** SAF 选文件后的导入目标目录（一次只记一个，选完就用）。 */
    private static File pendingImport;

    /** 处理 SAF 选中的文件：复制到当前导入目标目录。 */
    static void onFilePicked(final Activity act, final Ui ui, final Uri uri) {
        final File destDir = pendingImport != null ? pendingImport : root(act);
        pendingImport = null;
        if (uri == null) {
            return;
        }
        String name = displayNameOf(act, uri);
        if (name == null || name.isEmpty()) {
            name = "imported-" + System.currentTimeMillis();
        }
        final String fname = PluginTools.sanitize(name);
        final File dst = new File(destDir, fname);
        new Thread(() -> {
            String err = null;
            try {
                if (!destDir.isDirectory() && !destDir.mkdirs()) {
                    throw new IOException("无法进入目录 " + destDir.getAbsolutePath());
                }
                try (InputStream in = act.getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                }
            } catch (Exception e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
                Log.w(TAG, "import file failed", e);
            }
            final String ferr = err;
            final String path = dst.getAbsolutePath();
            act.runOnUiThread(() -> {
                if (ferr != null) {
                    Toast.makeText(act, "导入失败：" + ferr, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(act, "已导入到\n" + path, Toast.LENGTH_LONG).show();
                    reopen(act, ui, destDir);
                }
            });
        }, "magpie-file-import").start();
    }

    private static void rename(final Activity act, final Ui ui, final File f) {
        final EditText input = new EditText(act);
        input.setText(f.getName());
        input.setSelectAllOnFocus(true);
        input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13f));
        input.setTextColor(ui.col(M3.ON_SURFACE));
        int p = ui.dp(12);
        input.setPadding(p, p, p, p);
        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle("重命名")
                .setView(input)
                .setPositiveButton("确定", (d, w) -> {
                    String name = PluginTools.sanitize(input.getText().toString().trim());
                    if (name.isEmpty()) {
                        return;
                    }
                    File dst = new File(f.getParentFile(), name);
                    if (dst.exists()) {
                        Toast.makeText(act, "已经存在：" + name, Toast.LENGTH_SHORT).show();
                    } else if (f.renameTo(dst)) {
                        reopen(act, ui, f.getParentFile());
                    } else {
                        Toast.makeText(act, "重命名失败", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        styleDialog(act, ui, dlg);
        dlg.show();
    }

    /** 这些目录一动，App 的配置/登录态就没了，删之前额外警告一次。 */
    private static boolean isCritical(File f) {
        String n = f.getName();
        return "shared_prefs".equals(n) || "databases".equals(n)
                || "files".equals(n) || "app_webview".equals(n);
    }

    private static void confirmDelete(final Activity act, final Ui ui, final File f) {
        String extra = isCritical(f)
                ? "\n\n⚠️ 这是 App 的关键目录：删掉会丢失设置、账号登录态或插件数据。"
                : "";
        new AlertDialog.Builder(act)
                .setTitle("删除")
                .setMessage("确定删除 " + f.getName() + " 吗？" + extra)
                .setPositiveButton("删除", (d, w) -> {
                    PluginTools.deleteRecursive(f);
                    reopen(act, ui, f.getParentFile());
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void copyToClipboard(final Activity act, String s) {
        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                act.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("magpie", s));
        }
        Toast.makeText(act, "已复制路径", Toast.LENGTH_SHORT).show();
    }

    // ==================================================================
    // 小工具
    // ==================================================================

    private static String displayNameOf(Context ctx, Uri uri) {
        String name = null;
        try {
            try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    name = c.getString(0);
                }
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.trim().isEmpty()) {
            name = uri.getLastPathSegment();
        }
        return name;
    }

    private static File canonical(File f) {
        try {
            return f.getCanonicalFile();
        } catch (Exception e) {
            return f;
        }
    }

    /**
     * 路径显示：把 App 私有根换成 {@code app:}，剩下的照原样。
     *
     * <p>能往上翻到 /data/user/0/包名 之后，整条绝对路径很长，窄屏会折行；
     * 缩成 {@code app:/files/home} 既短又能看出层级。
     */
    private static String displayPath(Context ctx, File f) {
        String p = f.getAbsolutePath();
        try {
            String base = canonical(ceiling(ctx)).getAbsolutePath();
            if (p.equals(base)) {
                return "app:";
            }
            if (p.startsWith(base + File.separator)) {
                return "app:" + p.substring(base.length());
            }
        } catch (Throwable ignored) {
        }
        return p;
    }

    private static String humanSize(long bytes) {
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
        return String.format(Locale.US, "%.1f %s", v, u[i]);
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
