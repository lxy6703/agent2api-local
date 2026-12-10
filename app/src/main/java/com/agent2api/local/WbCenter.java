package com.agent2api.local;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 「账号管理」页：WorkBuddy 签到中心。
 *
 * <p>布局照用户给的参考图：顶部可用积分大卡 → 签到中心三列汇总 → 六行功能 →
 * 底部两个按钮。数据全部走 {@link WbApi}，凭据直接复用 magpie 已登录的账号，
 * 不需要在这里再扫码。
 */
final class WbCenter {

    private WbCenter() {
    }

    // ---- 需要在数据回来后刷新的控件 ----
    private static TextView tvCredits, tvCreditsSub, tvCreditsSide;
    private static TextView tvIn, tvUsed, tvNet;
    private static TextView tvSignVal, tvSignSub;
    private static TextView tvTravelVal, tvTravelSub;
    private static TextView tvBoxVal, tvBoxSub;
    private static TextView tvLotteryVal, tvLotterySub;
    private static TextView tvStreakVal, tvStreakSub;
    private static TextView tvChatVal, tvChatSub;
    private static TextView btnSign, btnRefresh, acctSwitchRef;

    static void show(final Activity act, final Ui ui) {
        autoRan = false;
        final Dialog dlg = new Dialog(act, R.style.Theme_Magpie_Sheet);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.pageBg());

