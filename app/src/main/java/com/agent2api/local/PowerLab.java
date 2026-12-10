package com.agent2api.local;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.view.View;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.Locale;

/**
 * 省电策略实验室：只读诊断 + 可选的 root 一键修复。
 *
 * <p>为什么需要这个：MIUI 的 GreezeManager 会在 App 退到后台约 35 秒后
 * 冻结整个 uid（`cgroup.freeze=1`、`reason: greeze`），网关端口还在监听
 * 但一行代码都不执行，AI 智能体就卡在「正在思考」。实测把 App 设成
 * 「无限制」后不再冻结。
 *
 * <p>MIUI 把每应用的省电策略存在它自己的数据库里：
 * <pre>
 * /data/data/com.miui.powerkeeper/databases/user_configure.db
 *   userTable(pkgName, bgControl)
 *   bgControl = 'noRestrict'  → 界面上的「无限制」
 *   bgControl = 'miuiAuto'    → 「智能限制」（默认，会被 greeze 冻）
 * </pre>
 * 这是 AOSP 白名单（{@code isIgnoringBatteryOptimizations}）之外的另一层，
 * 标准 API 碰不到，所以只能靠 root 写库，或者用户手点设置页。
 *
 * <p>面板分三块：
 * <ol>
 *   <li>只读诊断：当前策略、AOSP 白名单、MILLET 名单</li>
 *   <li>可复制的 adb / Shizuku 命令（没 root 也能用）</li>
 *   <li>root 一键设「无限制」（改系统数据库，会先弹确认）</li>
 * </ol>
 */
final class PowerLab {

    private static final String TAG = "MagpiePowerLab";

    /** MIUI 省电策略数据库。 */
    private static final String PKG = "com.miui.powerkeeper";
    private static final String DB_PATH =
            "/data/data/" + PKG + "/databases/user_configure.db";

    /** 界面上的「无限制」。 */
    private static final String NO_RESTRICT = "noRestrict";

    private PowerLab() {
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
        root.addView(ui.text("省电策略实验室", 17, M3.ON_SURFACE, true));

        View intro = ui.banner(R.drawable.ic_zap,
                "小米 / 澎湃OS 会在后台约 35 秒后冻结整个 App，网关端口还在但不执行代码。"
                        + "设成「无限制」后不再冻结。这里能看到系统里到底记的是什么。");
        root.addView(intro);

        // ---- 一、只读诊断 ----
        root.addView(ui.groupTitle(R.drawable.ic_activity, "当前状态"));

        final LinearLayout statusBox = ui.column();
        statusBox.setLayoutParams(ui.matchWrap(4));
        root.addView(statusBox);

        TextView refresh = ui.pill("重新读取", M3.SECONDARY_CONTAINER, M3.ON_SECONDARY_CONTAINER);
        refresh.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        LinearLayout.LayoutParams rlp = ui.matchWrap(10);
        refresh.setLayoutParams(rlp);
        root.addView(refresh);

        // ---- 息屏省电（实验室）----
        root.addView(ui.groupTitle(R.drawable.ic_battery, "息屏省电（实验）"));

        TextView wsHint = ui.text("网关运行时一直持有 CPU 唤醒锁（否则息屏后 AI 请求会断）。"
                        + "打开这项后：息屏且连续没有 AI 请求超过设定时间，就释放唤醒锁让手机深度休眠；"
                        + "一亮屏或新请求进来立刻恢复。\n"
                        + "代价：息屏期间第一个请求可能慢一点（等 CPU 醒），偶发超时重试一次即可。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        wsHint.setLineSpacing(ui.dp(2), 1f);
        wsHint.setLayoutParams(ui.matchWrap(8));
        root.addView(wsHint);

        final android.widget.Switch wsSw = new android.widget.Switch(act);
        wsSw.setText("息屏闲置后释放 CPU 唤醒锁");
        wsSw.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13.5f));
        wsSw.setTextColor(ui.col(M3.ON_SURFACE));
        wsSw.setChecked(Prefs.wakeSaverEnabled(act));
        root.addView(wsSw);

        final TextView wsMin = ui.text("", 11.5f, M3.ON_SURFACE_VARIANT, false);
        wsMin.setLayoutParams(ui.matchWrap(6));
        root.addView(wsMin);

