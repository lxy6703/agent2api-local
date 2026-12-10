package com.agent2api.local;

import android.app.Activity;
import android.app.Dialog;
import android.os.Build;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「设备兼容性」面板：直接告诉用户本机能不能跑插件运行时。
 *
 * <p>结论是硬性的：Android 11 及以下（API ≤ 30）的内核没有
 * {@code close_range}（arm64 syscall 436，Linux 5.9 才有），
 * bun 启动时会调用它，被 seccomp 直接 SIGSYS 杀掉，进程秒退。
 * 实测 bun 1.0.30 / 1.1.38 / 1.4.2 二进制里都含 436 调用，降级无效，
 * 所以这里不再提供任何"下载/降级"入口，只说明原因和替代做法。
 */
final class DeviceCompatSheet {

    private DeviceCompatSheet() {
    }

    /** 插件运行时是否可用（Android 12 / API 31 起）。 */
    static boolean pluginRuntimeOk() {
        return Build.VERSION.SDK_INT >= 31;
    }

    static void show(final Activity act, final Ui ui) {
        final int sdk = Build.VERSION.SDK_INT;
        final boolean ok = sdk >= 31;

        SheetPanel.show(act, ui, "设备兼容性",
                "本机 Android " + android.os.Build.VERSION.RELEASE
                        + "（API " + sdk + "）· " + Build.MODEL,
                new SheetPanel.Body() {
                    @Override
                    public void build(LinearLayout list, final Dialog dlg) {
                        if (ok) {
                            TextView good = ui.text("插件运行时：正常", 14,
                                    M3.TERTIARY, true);
                            list.addView(good, ui.matchWrap(8));
                            TextView d = ui.text("本机系统支持 bun 运行时，"
                                            + "插件安装与使用不受限制。",
                                    12, M3.ON_SURFACE_VARIANT, false);
                            d.setLineSpacing(ui.dp(2), 1f);
                            list.addView(d, ui.matchWrap(10));
                            return;
                        }

                        TextView bad = ui.text("插件运行时：不可用", 14,
                                M3.ERROR, true);
                        list.addView(bad, ui.matchWrap(8));

                        TextView why = ui.text(
                                "Android 11 及以下的系统内核缺少 close_range 系统调用"
                                        + "（arm64 编号 436，Linux 5.9 才加入）。"
                                        + "bun 运行时一启动就要用它批量关闭文件描述符，"
                                        + "被系统的 seccomp 安全策略直接终止（SIGSYS），进程秒退。\n\n"
                                        + "实测 bun 1.0.30 / 1.1.38 / 1.4.2 三个版本的二进制里"
                                        + "都含这个调用，所以降级内核或换 bun 版本都没用；"
                                        + "官方 bun 也只有 Linux（glibc）构建，安卓本身跑不了。\n\n"
                                        + "这是系统内核限制，与 App 无关，App 侧无法绕过。",
                                12, M3.ON_SURFACE_VARIANT, false);
                        why.setLineSpacing(ui.dp(3), 1f);
                        list.addView(why, ui.matchWrap(12));

                        list.addView(ui.groupTitle(R.drawable.ic_check, "仍然可以正常使用"));
                        TextView can = ui.text(
                                "· 内置供应商：手动添加 key 直接调用\n"
                                        + "· 用量统计、费用、缓存命中、额度查看\n"
                                        + "· 自动签到、脱敏、路由、局域网共享\n"
                                        + "· 存储分析、诊断端口等全部功能",
                                12, M3.ON_SURFACE, false);
                        can.setLineSpacing(ui.dp(3), 1f);
                        list.addView(can, ui.matchWrap(10));

                        // ---- 实用替代路径 ----
                        list.addView(ui.groupTitle(R.drawable.ic_external_link, "不在 App 里也能用"));

                        TextView t1 = ui.text(
                                "① 打不开 magpie 网页后台时，用浏览器打开\n"
                                        + "App 内的网页界面依赖插件运行时，可能白屏或转圈。"
                                        + "这时点下面的按钮复制链接，粘到手机浏览器（或电脑浏览器，"
                                        + "需先开局域网共享）里打开即可，功能完全一样。",
                                12, M3.ON_SURFACE, false);
                        t1.setLineSpacing(ui.dp(3), 1f);
                        list.addView(t1, ui.matchWrap(8));

                        final String url = GatewayService.webUrl(act);
                        TextView addr = ui.text(url, 10.5f, M3.ON_SURFACE_VARIANT, false);
                        addr.setLineSpacing(ui.dp(2), 1f);
                        addr.setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(6));
                        list.addView(addr, ui.matchWrap(6));

                        TextView copy = ui.pill("复制网页地址", M3.PRIMARY_CONTAINER,
                                M3.ON_PRIMARY_CONTAINER);
                        copy.setGravity(android.view.Gravity.CENTER);
                        copy.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9));
                        copy.setLayoutParams(ui.matchWrap(8));
                        copy.setOnClickListener(new android.view.View.OnClickListener() {
                            @Override
                            public void onClick(android.view.View v) {
                                try {
                                    android.content.ClipboardManager cm =
                                            (android.content.ClipboardManager) act.getSystemService(
                                                    android.content.Context.CLIPBOARD_SERVICE);
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                            "magpie", url));
                                    android.widget.Toast.makeText(act, "已复制，粘到浏览器打开",
                                            android.widget.Toast.LENGTH_SHORT).show();
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                        list.addView(copy);

                        TextView t2 = ui.text(
                                "② 网页里装不上插件时，用「导入本地插件」\n"
                                        + "在电脑或浏览器里下载好插件包（.tgz，或解压后的文件夹），"
                                        + "传到手机后用 App 的「菜单 → 插件 → 导入本地插件」安装，"
                                        + "这条路不走 bun 的在线安装，成功率更高。",
                                12, M3.ON_SURFACE, false);
                        t2.setLineSpacing(ui.dp(3), 1f);
                        list.addView(t2, ui.matchWrap(14));

                        TextView tip = ui.text(
                                "想彻底解决插件问题，只能把手机系统升级到 Android 12 及以上。",
                                11.5f, M3.ON_SURFACE_VARIANT, false);
                        tip.setLineSpacing(ui.dp(2), 1f);
                        list.addView(tip, ui.matchWrap(10));
                    }
                });
    }
}