        // ---------- 顶栏 ----------
        LinearLayout header = ui.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(6));

        TextView back = ui.text("‹", 26, M3.ON_SURFACE, false);
        back.setGravity(Gravity.CENTER);
        back.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        });
        header.addView(back);

        TextView title = ui.text("账号管理", 19, M3.ON_SURFACE, true);
        title.setGravity(Gravity.CENTER);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView settings = ui.text("账号设置", 12.5f, M3.ON_SURFACE_VARIANT, false);
        settings.setPadding(ui.dp(8), ui.dp(6), ui.dp(4), ui.dp(6));
        settings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAccountInfo(act, ui);
            }
        });
        header.addView(settings);
        root.addView(header);

        // ---------- 可滚动内容 ----------
        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(28));
        scroll.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 可用积分大卡 ----
        LinearLayout creditCard = new LinearLayout(act);
        creditCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(mix(ui.col(M3.PRIMARY_CONTAINER), ui.col(M3.SURFACE), 0.55f));
        cbg.setCornerRadius(ui.dp(22));
        creditCard.setBackground(cbg);
        creditCard.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(14));

        creditCard.addView(ui.text("可用积分", 13, M3.ON_SURFACE_VARIANT, false));

        LinearLayout numRow = ui.row();
        numRow.setGravity(Gravity.CENTER_VERTICAL);
        tvCredits = ui.text("—", 40, M3.ON_SURFACE, true);
        tvCredits.setIncludeFontPadding(false);
        tvCredits.setPadding(0, ui.dp(4), 0, ui.dp(6));
        numRow.addView(tvCredits, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        numRow.addView(buildSeg(act, ui));
        creditCard.addView(numRow);

        LinearLayout cRow = ui.row();
        cRow.setGravity(Gravity.CENTER_VERTICAL);
        tvCreditsSub = ui.text("读取中…", 12, M3.ON_SURFACE_VARIANT, false);
        tvCreditsSub.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPackages(act, ui);
            }
        });
        cRow.addView(tvCreditsSub);
        cRow.addView(new View(act), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));
        tvCreditsSide = ui.text("", 11, M3.ON_SURFACE_VARIANT, false);
        cRow.addView(tvCreditsSide);
        creditCard.addView(cRow);
        body.addView(creditCard);

        // ---- 签到中心 ----
        LinearLayout secRow = ui.row();
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        secRow.setPadding(ui.dp(4), ui.dp(18), ui.dp(4), ui.dp(8));
        secRow.addView(ui.text("签到中心", 20, M3.ON_SURFACE, true));
        secRow.addView(new View(act), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));
        final TextView acctSwitch = ui.text("全部账号 ⌄", 12.5f, M3.ON_SURFACE_VARIANT, false);
        acctSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAccountPicker(act, ui, dlg);
            }
        });
        acctSwitchRef = acctSwitch;
        secRow.addView(acctSwitch);
        body.addView(secRow);

        // ---- 三列汇总 ----
        LinearLayout stat = ui.row();
        GradientDrawable sbg = ui.card(18);
        stat.setBackground(sbg);
        stat.setPadding(ui.dp(6), ui.dp(14), ui.dp(6), ui.dp(14));
        tvIn = addStat(act, ui, stat, "今日收到");
        tvUsed = addStat(act, ui, stat, "今日使用");
        tvNet = addStat(act, ui, stat, "净变动");
        body.addView(stat);

        // ---- 六行功能 ----
        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, ui.dp(8), 0, 0);

        View r1 = row(act, ui, list, R.drawable.ic_check, "每日签到", "读取中…");
        r1.setOnClickListener(v -> doSign(act, ui));
        tvSignSub = subOf(r1);
        tvSignVal = valOf(r1);

        View r2 = row(act, ui, list, R.drawable.ic_route, "猫猫旅行", "读取中…");
        r2.setOnClickListener(v -> doTravel(act, ui));
        tvTravelSub = subOf(r2);
        tvTravelVal = valOf(r2);

        View r3 = row(act, ui, list, R.drawable.ic_package, "能量盲盒", "读取中…");
        r3.setOnClickListener(v -> doBox(act, ui));
        tvBoxSub = subOf(r3);
        tvBoxVal = valOf(r3);

        View r4 = row(act, ui, list, R.drawable.ic_trophy, "限时抽奖", "读取中…");
        r4.setOnClickListener(v -> doDraw(act, ui));
        tvLotterySub = subOf(r4);
        tvLotteryVal = valOf(r4);

        View r5 = row(act, ui, list, R.drawable.ic_rotate_cw, "连登兑换", "读取中…");
        r5.setOnClickListener(v -> doRedeem(act, ui));
        tvStreakSub = subOf(r5);
        tvStreakVal = valOf(r5);

        View r6 = row(act, ui, list, R.drawable.ic_bot, "自动对话", "读取中…");
        r6.setOnClickListener(v -> doChat(act, ui));
        tvChatSub = subOf(r6);
        tvChatVal = valOf(r6);

        body.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---------- 底部按钮 ----------
        LinearLayout bar = ui.row();
        bar.setPadding(ui.dp(14), ui.dp(8), ui.dp(14),
                ui.dp(12) + MainActivity.barHeightOf(act, "navigation_bar_height"));
        btnSign = ui.text("今日已签到", 14, M3.ON_SURFACE_VARIANT, true);
        btnSign.setGravity(Gravity.CENTER);
        btnSign.setPadding(0, ui.dp(13), 0, ui.dp(13));
        btnSign.setBackground(ui.round(ui.col(M3.SURFACE_CONTAINER_HIGH), 16));
        btnSign.setOnClickListener(v -> doSign(act, ui));
        bar.addView(btnSign, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnRefresh = ui.text("刷新状态", 14, M3.PRIMARY, true);
        btnRefresh.setGravity(Gravity.CENTER);
        btnRefresh.setPadding(0, ui.dp(13), 0, ui.dp(13));
        btnRefresh.setBackground(ui.round(mix(ui.col(M3.PRIMARY_CONTAINER),
                ui.col(M3.SURFACE), 0.5f), 16));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp.leftMargin = ui.dp(10);
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                load(act, ui);
            }
        });
        bar.addView(btnRefresh, rlp);
        root.addView(bar);

        dlg.setContentView(root);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.TOP);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
        dlg.show();
        load(act, ui);
    }

    /** 左右船型开关：自动 / 手动。 */
    private static LinearLayout buildSeg(final Activity act, final Ui ui) {
        boolean auto = Prefs.wbAuto(act);
        LinearLayout seg = ui.row();
        seg.setBackground(ui.round(ui.col(M3.SURFACE), 999));
        seg.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));

        seg.addView(segItem(act, ui, "自动", auto, new Runnable() {
            @Override
            public void run() {
                if (!Prefs.wbAuto(act)) {
                    Prefs.setWbAuto(act, true);
                    // 刚切到自动：立刻跑一轮，不用等下次启动
                    WbAuto.onLaunch(act);
                    show(act, ui);
                }
            }
        }));
        LinearLayout.LayoutParams lp = ui.wrap();
        lp.leftMargin = ui.dp(2);
        seg.addView(segItem(act, ui, "手动", !auto, new Runnable() {
            @Override
            public void run() {
                if (Prefs.wbAuto(act)) {
                    Prefs.setWbAuto(act, false);
                    show(act, ui);
                }
            }
        }), lp);
        return seg;
    }

    private static TextView segItem(Activity act, Ui ui, String label,
                                    boolean on, final Runnable r) {
        TextView t = ui.text(label, 10.5f,
                on ? M3.ON_PRIMARY : M3.ON_SURFACE_VARIANT, on);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(11), ui.dp(5), ui.dp(11), ui.dp(5));
        if (on) {
            t.setBackground(ui.round(ui.col(M3.PRIMARY), 999));
        }
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                r.run();
            }
        });
        return t;
    }

    // ------------------------------------------------------------------
    // 行
    // ------------------------------------------------------------------

    private static View row(Activity act, Ui ui, LinearLayout parent, int iconRes,
                            String name, String subText) {
        LinearLayout r = ui.row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(ui.dp(4), ui.dp(13), ui.dp(4), ui.dp(13));
        r.setTag(name);

        ImageView ic = ui.icon(iconRes, M3.ON_SURFACE_VARIANT, 20);
        r.addView(ic);

        LinearLayout col = ui.column();
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = ui.dp(12);
        TextView t = ui.text(name, 15, M3.ON_SURFACE, true);
        col.addView(t);
        TextView sub = ui.text(subText, 11.5f, M3.ON_SURFACE_VARIANT, false);
        sub.setLayoutParams(ui.matchWrap(3));
        col.addView(sub);
        r.addView(col, clp);

        LinearLayout right = ui.column();
        right.setGravity(Gravity.END);
        LinearLayout.LayoutParams rlp = ui.wrap();
        TextView val = ui.text("", 13, M3.TERTIARY, true);
        val.setGravity(Gravity.END);
        right.addView(val);
        TextView badge = ui.text("", 11, M3.ON_SURFACE_VARIANT, false);
        badge.setGravity(Gravity.END);
        badge.setLayoutParams(ui.matchWrap(3));
        right.addView(badge);
        r.addView(right, rlp);

        TextView chev = ui.text("›", 18, M3.ON_SURFACE_VARIANT, false);
        chev.setPadding(ui.dp(8), 0, 0, 0);
        r.addView(chev);

        parent.addView(r);
        View d = ui.thinDivider();
        d.setLayoutParams(ui.matchWrap(0));
        parent.addView(d);
        return r;
    }

    private static TextView subOf(View rowView) {
        LinearLayout r = (LinearLayout) rowView;
        LinearLayout col = (LinearLayout) r.getChildAt(1);
        return (TextView) col.getChildAt(1);
    }

    private static TextView valOf(View rowView) {
        LinearLayout r = (LinearLayout) rowView;
        LinearLayout right = (LinearLayout) r.getChildAt(2);
        return (TextView) right.getChildAt(0);
    }

    private static TextView addStat(Activity act, Ui ui, LinearLayout parent, String label) {
        LinearLayout col = ui.column();
        col.setGravity(Gravity.CENTER);
        TextView l = ui.text(label, 11.5f, M3.ON_SURFACE_VARIANT, false);
        l.setGravity(Gravity.CENTER);
        col.addView(l);
        TextView v = ui.text("—", 18, M3.ON_SURFACE, true);
        v.setGravity(Gravity.CENTER);
        v.setLayoutParams(ui.matchWrap(4));
        col.addView(v);
        parent.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return v;
    }

    private static int mix(int a, int b, float f) {
        float g = 1f - f;
        return Color.argb(
                Math.round(Color.alpha(a) * g + Color.alpha(b) * f),
                Math.round(Color.red(a) * g + Color.red(b) * f),
                Math.round(Color.green(a) * g + Color.green(b) * f),
                Math.round(Color.blue(a) * g + Color.blue(b) * f));
    }

    /** 「全部账号」下拉：多个 WorkBuddy 账号之间切换。 */
    private static void showAccountPicker(final Activity act, final Ui ui, final Dialog parent) {
        final java.util.List<String> keys = WbApi.accountKeys(act);
        final JSONObject all = WbApi.allAuth(act);
        final String cur = WbApi.activeKey(act);
        SheetPanel.show(act, ui, "选择账号",
                "共 " + keys.size() + " 个 WorkBuddy 账号，凭据都来自 magpie 已登录的账号。",
                new SheetPanel.Body() {
                    @Override
                    public void build(LinearLayout list, final Dialog dlg) {
                        // 「全部账号」：聚合视图，积分求和、操作对所有账号执行
                        boolean allOn = WbApi.isAll(act);
                        LinearLayout allRow = ui.row();
                        allRow.setGravity(Gravity.CENTER_VERTICAL);
                        allRow.setPadding(ui.dp(6), ui.dp(12), ui.dp(6), ui.dp(12));
                        allRow.addView(ui.icon(allOn ? R.drawable.ic_check
                                : R.drawable.ic_layout_dashboard,
                                allOn ? M3.TERTIARY : M3.ON_SURFACE_VARIANT, 18));
                        TextView allT = ui.text("全部账号（" + keys.size() + " 个）", 14,
                                allOn ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT, allOn);
                        LinearLayout.LayoutParams alp = ui.wrap();
                        alp.leftMargin = ui.dp(12);
                        allRow.addView(allT, alp);
                        allRow.addView(new View(act), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));
                        if (allOn) {
                            allRow.addView(ui.text("当前", 11.5f, M3.TERTIARY, true));
                        }
                        allRow.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                WbApi.setActive(act, WbApi.ALL);
                                dlg.dismiss();
                                if (parent != null) {
                                    parent.dismiss();
                                }
                                show(act, ui);
                            }
                        });
                        list.addView(allRow);
                        list.addView(ui.thinDivider());

                        for (final String k : keys) {
                            JSONObject a = all == null ? null : all.optJSONObject(k);
                            String id = a == null ? k : a.optString("accountId", k);
                            LinearLayout r = ui.row();
                            r.setGravity(Gravity.CENTER_VERTICAL);
                            r.setPadding(ui.dp(6), ui.dp(12), ui.dp(6), ui.dp(12));
                            r.addView(ui.icon(k.equals(cur) ? R.drawable.ic_check
                                    : R.drawable.ic_circle_user_round,
                                    k.equals(cur) ? M3.TERTIARY : M3.ON_SURFACE_VARIANT, 18));
                            TextView t = ui.text(id, 14,
                                    k.equals(cur) ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT,
                                    k.equals(cur));
                            LinearLayout.LayoutParams tlp = ui.wrap();
                            tlp.leftMargin = ui.dp(12);
                            r.addView(t, tlp);
                            r.addView(new View(act), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));
                            if (k.equals(cur)) {
                                r.addView(ui.text("当前", 11.5f, M3.TERTIARY, true));
                            }
                            r.setOnClickListener(new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    WbApi.setActive(act, k);
                                    dlg.dismiss();
                                    if (parent != null) {
                                        parent.dismiss();
                                    }
                                    show(act, ui);
                                }
                            });
                            list.addView(r);
                            list.addView(ui.thinDivider());
                        }
                    }
                });
    }

    /** 任务积分明细：每个账号今天做了什么、成功没有、拿了多少奖励。 */
    static void showPackages(final Activity act, final Ui ui) {
        SheetPanel.show(act, ui, "任务积分明细",
                "记录本机每一次签到、派遣、开盒、抽奖、对话的结果与奖励。",
                new SheetPanel.Body() {
                    @Override
                    public void build(LinearLayout list, Dialog dlg) {
                        java.util.List<WbLog.Item> all = WbLog.today(act);
                        if (all.isEmpty()) {
                            list.addView(ui.text("今天还没有执行过任务", 13,
                                    M3.ON_SURFACE_VARIANT, false), ui.matchWrap(10));
                            list.addView(ui.text("点上面任意一行执行，或用「自动」模式跑一轮。",
                                    11.5f, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(6));
                            return;
                        }
                        // 按账号分组
                        java.util.LinkedHashMap<String, java.util.List<WbLog.Item>> by =
                                new java.util.LinkedHashMap<String, java.util.List<WbLog.Item>>();
                        for (WbLog.Item it : all) {
                            java.util.List<WbLog.Item> g = by.get(it.account);
                            if (g == null) {
                                g = new java.util.ArrayList<WbLog.Item>();
                                by.put(it.account, g);
                            }
                            g.add(it);
                        }
                        for (java.util.Map.Entry<String, java.util.List<WbLog.Item>> e
                                : by.entrySet()) {
                            list.addView(ui.text(e.getKey(), 13, M3.ON_SURFACE, true),
                                    ui.matchWrap(10));
                            int sum = 0;
                            for (WbLog.Item it : e.getValue()) {
                                LinearLayout r = ui.row();
                                r.setGravity(Gravity.CENTER_VERTICAL);
                                r.setPadding(ui.dp(4), ui.dp(7), ui.dp(4), ui.dp(7));
                                LinearLayout col = ui.column();
                                col.addView(ui.text(it.task, 12.5f,
                                        it.ok ? M3.ON_SURFACE : M3.ERROR, false));
                                col.addView(ui.text(it.time, 10.5f,
                                        M3.ON_SURFACE_VARIANT, false));
                                r.addView(col, new LinearLayout.LayoutParams(0,
                                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                                String tail = it.ok
                                        ? (it.reward > 0 ? "+" + it.reward : "成功")
                                        : "失败";
                                r.addView(ui.text(tail, 12.5f,
                                        it.ok ? M3.TERTIARY : M3.ERROR, true));
                                list.addView(r);
                                list.addView(ui.thinDivider());
                                sum += it.reward;
                            }
                            list.addView(ui.text("合计 +" + sum + " 积分", 11.5f,
                                    M3.ON_SURFACE_VARIANT, false), ui.matchWrap(14));
                        }
                    }
                });
    }

    private static String shortCode(String code) {
        if (code == null || code.isEmpty()) {
            return "积分包";
        }
        return code.length() > 24 ? code.substring(0, 12) + "…" + code.substring(code.length() - 6)
                : code;
    }

    /** 「账号设置」：显示当前用的凭据来源与有效期。 */
    static void showAccountInfo(final Activity act, final Ui ui) {
        final JSONObject a = WbApi.auth(act);
        SheetPanel.show(act, ui, "账号设置",
                "这里的账号凭据直接取自 magpie 已登录的 WorkBuddy 账号，"
                        + "不需要在签到站里再扫码。",
                new SheetPanel.Body() {
                    @Override
                    public void build(LinearLayout list, Dialog dlg) {
                        if (a == null) {
                            list.addView(ui.text("没有找到 WorkBuddy 凭据", 13,
                                    M3.ERROR, true));
                            return;
                        }
                        addInfo(act, ui, list, "账号", a.optString("accountId", "—"));
                        addInfo(act, ui, list, "UID", a.optString("uid", "—"));
                        addInfo(act, ui, list, "域名", a.optString("domain", "—"));
                        long exp = a.optLong("expires", 0);
                        if (exp > 0) {
                            java.text.SimpleDateFormat f =
                                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                                            java.util.Locale.getDefault());
                            addInfo(act, ui, list, "令牌有效期", f.format(new java.util.Date(exp)));
                        }
                        addInfo(act, ui, list, "数据来源", "magpie 已登录账号");
                        list.addView(ui.text("想换账号？到 magpie 的「账号」页重新登录 WorkBuddy，"
                                        + "这里会自动跟着变。",
                                11.5f, M3.ON_SURFACE_VARIANT, false), ui.matchWrap(14));
                    }
                });
    }

    private static void addInfo(Activity act, Ui ui, LinearLayout list, String k, String v) {
        LinearLayout r = ui.row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8));
        r.addView(ui.text(k, 13, M3.ON_SURFACE_VARIANT, false));
        r.addView(new View(act), new LinearLayout.LayoutParams(0, ui.dp(1), 1f));
        TextView tv = ui.text(v, 13, M3.ON_SURFACE, true);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        tv.setMaxWidth(ui.dp(180));
        tv.setGravity(Gravity.END);
        r.addView(tv);
        list.addView(r);
    }

    // ------------------------------------------------------------------
    // 数据
    // ------------------------------------------------------------------

    /** 单个账号的一次快照。 */
    private static final class Snap {
        String key, name;
        JSONObject credits, sign, travel, quota, lottery, streak;
    }

    private static java.util.List<Snap> snaps = new java.util.ArrayList<Snap>();
    /** 自动模式下每次进入页面只跑一轮，避免刷新触发的连环执行。 */
    private static boolean autoRan = false;

    private static void load(final Activity act, final Ui ui) {
        final java.util.List<String> keys = WbApi.activeKeys(act);
        if (keys.isEmpty()) {
            tvCredits.setText("—");
            tvCreditsSub.setText("没有找到 WorkBuddy 账号");
            return;
        }
        final boolean all = WbApi.isAll(act);
        tvCreditsSub.setText(all ? ("汇总 " + keys.size() + " 个账号，读取中…") : "读取中…");
        btnRefresh.setText("刷新中…");

        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                final java.util.ArrayList<Snap> out = new java.util.ArrayList<Snap>();
                for (String k : keys) {
                    Snap sp = new Snap();
                    sp.key = k;
                    sp.name = WbApi.nameFor(act, k);
                    sp.credits = WbApi.postFor(act, k,
                            "/billing/meter/get-user-resource-summary", new JSONObject());
                    sp.sign = WbApi.postFor(act, k,
                            "/v2/billing/meter/checkin-activity-status", new JSONObject());
                    sp.travel = WbApi.getFor(act, k,
                            "/v2/activity/growth/buddy/travel/status");
                    sp.quota = WbApi.getFor(act, k, "/v2/activity/growth/buddy/quota");
                    sp.lottery = WbApi.getFor(act, k, "/v2/activity/growth/lottery/chances");
                    sp.streak = WbApi.getFor(act, k, "/v2/activity/growth/streak");
                    out.add(sp);
                    AppTrace.add("wb", sp.name + " credits=" + brief(sp.credits)
                            + " sign=" + brief(sp.sign));
                }
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        snaps = out;
                        if (all) {
                            applyAll(act, out);
                        } else {
                            Snap sp = out.get(0);
                            apply(act, sp.credits, sp.sign, sp.travel,
                                    sp.quota, sp.lottery, sp.streak);
                        }
                        if (Prefs.wbAuto(act) && !autoRan) {
                            autoRan = true;
                            runAuto(act, ui, out);
                        }
                    }
                });
            }
        }, "wb-load").start();
    }

    /** 全部账号：数字求和，状态汇总。 */
    private static void applyAll(Activity act, java.util.List<Snap> list) {
        double sumCredits = 0;
        int signedCount = 0, travelReady = 0, boxReady = 0, drawReady = 0;
        int travelCapped = 0;
        int todayIn = 0;
        boolean anyCredit = false;

        for (Snap sp : list) {
            String c = WbApi.pick(sp.credits, "data", "TotalCredits");
            if (!c.isEmpty()) {
                try {
                    sumCredits += Double.parseDouble(c);
                    anyCredit = true;
                } catch (Throwable ignored) {
                }
            }
            if ("true".equals(WbApi.pick(sp.sign, "data", "today_checked_in"))) {
                signedCount++;
            }
            String tc = WbApi.pick(sp.sign, "data", "today_credit");
            if (!tc.isEmpty()) {
                try {
                    todayIn += (int) Double.parseDouble(tc);
                } catch (Throwable ignored) {
                }
            }
            // 可派 = 空闲 **且** 今日次数没用完。只看 idle 会把「已达上限」误报成可派，
            // 与自动任务的实际判断不一致（自动那边是查了 daily_limit_reached 的）。
            String tst = WbApi.pick(sp.travel, "data", "state");
            boolean capped = "true".equals(WbApi.pick(sp.travel, "data",
                    "daily_limit_reached"));
            if ("idle".equals(tst)) {
                if (capped) {
                    travelCapped++;
                } else {
                    travelReady++;
                }
            }
            String aff = WbApi.pick(sp.quota, "data", "affordable");
            if (!aff.isEmpty() && !"0".equals(aff)) {
                boxReady++;
            }
            String lb = WbApi.pick(sp.lottery, "data", "balance");
            if (!lb.isEmpty() && !"0".equals(lb)) {
                drawReady++;
            }
        }
        int n = list.size();
        tvCredits.setText(anyCredit ? WbApi.fmt(sumCredits) : "—");
        tvCreditsSub.setText("全部 " + n + " 个账号 · 积分明细 ›");
        if (acctSwitchRef != null) {
            acctSwitchRef.setText("全部账号 " + n + " ⌄");
        }
        tvCreditsSide.setText("");

        tvSignVal.setText(signedCount + "/" + n + " 已签");
        tvSignSub.setText(signedCount == n ? "今日全部完成" : "点我可一键全签");
        btnSign.setText(signedCount == n ? "今日已全签" : "一键全签");

        if (travelReady > 0) {
            tvTravelVal.setText(travelReady + "/" + n + " 可派");
            tvTravelSub.setText("点我可一键全部派遣");
        } else if (travelCapped > 0) {
            tvTravelVal.setText("已达上限");
            tvTravelSub.setText(travelCapped == n
                    ? "全部账号今日已派过 · 明天 0 点重置"
                    : travelCapped + "/" + n + " 已达上限，其余旅行中或待领取");
        } else {
            tvTravelVal.setText("旅行中");
            tvTravelSub.setText("点我检查并领取");
        }

        tvBoxVal.setText(boxReady == 0 ? "不可开" : boxReady + " 个可开");
        tvBoxSub.setText("点我可全部开启");

        tvLotteryVal.setText(drawReady == 0 ? "暂无次数" : drawReady + " 个可抽");
        tvLotterySub.setText("可通过连登兑换获得次数");

        tvStreakVal.setText("");
        tvStreakSub.setText("单账号时显示档位详情");

        // 自动对话：全部成功 → 已全部安排；部分 → 已安排；没有 → 未安排
        int chatted = 0;
        for (Snap sp : list) {
            if (WbLog.doneToday(act, sp.name, "自动对话")) {
                chatted++;
            }
        }
        if (chatted == 0) {
            tvChatVal.setText("未安排");
        } else if (chatted == n) {
            tvChatVal.setText("已全部安排");
        } else {
            tvChatVal.setText("已安排 " + chatted + "/" + n);
        }
        tvChatSub.setText(chatted == n ? "全部账号今日已对话"
                : "活跃热力图需要真实对话");

        tvIn.setText(todayIn == 0 ? "—" : "+" + todayIn);
        tvUsed.setText("—");
        tvNet.setText(todayIn == 0 ? "—" : "+" + todayIn);
        btnRefresh.setText("刷新状态");
    }

    private static String brief(JSONObject o) {
        if (o == null) {
            return "null";
        }
        String s = o.toString();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    private static void apply(Activity act, JSONObject credits, JSONObject sign,
                              JSONObject travel, JSONObject quota,
                              JSONObject lottery, JSONObject streak) {
        lastSign = sign;
        lastTravel = travel;

        // 积分：data.TotalCredits
        String total = WbApi.pick(credits, "data", "TotalCredits");
        if (total.isEmpty()) {
            total = WbApi.pick(credits, "data", "totalCredits");
        }
        tvCredits.setText(total.isEmpty() ? "—" : total);
        tvCreditsSub.setText(WbApi.accountName(act) + " · 积分明细 ›");
        if (acctSwitchRef != null) {
            int n = WbApi.accountKeys(act).size();
            acctSwitchRef.setText("全部账号 " + n + " ⌄");
        }
        tvCreditsSide.setText("");

        // 签到：POST 返回 data.today_checked_in / streak_days / today_credit
        boolean signed = "true".equals(WbApi.pick(sign, "data", "today_checked_in"));
        String sdays = WbApi.pick(sign, "data", "streak_days");
        String scredit = WbApi.pick(sign, "data", "today_credit");
        tvSignVal.setText(sign == null ? "读取失败" : (signed ? "已签到" : "待签到"));
        tvSignSub.setText(sign == null ? "点一下重试"
                : (signed ? "签到连签 " + sdays + " 天" : "今日可签到 · +" + scredit));
        btnSign.setText(signed ? "今日已签到" : "立即签到");

        // 旅行：data.state
        String tstate = WbApi.pick(travel, "data", "state");
        String reached = WbApi.pick(travel, "data", "daily_limit_reached");
        boolean reachedNow = "true".equals(reached);
        tvTravelVal.setText(reachedNow && "idle".equals(tstate)
                ? "已达上限" : stateCn(tstate));
        tvTravelSub.setText(travel == null ? "点一下重试"
                : ("idle".equals(tstate)
                    ? ("true".equals(reached) ? "今日已达上限" : "可派遣")
                    : ("arrived".equals(tstate) ? "有礼物待领取 · 点我领取" : "点我检查")));

        // 盲盒：data.balance / affordable / cost_per_open
        String bal = WbApi.pick(quota, "data", "balance");
        String aff = WbApi.pick(quota, "data", "affordable");
        String cost = WbApi.pick(quota, "data", "cost_per_open");
        if (cost.isEmpty()) {
            cost = "10";
        }
        tvBoxSub.setText(bal.isEmpty() ? "点一下重试" : "能量 " + bal + " / " + cost);
        tvBoxVal.setText(aff.isEmpty() || "0".equals(aff) ? "不可开" : aff + " 次可开");

        // 抽奖：data.balance 就是次数
        String lb = WbApi.pick(lottery, "data", "balance");
        tvLotteryVal.setText(lottery == null ? "读取失败"
                : ("0".equals(lb) || lb.isEmpty() ? "暂无次数" : lb + " 次"));
        tvLotterySub.setText("0".equals(lb) || lb.isEmpty()
                ? "可通过连登兑换获得次数" : "点一下抽奖");

        // 连登兑换用的是「活跃连签」(growth/streak)，和「签到连签」(streak_days) 是两套指标
        lastStreak = streak;
        String days = WbApi.pick(streak, "data", "streak", "days");
        String remain = WbApi.pick(streak, "data", "streak", "next_tier_remaining");
        String tier = WbApi.pick(streak, "data", "streak", "next_tier");
        String openTier = redeemableTier(streak);
        tvStreakVal.setText(days.isEmpty() ? "" : "活跃 " + days + " 天");
        if (days.isEmpty()) {
            tvStreakSub.setText("点一下重试");
        } else if (!openTier.isEmpty()) {
            tvStreakSub.setText("可兑换 " + openTier + " 档 · 点我领取");
        } else {
            tvStreakSub.setText("距 " + tier + " 档还差 " + remain
                    + " 天 · 签到连签 " + sdays + " 天（两者不同）");
        }

        // 自动对话：今天是否已经成功对话过
        String acct = WbApi.nameFor(act, WbApi.activeKey(act));
        boolean chatted = WbLog.doneToday(act, acct, "自动对话");
        tvChatVal.setText(chatted ? "已安排" : "未安排");
        tvChatSub.setText(chatted ? "今日已对话，活跃热力图已计分"
                : "活跃热力图需要真实对话");

        // 三列：今日收到 = 签到今日积分
        tvIn.setText(scredit.isEmpty() ? "—" : "+" + scredit);
        tvUsed.setText("—");
        tvNet.setText(scredit.isEmpty() ? "—" : "+" + scredit);

        btnRefresh.setText("刷新状态");
    }

    /**
     * 自动模式：进页面也跑一轮（启动时已经跑过的人这里会发现无事可做）。
     * 具体逻辑复用 {@link WbAuto#runOnce}，避免两套实现。
     */
    private static void runAuto(final Activity act, final Ui ui,
                                final java.util.List<Snap> list) {
        btnRefresh.setText("自动执行中…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                WbAuto.runOnce(act);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        load(act, ui);
                    }
                });
            }
        }, "wb-auto-page").start();
    }

    /** 没 Buddy 就先领养：agreement → first → 轮询 has_buddy。 */
    private static String ensureBuddy(Activity act, String key) {
        try {
            JSONObject vis = WbApi.getFor(act, key, "/v2/activity/growth/buddy/visible");
            if ("true".equals(WbApi.pick(vis, "data", "has_buddy"))) {
                return "";
            }
            JSONObject ag = new JSONObject();
            ag.put("agree", true);
            WbApi.postFor(act, key, "/v2/activity/growth/buddy/agreement", ag);
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
            }
            JSONObject r = WbApi.postFor(act, key,
                    "/v2/activity/growth/buddy/first", new JSONObject());
            if (r == null) {
                return "领养请求失败";
            }
            if (r.optInt("code", -1) == 0) {
                for (int i = 0; i < 4; i++) {
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException ignored) {
                    }
                    JSONObject v2 = WbApi.getFor(act, key,
                            "/v2/activity/growth/buddy/visible");
                    if ("true".equals(WbApi.pick(v2, "data", "has_buddy"))) {
                        AppTrace.add("wb", "Buddy 已就绪");
                        return "";
                    }
                }
                return "Buddy 领养已提交，稍等几秒再点";
            }
            String msg = r.optString("msg", "");
            if (msg.contains("conversation")) {
                return "需先点「自动对话」再派遣";
            }
            return msg;
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    private static String stateCn(String st) {
        if (st == null || st.isEmpty()) {
            return "读取失败";
        }
        if ("idle".equals(st)) {
            return "可派遣";
        }
        if ("traveling".equals(st)) {
            return "旅行中";
        }
        if ("arrived".equals(st)) {
            return "待领取";
        }
        return st;
    }

    /** 构造「跳过」结果：code 0 但不计成功，act() 会显示「跳过：原因」。 */
    private static JSONObject skip(String why) {
        try {
            JSONObject o = new JSONObject();
            o.put("code", 0);
            o.put("_skip", why);
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int numOr(JSONObject o, String... path) {
        String v = WbApi.pick(o, path);
        try {
            return (int) Double.parseDouble(v);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean ok(JSONObject r) {
        return r != null && r.optInt("code", -1) == 0;
    }

    // ------------------------------------------------------------------
    // 动作
    // ------------------------------------------------------------------

    private static JSONObject lastSign, lastTravel, lastStreak;

    /** 找出已解锁的兑换档位；全锁返回空串。 */
    private static String redeemableTier(JSONObject streak) {
        try {
            JSONObject st = streak.optJSONObject("data").optJSONObject("redemption_status");
            String[] t = {"7d", "14d", "28d"};
            for (int i = 0; i < t.length; i++) {
                String stt = st.optString("tier_" + t[i] + "_status", "locked");
                if ("available".equals(stt) || "claimable".equals(stt)
                        || "unlocked".equals(stt)) {
                    return t[i];
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void toast(Activity act, String s) {
        try {
            android.widget.Toast.makeText(act, s, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private interface KeyJob {
        JSONObject run(String key) throws Exception;
    }

    /** 对当前生效的所有账号执行同一动作（全部账号模式下逐个跑）。 */
    private static void act(final Activity act, final Ui ui, final String name, final KeyJob job) {
        btnRefresh.setText("执行中…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.util.List<String> keys = WbApi.activeKeys(act);
                int ok = 0, fail = 0;
                String firstErr = "";
                String firstSkip = "";
                for (String k : keys) {
                    boolean good = false;
                    int reward = 0;
                    String err = "";
                    try {
                        JSONObject r = job.run(k);
                        good = r != null && r.optInt("code", -1) == 0;
                        String skipWhy = r == null ? "" : r.optString("_skip", "");
                        if (good && !skipWhy.isEmpty()) {
                            // 跳过：既不算成功也不写记录，只告诉用户原因
                            if (firstSkip.isEmpty()) {
                                firstSkip = skipWhy;
                            }
                            continue;
                        }
                        if (good) {
                            reward = r.optInt("_reward", 0);
                            ok++;
                        } else {
                            fail++;
                            err = r == null ? "网络失败" : r.optString("msg", "错误");
                            if (firstErr.isEmpty()) {
                                firstErr = err;
                            }
                        }
                    } catch (Throwable t) {
                        fail++;
                        err = t.getMessage() == null ? t.getClass().getSimpleName()
                                : t.getMessage();
                        if (firstErr.isEmpty()) {
                            firstErr = err;
                        }
                    }
                    WbLog.add(act, WbApi.nameFor(act, k), name, good, reward);
                }
                String msg;
                if (fail == 0 && ok == 0 && !firstSkip.isEmpty()) {
                    msg = name + "：跳过（" + firstSkip + "）";
                } else if (keys.size() == 1) {
                    msg = ok == 1 ? name + "：成功" : name + "：" + firstErr;
                } else {
                    StringBuilder mb = new StringBuilder(name + "：" + ok + " 成功");
                    if (fail > 0) {
                        mb.append(" / ").append(fail).append(" 失败：").append(firstErr);
                    }
                    if (!firstSkip.isEmpty()) {
                        mb.append(" · 跳过：").append(firstSkip);
                    }
                    msg = mb.toString();
                }
                final String m = msg;
                AppTrace.add("wb", "action " + m);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        toast(act, m);
                        load(act, ui);
                    }
                });
            }
        }, "wb-act").start();
    }

    private static void doSign(final Activity act, final Ui ui) {
        if (!WbApi.isAll(act) && lastSign != null
                && "true".equals(WbApi.pick(lastSign, "data", "today_checked_in"))) {
            toast(act, "今天已经签到过了");
            return;
        }
        act(act, ui, "签到", new KeyJob() {
            @Override
            public JSONObject run(String key) throws Exception {
                JSONObject r = WbApi.postFor(act, key,
                        "/v2/billing/meter/daily-checkin", new JSONObject());
                if (r != null && r.optInt("code", -1) == 0) {
                    r.put("_reward", numOr(r, "data", "credit"));
                }
                return r;
            }
        });
    }

    /**
     * 猫猫旅行：按每个账号自己的状态决定动作。
     *
     * <p>全部账号模式下不能只看本地状态——每个账号可能 traveling / arrived / idle 各不相同，
     * 所以在 job 内部各自查一次 status 再决定领奖、派遣还是跳过。
     */
    private static void doTravel(final Activity act, final Ui ui) {
        toast(act, WbApi.isAll(act) ? "正在检查各账号旅行状态…" : "正在检查…");
        act(act, ui, "猫猫旅行", new KeyJob() {
            @Override
            public JSONObject run(String key) throws Exception {
                JSONObject st = WbApi.getFor(act, key,
                        "/v2/activity/growth/buddy/travel/status");
                String state = WbApi.pick(st, "data", "state");
                if ("arrived".equals(state)) {
                    JSONObject b = new JSONObject();
                    b.put("record_id", WbApi.pick(st, "data", "record_id"));
                    JSONObject r = WbApi.postFor(act, key,
                            "/v2/activity/growth/buddy/travel/claim", b);
                    if (r != null && r.optInt("code", -1) == 0) {
                        r.put("_reward", numOr(r, "data", "reward_credit"));
                    }
                    return r;
                }
                if (!"idle".equals(state)) {
                    // traveling 或读不到：不算失败，但也不是「成功」，用 _skip 标记
                    return skip("旅行中，跳过");
                }
                if ("true".equals(WbApi.pick(st, "data", "daily_limit_reached"))) {
                    return skip("今日已达上限");
                }
                String bud = ensureBuddy(act, key);
                if (!bud.isEmpty()) {
                    throw new Exception(bud);
                }
                JSONObject cfg = WbApi.getFor(act, key,
                        "/v2/activity/growth/buddy/travel/config");
                int locId = 0;
                try {
                    org.json.JSONArray a = cfg.optJSONObject("data")
                            .optJSONArray("locations");
                    if (a != null && a.length() > 0) {
                        locId = a.getJSONObject(0).optInt("id", 0);
                    }
                } catch (Throwable ignored) {
                }
                JSONObject b = new JSONObject();
                if (locId > 0) {
                    b.put("location_id", locId);
                }
                return WbApi.postFor(act, key,
                        "/v2/activity/growth/buddy/travel/depart", b);
            }
        });
    }

    private static void doChat(final Activity act, final Ui ui) {
        act(act, ui, "自动对话", new KeyJob() {
            @Override
            public JSONObject run(String key) throws Exception {
                String txt = WbApi.chat(act, key, "你好");
                if (txt.isEmpty()) {
                    throw new Exception("对话失败");
                }
                return new JSONObject("{\"code\":0}");
            }
        });
    }

    private static void doBox(final Activity act, final Ui ui) {
        act(act, ui, "开盲盒", new KeyJob() {
            @Override
            public JSONObject run(String key) throws Exception {
                JSONObject q = WbApi.getFor(act, key,
                        "/v2/activity/growth/buddy/quota");
                String aff = WbApi.pick(q, "data", "affordable");
                if ("0".equals(aff) || aff.isEmpty()) {
                    String bal = WbApi.pick(q, "data", "balance");
                    return skip("能量不足（" + (bal.isEmpty() ? "?" : bal) + "/10）");
                }
                JSONObject b = new JSONObject();
                b.put("count", 1);
                JSONObject r = WbApi.postFor(act, key,
                        "/v2/activity/growth/buddy/open", b);
                if (r != null && r.optInt("code", -1) == 0) {
                    r.put("_reward", 0);
                }
                return r;
            }
        });
    }

    private static void doDraw(final Activity act, final Ui ui) {
        act(act, ui, "抽奖", new KeyJob() {
            @Override
            public JSONObject run(String key) throws Exception {
                JSONObject lot = WbApi.getFor(act, key,
                        "/v2/activity/growth/lottery/chances");
                String lb = WbApi.pick(lot, "data", "balance");
                if ("0".equals(lb) || lb.isEmpty()) {
                    return skip("暂无抽奖次数");
                }
                JSONObject b = new JSONObject();
                b.put("client_token", "draw-" + java.util.UUID.randomUUID());
                return WbApi.postFor(act, key, "/v2/activity/growth/lottery/draw", b);
            }
        });
    }

    private static void doRedeem(final Activity act, final Ui ui) {
        act(act, ui, "连登兑换", new KeyJob() {
            @Override
            public JSONObject run(String key) throws Exception {
                JSONObject st = WbApi.getFor(act, key, "/v2/activity/growth/streak");
                String tier = redeemableTier(st);
                if (tier.isEmpty()) {
                    String d = WbApi.pick(st, "data", "streak", "days");
                    String r = WbApi.pick(st, "data", "streak", "next_tier_remaining");
                    return skip("档位未解锁（活跃连签 " + (d.isEmpty() ? "0" : d)
                            + " 天，还差 " + (r.isEmpty() ? "7" : r) + " 天）");
                }
                JSONObject b = new JSONObject();
                b.put("tier", tier);
                b.put("client_token", "redeem-" + tier + "-" + java.util.UUID.randomUUID());
                return WbApi.postFor(act, key, "/v2/activity/growth/redeem", b);
            }
        });
    }
}