        final TextView wsMinBtn = ui.pill(Prefs.wakeSaverMinutes(act) + " 分钟",
                M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        wsMinBtn.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        LinearLayout.LayoutParams wmlp = ui.matchWrap(8);
        wsMinBtn.setLayoutParams(wmlp);
        root.addView(wsMinBtn);

        final Runnable wsUpdate = () -> {
            boolean on = Prefs.wakeSaverEnabled(act);
            wsMin.setText(on
                    ? "当前：息屏且闲置超过 " + Prefs.wakeSaverMinutes(act)
                      + " 分钟就释放唤醒锁，亮屏立即恢复。重启网关后生效。"
                    : "当前：关闭。网关会一直持有唤醒锁以保证息屏后仍能响应请求。");
            wsMinBtn.setEnabled(on);
            wsMinBtn.setAlpha(on ? 1f : 0.5f);
        };
        wsUpdate.run();

        wsSw.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setWakeSaverEnabled(act, checked);
            wsUpdate.run();
            android.widget.Toast.makeText(act,
                    checked ? "已开启，重启网关后生效" : "已关闭",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        wsMinBtn.setOnClickListener(v -> {
            final android.widget.EditText input = new android.widget.EditText(act);
            input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            input.setText(String.valueOf(Prefs.wakeSaverMinutes(act)));
            input.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13f));
            input.setHint("分钟（1-240）");
            android.app.AlertDialog dd = new android.app.AlertDialog.Builder(act)
                    .setTitle("闲置多少分钟后释放")
                    .setView(input)
                    .setPositiveButton("保存", (d, w) -> {
                        try {
                            int m = Integer.parseInt(input.getText().toString().trim());
                            Prefs.setWakeSaverMinutes(act, m);
                            wsMinBtn.setText(Prefs.wakeSaverMinutes(act) + " 分钟");
                            wsUpdate.run();
                        } catch (Exception ignored) {
                        }
                    })
                    .setNegativeButton("取消", null)
                    .create();
            styleDialog(act, ui, dd);
            dd.show();
        });

        // ---- 防冻结（实验）：静音音频保活 ----
        root.addView(ui.groupTitle(R.drawable.ic_shield_check, "防冻结（实验）"));

        TextView saIntro = ui.text("这一组是给「后台老被系统冻结」的人用的：会占用一点电量和系统资源，"
                        + "换来的是后台更不容易被清理。如果你没有遇到后台被杀，保持关闭即可。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        saIntro.setLineSpacing(ui.dp(2), 1f);
        saIntro.setLayoutParams(ui.matchWrap(8));
        root.addView(saIntro);

        TextView saHint = ui.text("让系统把本软件当成「正在播放的音频应用」，后台冻结会明显宽松。\n"
                        + "音频是绝对静音的，听不见、不占扬声器，但会持续占用一个音频通道，"
                        + "会有轻微耗电——这是换取保活的代价。\n"
                        + "检测到你在放音乐或通话时会自动让出，不会打断你。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        saHint.setLineSpacing(ui.dp(2), 1f);
        saHint.setLayoutParams(ui.matchWrap(8));
        root.addView(saHint);

        final android.widget.Switch saSw = new android.widget.Switch(act);
        saSw.setText("启用静音音频保活");
        saSw.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13.5f));
        saSw.setTextColor(ui.col(M3.ON_SURFACE));
        saSw.setChecked(Prefs.silentAudio(act));
        root.addView(saSw);

        final TextView saStatus = ui.text("", 11.5f, M3.ON_SURFACE_VARIANT, false);
        saStatus.setLayoutParams(ui.matchWrap(6));
        root.addView(saStatus);

        final Runnable saUpdate = () -> saStatus.setText(silentAudioStatus(act));
        saUpdate.run();

        saSw.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setSilentAudio(act, checked);
            if (checked) {
                SilentAudio.start(act);
            } else {
                SilentAudio.stop(act);
            }
            saUpdate.run();
            android.widget.Toast.makeText(act,
                    checked ? "已开启静音音频保活" : "已关闭静音音频保活",
                    android.widget.Toast.LENGTH_SHORT).show();
        });

        // ---- 无障碍防冻结通道（不读屏）----
        TextView a11yHint = ui.text("绑定一个不读取屏幕内容的无障碍服务，让系统把本软件当成「正在辅助用户」"
                        + "的应用，进程优先级更高，抗后台清理效果最明显。\n"
                        + "此服务不读屏、不监听按键、不收集任何信息。\n"
                        + "需要你手动去系统设置里勾选，且部分系统会在通知栏常驻提示。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        a11yHint.setLineSpacing(ui.dp(2), 1f);
        a11yHint.setLayoutParams(ui.matchWrap(8));
        root.addView(a11yHint);

        final android.widget.Switch a11ySw = new android.widget.Switch(act);
        a11ySw.setText("无障碍防冻结通道（不读屏）");
        a11ySw.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(13.5f));
        a11ySw.setTextColor(ui.col(M3.ON_SURFACE));
        a11ySw.setChecked(Prefs.a11yKeepAlive(act));
        root.addView(a11ySw);

        final TextView a11yStatus = ui.text("", 11.5f, M3.ON_SURFACE_VARIANT, false);
        a11yStatus.setLayoutParams(ui.matchWrap(6));
        root.addView(a11yStatus);

        final TextView a11yBtn = ui.pill("去系统设置开启", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        a11yBtn.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        LinearLayout.LayoutParams a11yLp = ui.matchWrap(8);
        a11yBtn.setLayoutParams(a11yLp);
        root.addView(a11yBtn);

        final Runnable a11yUpdate = () -> a11yStatus.setText(a11yStatus(act));
        a11yUpdate.run();

        final Runnable openA11y = () -> {
            try {
                act.startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                toast(act, "请在列表里找到 Magpie 并打开");
            } catch (Exception e) {
                toast(act, "打不开系统设置，请手动去 设置 → 无障碍");
            }
        };

        a11ySw.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setA11yKeepAlive(act, checked);
            if (checked) {
                // 无障碍服务不能靠代码直接开，跳系统设置让用户勾选
                openA11y.run();
            } else {
                AccessibilityKeepAlive.disableSelfIfConnected();
                toast(act, "已关闭无障碍防冻结通道");
            }
            a11yUpdate.run();
        });
        a11yBtn.setOnClickListener(v -> openA11y.run());

        // ---- 二、adb / Shizuku 命令 ----
        root.addView(ui.groupTitle(R.drawable.ic_terminal, "adb / Shizuku 命令"));

        TextView cmdHint = ui.text("没有 root 时，用 adb 或 Shizuku 执行下面这些。"
                        + "Shizuku 的「终端」里直接粘贴即可。",
                12, M3.ON_SURFACE_VARIANT, false);
        cmdHint.setLineSpacing(ui.dp(2), 1f);
        cmdHint.setLayoutParams(ui.matchWrap(4));
        root.addView(cmdHint);

        final String diagCmd =
                "settings get system MILLET_NO_RESTRICT_APP\n"
                        + "dumpsys deviceidle whitelist | grep com.agent2api.local\n"
                        + "dumpsys power | grep -i \"magpie\"";
        root.addView(cmdBlock(act, ui, "诊断（只读）", diagCmd));

        final String fixCmd =
                "settings put system MILLET_NO_RESTRICT_APP \"$(settings get system "
                        + "MILLET_NO_RESTRICT_APP),com.agent2api.local\"";
        root.addView(cmdBlock(act, ui, "把包名加进 MILLET 名单（需 ADB/Shizuku）", fixCmd));

        final String cacheCmd =
                "device_config put activity_manager cached_apps_freezer disabled\n"
                        + "device_config put activity_manager max_cached_processes 1000\n"
                        + "cmd appops set com.agent2api.local RUN_ANY_IN_BACKGROUND allow\n"
                        + "am set-standby-bucket com.agent2api.local active";
        root.addView(cmdBlock(act, ui, "缓存冻结 / 进程上限 / 后台权限（通用，需 ADB/Shizuku）", cacheCmd));

        TextView fixNote = ui.text("注意：MILLET 名单只是镜像，真正的开关是 MIUI 省电策略里的"
                        + "「无限制」。上面这条命令不一定生效，只作为没 root 时的尝试。",
                11, M3.ON_SURFACE_VARIANT, false);
        fixNote.setLineSpacing(ui.dp(2), 1f);
        fixNote.setLayoutParams(ui.matchWrap(4));
        root.addView(fixNote);

        // ---- 三、Shizuku ----
        root.addView(ui.groupTitle(R.drawable.ic_shield_check, "Shizuku（免 root 授权）"));

        TextView szHint = ui.text("装了 Shizuku 并授权后，壳能以 shell 或 root 身份执行命令。"
                        + "如果 Shizuku 是用 root 启动的，就能直接改 MIUI 省电策略。",
                12, M3.ON_SURFACE_VARIANT, false);
        szHint.setLineSpacing(ui.dp(2), 1f);
        szHint.setLayoutParams(ui.matchWrap(4));
        root.addView(szHint);

        final LinearLayout szBox = ui.column();
        szBox.setLayoutParams(ui.matchWrap(6));
        root.addView(szBox);

        LinearLayout szBtns = ui.row();
        szBtns.setLayoutParams(ui.matchWrap(8));
        TextView szAuth = ui.pill("Shizuku 授权", M3.SECONDARY_CONTAINER, M3.ON_SECONDARY_CONTAINER);
        szAuth.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        szBtns.addView(szAuth);
        TextView szOpen = ui.pill("打开 Shizuku", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        szOpen.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        LinearLayout.LayoutParams solp = ui.wrap();
        solp.leftMargin = ui.dp(8);
        szBtns.addView(szOpen, solp);

        // 一键执行：用 Shizuku 把上面那几条 adb 指令跑掉，不用自己复制粘贴
        TextView szRun = ui.pill("一键执行命令", M3.PRIMARY, M3.ON_PRIMARY);
        szRun.setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7));
        LinearLayout.LayoutParams srlp = ui.wrap();
        srlp.leftMargin = ui.dp(8);
        szRun.setOnClickListener(v -> runAdbCommands(act, ui, szBox));
        szBtns.addView(szRun, srlp);
        root.addView(szBtns);

        // ---- 四、root 一键修复 ----
        root.addView(ui.groupTitle(R.drawable.ic_zap, "一键设为「无限制」"));

        TextView rootHint = ui.text("直接改 MIUI 的省电策略数据库，等于替你在设置里点了「无限制」。"
                        + "改完会尝试重启 PowerKeeper 让它重读。",
                12, M3.ON_SURFACE_VARIANT, false);
        rootHint.setLineSpacing(ui.dp(2), 1f);
        rootHint.setLayoutParams(ui.matchWrap(4));
        root.addView(rootHint);

        TextView fix = ui.pill("设为无限制", M3.PRIMARY, M3.ON_PRIMARY);
        fix.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(12));
        fix.setLayoutParams(ui.matchWrap(10));
        fix.setClickable(true);
        fix.setFocusable(true);
        root.addView(fix);

        // ---- 四、打开系统设置 ----
        TextView openSettings = ui.pill("打开系统省电设置", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        openSettings.setPadding(ui.dp(18), ui.dp(9), ui.dp(18), ui.dp(9));
        openSettings.setLayoutParams(ui.matchWrap(8));
        root.addView(openSettings);

        AlertDialog dlg = new AlertDialog.Builder(act)
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        styleDialog(act, ui, dlg);
        dlg.show();

        // ---- 行为 ----
        Runnable load = () -> {
            loadStatus(act, ui, statusBox);
            loadShizuku(act, ui, szBox);
        };
        refresh.setOnClickListener(v -> load.run());
        load.run();

        szAuth.setOnClickListener(v -> {
            if (!ShizukuShell.available()) {
                toast(act, "Shizuku 未运行，请先安装并启动 Shizuku");
                ShizukuShell.openApp(act);
                return;
            }
            toast(act, "正在请求 Shizuku 授权…");
            ShizukuShell.request(act, granted -> act.runOnUiThread(() -> {
                toast(act, granted ? "Shizuku 已授权" : "授权被拒绝");
                load.run();
            }));
        });

        szOpen.setOnClickListener(v -> ShizukuShell.openApp(act));

        openSettings.setOnClickListener(v -> {
            try {
                act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e) {
                toast(act, "打不开系统设置：" + e.getMessage());
            }
        });

        fix.setOnClickListener(v -> {
            // 先给即时反馈：万一下一步的对话框因为系统原因没弹出来，
            // 用户至少能看到「点了有反应」，而不是以为按钮坏了。
            toast(act, "准备修改省电策略…");
            try {
                confirmAndFix(act, ui, dlg, statusBox);
            } catch (Throwable e) {
                Log.w(TAG, "打开确认框失败", e);
                toast(act, "打不开确认框：" + e.getClass().getSimpleName());
            }
        });
    }

    private static TextView sectionTitle(Activity act, Ui ui, String s) {
        TextView t = ui.text(s, 12.5f, M3.PRIMARY, true);
        t.setLayoutParams(ui.matchWrap(14));
        return t;
    }

    /** 一段可复制的等宽命令块。 */
    private static LinearLayout cmdBlock(final Activity act, final Ui ui,
                                         String label, final String cmd) {
        LinearLayout box = ui.column();
        box.setBackground(ui.roundStroke(ui.col(M3.SURFACE_CONTAINER), 12,
                ui.col(M3.OUTLINE_VARIANT), 1));
        int p = ui.dp(10);
        box.setPadding(p, p, p, p);
        box.setLayoutParams(ui.matchWrap(6));

        TextView l = ui.text(label, 11, M3.ON_SURFACE_VARIANT, false);
        box.addView(l);

        TextView c = ui.mono(cmd, 10.5f, M3.ON_SURFACE);
        c.setPadding(0, ui.dp(4), 0, 0);
        c.setTextIsSelectable(true);
        box.addView(c);

        TextView copy = ui.text("点这里复制", 11, M3.PRIMARY, true);
        copy.setPadding(0, ui.dp(6), 0, 0);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager)
                    act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("magpie", cmd));
            }
            toast(act, "已复制命令");
        });
        box.addView(copy);
        return box;
    }

    // ==================================================================
    // 只读诊断
    // ==================================================================

    private static void loadStatus(final Activity act, final Ui ui, final LinearLayout box) {
        box.removeAllViews();
        TextView loading = ui.text("正在读取…", 11.5f, M3.ON_SURFACE_VARIANT, false);
        box.addView(loading);

        new Thread(() -> {
            // 1) AOSP 白名单
            boolean aosp = false;
            try {
                PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
                aosp = pm != null && pm.isIgnoringBatteryOptimizations(act.getPackageName());
            } catch (Throwable ignored) {
            }

            // 2) MIUI 省电策略（需要 root 读另一个 App 的数据库）
            String bgControl = readBgControl(act);

            // 3) MILLET 名单
            String millet = execSu("settings get system MILLET_NO_RESTRICT_APP");

            // 4) greeze 相关系统键
            String freezeKey = execSu("settings get system perf_power_freeze_enable");

            final boolean fAosp = aosp;
            final String fBg = bgControl;
            final String fMillet = millet == null ? "" : millet.trim();
            final String fFreeze = freezeKey == null ? "" : freezeKey.trim();

            act.runOnUiThread(() -> {
                box.removeAllViews();
                addRow(act, ui, box, "本机品牌",
                        Build.BRAND + " / " + Build.MANUFACTURER);
                addRow(act, ui, box, "AOSP 白名单（忽略电池优化）",
                        fAosp ? "已在名单里" : "不在");
                addRow(act, ui, box, "MIUI 省电策略（bgControl）",
                        bgText(fBg));
                addRow(act, ui, box, "MILLET 名单里有本 App 吗",
                        fMillet.isEmpty() ? "读不到（需要 root）"
                                : (fMillet.contains(act.getPackageName()) ? "在" : "不在"));
                addRow(act, ui, box, "perf_power_freeze_enable",
                        fFreeze.isEmpty() ? "读不到" : fFreeze);
            });
        }, "magpie-powerlab").start();
    }

    private static String bgText(String bg) {
        if (bg == null) {
            return "读不到（需要 root）";
        }
        switch (bg) {
            case NO_RESTRICT:
                return "noRestrict（无限制 ✅ 不会被冻结）";
            case "miuiAuto":
                return "miuiAuto（智能限制 ⚠️ 会被 greeze 冻）";
            case "restrictAll":
                return "restrictAll（限制全部 ⚠️）";
            case "restrictBackground":
                return "restrictBackground（限制后台 ⚠️）";
            default:
                return bg;
        }
    }

    /** 无障碍防冻结通道的状态文案。 */
    private static String a11yStatus(Context act) {
        if (AccessibilityKeepAlive.isConnected()) {
            return "当前：已连接";
        }
        if (Prefs.a11yKeepAlive(act)) {
            return "当前：已在系统设置里开启但未连接";
        }
        return "当前：已关闭";
    }

    /** 静音音频保活的状态文案（给「防冻结（实验）」状态行用）。 */
    private static String silentAudioStatus(Context act) {
        if (!Prefs.silentAudio(act)) {
            return "当前：已关闭";
        }
        if (SilentAudio.isYielding()) {
            return "当前：已避让（检测到音乐或通话）";
        }
        if (SilentAudio.isRunning()) {
            return "当前：运行中";
        }
        return "当前：已关闭";
    }

    /** 读 Shizuku 状态并显示。 */
    private static void loadShizuku(final Activity act, final Ui ui, final LinearLayout box) {
        box.removeAllViews();
        new Thread(() -> {
            final String desc = ShizukuShell.describe();
            final int uid = ShizukuShell.uid();
            act.runOnUiThread(() -> {
                box.removeAllViews();
                addRow(act, ui, box, "Shizuku 状态", desc);
                if (uid >= 0) {
                    addRow(act, ui, box, "当前身份",
                            uid == 0 ? "root（可改 MIUI 省电策略）"
                                    : uid == 2000 ? "shell（不能读写别的 App 数据）"
                                    : "uid=" + uid);
                }
            });
        }, "magpie-shizuku-status").start();
    }

    private static void addRow(Activity act, Ui ui, LinearLayout box, String k, String v) {
        LinearLayout row = ui.column();
        row.setLayoutParams(ui.matchWrap(6));
        TextView key = ui.text(k, 11, M3.ON_SURFACE_VARIANT, false);
        row.addView(key);
        TextView val = ui.text(v, 12.5f, M3.ON_SURFACE, true);
        val.setTextIsSelectable(true);
        val.setPadding(0, ui.dp(2), 0, 0);
        row.addView(val);
        box.addView(row);
    }

    // ==================================================================
    // root：读 / 写 MIUI 省电策略
    // ==================================================================

    /** 读 magpie 的 bgControl。需要 root（数据库属于另一个 App）。 */
    private static String readBgControl(Context ctx) {
        File tmp = new File(ctx.getCacheDir(), "pl_user_configure.db");
        try {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            if (!execSuOk("cp " + DB_PATH + " " + tmp.getAbsolutePath())) {
                return null;
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.setReadable(true);
            SQLiteDatabase db = SQLiteDatabase.openDatabase(
                    tmp.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            try {
                Cursor c = db.rawQuery(
                        "select bgControl from userTable where pkgName=?",
                        new String[]{ctx.getPackageName()});
                try {
                    return c.moveToFirst() ? c.getString(0) : null;
                } finally {
                    c.close();
                }
            } finally {
                db.close();
            }
        } catch (Throwable e) {
            Log.w(TAG, "读 bgControl 失败: " + e);
            return null;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /** 弹确认，然后写库。 */
    private static void confirmAndFix(final Activity act, final Ui ui,
                                      final AlertDialog parent, final LinearLayout statusBox) {
        // 先确认权限：没有 su 也没有已授权的 Shizuku，改数据库一定失败，
        // 与其弹「确认修改」让人白点，不如直接说清楚该走哪条路。
        boolean canRoot = hasSuOrShizuku();
        if (!canRoot) {
            new AlertDialog.Builder(act)
                    .setTitle("需要 root 或 Shizuku")
                    .setMessage("一键修改要读写 MIUI 的省电策略数据库，必须有 root 授权"
                            + "（或已授权且以 root 身份运行的 Shizuku）。\n\n"
                            + "当前两者都不可用。可以：\n"
                            + "· 用「Shizuku 授权」装上并授权（以 root 启动最稳）\n"
                            + "· 或直接点下面「打开系统省电设置」，手动把 Magpie 设为「无限制」\n\n"
                            + "手动设置的效果和这里一键改完全一样。")
                    .setPositiveButton("打开系统省电设置", (d, w) -> {
                        try {
                            act.startActivity(new Intent(
                                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                        } catch (Throwable ignored) {
                        }
                    })
                    .setNegativeButton("知道了", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(act)
                .setTitle("修改系统省电策略？")
                .setMessage("这会直接改写 MIUI 的省电策略数据库：\n\n"
                        + DB_PATH + "\n\n"
                        + "把 " + act.getPackageName() + " 的 bgControl 改成 noRestrict（无限制），"
                        + "等于替你在系统设置里点了「无限制」。\n\n"
                        + "改完会尝试重启 PowerKeeper 让它重读。需要 root 授权。")
                .setPositiveButton("确认修改", (d, w) -> doFix(act, ui, statusBox))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void doFix(final Activity act, final Ui ui, final LinearLayout statusBox) {
        toast(act, "正在修改，请留意 root 授权弹窗…");
        new Thread(() -> {
            String err = null;
            try {
                File tmp = new File(act.getCacheDir(), "pl_user_configure.db");
                if (tmp.exists() && !tmp.delete()) {
                    throw new java.io.IOException("无法清理临时文件");
                }
                if (!execSuOk("cp " + DB_PATH + " " + tmp.getAbsolutePath())) {
                    throw new java.io.IOException("复制数据库失败（root 未授权？）");
                }
                if (!tmp.setReadable(true) || !tmp.setWritable(true)) {
                    throw new java.io.IOException("无法给临时数据库授权");
                }

                SQLiteDatabase db = SQLiteDatabase.openDatabase(
                        tmp.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE);
                try {
                    db.execSQL(
                            "insert or replace into userTable"
                                    + "(userId,pkgName,lastConfigured,bgControl)"
                                    + " values(0,?,?,?)",
                            new Object[]{act.getPackageName(),
                                    System.currentTimeMillis(), NO_RESTRICT});
                } finally {
                    db.close();
                }

                // 写回系统，恢复属主和权限（原本是 system:system 660）
                if (!execSuOk("cp " + tmp.getAbsolutePath() + " " + DB_PATH)) {
                    throw new java.io.IOException("写回数据库失败");
                }
                execSu("chown system:system " + DB_PATH);
                execSu("chmod 660 " + DB_PATH);
                // 让 PowerKeeper 重读
                execSu("am force-stop " + PKG);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
                Log.w(TAG, "设为无限制失败: " + e, e);
            }
            final String ferr = err;
            act.runOnUiThread(() -> {
                if (ferr != null) {
                    new AlertDialog.Builder(act)
                            .setTitle("修改失败")
                            .setMessage(ferr + "\n\n可以改用「打开系统省电设置」手动设成无限制。")
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    return;
                }
                toast(act, "已设为无限制，正在重新读取…");
                loadStatus(act, ui, statusBox);
            });
        }, "magpie-powerlab-fix").start();
    }

    /**
     * 用 Shizuku（或 su）把「adb / Shizuku 命令」区块里的那几条写操作跑掉。
     *
     * <p>为什么单独做这个按钮：这几条命令本来就是给「没有 magpie 自己的 root、
     * 但有 Shizuku」的用户准备的。既然 Shizuku 已授权（甚至是 root 身份），
     * 就没必要让人手动复制到终端里粘。
     */
    private static void runAdbCommands(final Activity act, final Ui ui,
                                       final LinearLayout statusBox) {
        if (!ShizukuShell.available()) {
            toast(act, "Shizuku 未运行，先安装并启动 Shizuku");
            ShizukuShell.openApp(act);
            return;
        }
        if (!ShizukuShell.granted()) {
            toast(act, "请先点「Shizuku 授权」");
            return;
        }
        toast(act, "正在通过 Shizuku 执行…");
        new Thread(() -> {
            final String pkg = act.getPackageName();
            String brand = (Build.BRAND + "/" + Build.MANUFACTURER).toLowerCase(Locale.US);
            boolean xiaomi = brand.contains("xiaomi") || brand.contains("redmi")
                    || brand.contains("poco") || brand.contains("mi");

            String millerCmd = "cur=$(settings get system MILLET_NO_RESTRICT_APP); "
                    + "case \",$cur,\" in *\"," + pkg + ",\"*) echo 已在名单;; "
                    + "*) settings put system MILLET_NO_RESTRICT_APP \"$cur," + pkg
                    + "\" && echo 已写入;; esac";

            java.util.List<String[]> cmds = new java.util.ArrayList<String[]>();
            if (xiaomi) {
                cmds.add(new String[]{"MILLET 免限制名单", millerCmd});
            }
            cmds.add(new String[]{"Doze 白名单", "cmd deviceidle whitelist +" + pkg});
            cmds.add(new String[]{"允许后台运行", "cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow"});
            cmds.add(new String[]{"允许唤醒锁", "cmd appops set " + pkg + " WAKE_LOCK allow"});
            cmds.add(new String[]{"设为活跃 bucket", "am set-standby-bucket " + pkg + " active"});
            cmds.add(new String[]{"关闭缓存冻结", "device_config put activity_manager cached_apps_freezer disabled"});
            cmds.add(new String[]{"缓存进程上限 1000", "device_config put activity_manager max_cached_processes 1000"});

            java.util.List<String[]> results = new java.util.ArrayList<String[]>();
            boolean anyFail = false;
            for (String[] c : cmds) {
                ShizukuShell.Result r = ShizukuShell.exec(c[1] + " && echo OK");
                boolean ok = r != null && r.ok();
                if (!ok) {
                    anyFail = true;
                }
                String detail = "";
                if (r != null) {
                    if (r.out != null && !r.out.trim().isEmpty()) {
                        detail = r.out.trim();
                    } else if (!ok && r.error != null) {
                        detail = r.error;
                    }
                }
                results.add(new String[]{c[0], ok ? "1" : "0", detail});
            }
            final boolean fail = anyFail;
            final java.util.List<String[]> fr = results;
            act.runOnUiThread(() -> {
                showResultDialog(act, ui, fail ? "部分命令未成功" : "已执行",
                        fr,
                        "说明：MILLET 名单只是镜像；真正的开关是各厂商省电策略里的「无限制」。"
                                + "若仍被冻结，用上面的「设为无限制」或到系统设置里手动改。");
                loadStatus(act, ui, statusBox);
            });
        }, "magpie-powerlab-adb").start();
    }

    /** 美化的执行结果弹窗：图标 + 标题 + 逐条状态胶囊 + 说明 + 圆角按钮。 */
    private static void showResultDialog(Activity act, Ui ui, String title,
                                         java.util.List<String[]> rows, String note) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = ui.dp(20);
        box.setPadding(p, ui.dp(18), p, ui.dp(6));

        LinearLayout head = ui.row();
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        boolean fail = "部分命令未成功".equals(title);
        head.addView(ui.icon(fail ? R.drawable.ic_circle_alert : R.drawable.ic_check,
                fail ? M3.ERROR : M3.TERTIARY, 22));
        TextView tv = ui.text(title, 18, M3.ON_SURFACE, true);
        LinearLayout.LayoutParams tvlp = ui.wrap();
        tvlp.leftMargin = ui.dp(10);
        head.addView(tv, tvlp);
        box.addView(head);

        box.addView(ui.spacer(6));

        for (String[] r : rows) {
            boolean ok = "1".equals(r[1]);
            LinearLayout row = ui.row();
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(ui.dp(2), ui.dp(9), ui.dp(2), ui.dp(9));

            TextView label = ui.text(r[0], 13.5f, M3.ON_SURFACE, false);
            row.addView(label, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView chip = ui.pill(ok ? "成功" : "失败",
                    ok ? M3.TERTIARY_CONTAINER : M3.ERROR_CONTAINER,
                    ok ? M3.ON_TERTIARY_CONTAINER : M3.ON_ERROR_CONTAINER);
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Ui.spPxOf(act, 11.5f));
            chip.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
            row.addView(chip);
            box.addView(row);

            if (r.length > 2 && r[2] != null && !r[2].isEmpty()) {
                TextView det = ui.text(r[2], 10.5f, M3.ON_SURFACE_VARIANT, false);
                det.setPadding(ui.dp(2), 0, 0, ui.dp(6));
                box.addView(det);
            }
            box.addView(ui.thinDivider());
        }

        TextView n = ui.text(note, 11.5f, M3.ON_SURFACE_VARIANT, false);
        n.setLineSpacing(ui.dp(2), 1f);
        n.setPadding(ui.dp(2), ui.dp(10), ui.dp(2), 0);
        box.addView(n);

        final AlertDialog dlg = new AlertDialog.Builder(act)
                .setView(box)
                .setPositiveButton("好", null)
                .create();
        dlg.setOnShowListener(d -> {
            try {
                if (dlg.getWindow() != null) {
                    dlg.getWindow().setBackgroundDrawable(ui.dialogBg());
                    dlg.getWindow().setDimAmount(0.5f);
                }
                android.widget.Button b =
                        dlg.getButton(AlertDialog.BUTTON_POSITIVE);
                if (b != null) {
                    b.setTextColor(ui.col(M3.PRIMARY));
                    b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                            Ui.spPxOf(act, 14f));
                    b.setAllCaps(false);
                    b.setTypeface(b.getTypeface(), android.graphics.Typeface.BOLD);
                    b.setPadding(ui.dp(22), ui.dp(10), ui.dp(22), ui.dp(10));
                    b.setBackground(ui.dialogBtnBg());
                }
            } catch (Throwable ignored) {
            }
        });
        dlg.show();
    }

    // ==================================================================
    // su 工具
    // ==================================================================

    /**
     * 跑一条特权命令：先用 Shizuku（免 root，需授权），不行再试 su。
     *
     * <p>顺序很重要：Shizuku 只要用户点一次授权就行，覆盖面比 root 大；
     * root 需要手机已 root 并弹 magisk 授权。
     */
    private static String execSu(String cmd) {
        // 1) Shizuku
        if (ShizukuShell.available() && ShizukuShell.granted()) {
            ShizukuShell.Result r = ShizukuShell.exec(cmd);
            if (r.ok() || r.code >= 0) {
                return r.out;
            }
        }
        // 2) su
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            p.waitFor();
            return sb.toString().trim();
        } catch (Throwable e) {
            Log.w(TAG, "su 执行失败: " + cmd + " → " + e);
            return null;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    /** 跑一条特权命令，只看退出码是否为 0。同样 Shizuku 优先。 */
    /** 是否有可用的提权通道（su 或已授权 Shizuku）。 */
    private static boolean hasSuOrShizuku() {
        try {
            if (ShizukuShell.available() && ShizukuShell.granted()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Throwable e) {
            return false;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static boolean execSuOk(String cmd) {
        if (ShizukuShell.available() && ShizukuShell.granted()) {
            ShizukuShell.Result r = ShizukuShell.exec(cmd);
            if (r.ok()) {
                return true;
            }
            // Shizuku 明确失败（非 -1 不可用）就不再试 su，避免重复弹窗
            if (r.code > 0) {
                return false;
            }
        }
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Throwable e) {
            return false;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    // ==================================================================

    private static void styleDialog(Activity act, Ui ui, AlertDialog dlg) {
        try {
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(ui.dialogBg());
            }
        } catch (Exception ignored) {
        }
    }

    private static void toast(Activity act, String s) {
        android.widget.Toast.makeText(act, s, android.widget.Toast.LENGTH_SHORT).show();
    }
}
