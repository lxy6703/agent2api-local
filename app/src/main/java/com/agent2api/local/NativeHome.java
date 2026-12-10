package com.agent2api.local;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 原生主界面：不再有 WebView，直接调 magpie 的 HTTP 接口画出来。
 *
 * <pre>
 * ┌──────────────────────────────┐
 * │ ○ Magpie            [地址] ⋮ │  顶栏：状态 + 网关地址 + 菜单
 * ├──────────────────────────────┤
 * │                              │
 * │        页面内容（可滚动）      │  概览 / 用量 / 账号 / 路由
 * │                              │
 * ├──────────────────────────────┤
 * │  概览    用量    账号    路由  │  底部切换
 * └──────────────────────────────┘
 * </pre>
 *
 * <p>WebView 那版整个留着（{@link MainActivity}），从 ⋮ 菜单进得去：
 * 插件安装、隐私脱敏、同步备份这些深度功能网页才全。
 */
public class NativeHome extends Activity {

    private static final String TAG = "MagpieNative";
    /** 从网页「原生菜单」按钮进来时，直接弹菜单。 */
    public static final String EXTRA_OPEN_MENU = "open_menu";
    /** 从网页菜单委派过来时，用它带 group*1000+index 让本 Activity 执行某条菜单动作。 */
    public static final String EXTRA_RUN_MENU_ACTION = "run_menu_action";
    /** 当前存活的 NativeHome（weak），供网页宿主把菜单动作委派给活实例。 */
    static java.lang.ref.WeakReference<NativeHome> CURRENT;

    static final int TAB_OVERVIEW = 0;
    static final int TAB_USAGE = 1;
    static final int TAB_ACCOUNTS = 2;
    static final int TAB_MASKING = 3;
    static final int TAB_ROUTES = 4;

    /** 前台可见时多久自己刷一次页面数据。 */
    private static final long AUTO_REFRESH = 40_000L;

    Ui ui;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    // 新手引导要拿这两个控件做高亮目标
    View guideAvatar() {
        return avatar;
    }

    View guideMenu() {
        return menuBtn;
    }

    void uiHandlerPostDelayed(Runnable r, long ms) {
        uiHandler.postDelayed(r, ms);
    }

    /** 新手引导第 3 步「去看看」直接打开省电策略实验室。 */
    void openPowerLabGuide() {
        PowerLab.show(this, ui);
    }
    private final ExecutorService pool = Executors.newFixedThreadPool(3);

    private ImageView avatar;
    private TextView menuBtn;
    private TextView stateText;
    private View stateDot;
    private TextView gwPill;
    private TextView lanPill;
    /** 顶栏中间的「插件」胶囊：点一下直接进网页的插件页。 */
    private TextView pluginPill;

    private FrameLayout pageHost;
    private LinearLayout tabBar;

    private NativePage[] pages = new NativePage[2];
    private int tab = TAB_OVERVIEW;

    volatile boolean gatewayReady;
    private volatile boolean polling;
    /** pollGateway 的代际号：pause/destroy 递增使其失效，旧循环据此退出。 */
    private volatile int pollGen;
    /** 连续失败次数与下次允许重扫的时间（退避上限），防止网关起不来时每 2s 重扫。 */
    private int pollFailCount;
    private long pollRetryAt;
    private boolean resumed;
    /** 上次处理过的「从网页返回」时间戳，避免重复触发。 */
    private long lastHandledWebReturn = 0;

    private final List<TextView> tabViews = new ArrayList<>();
    /** 底栏每个 tab 的图标字，选中时一起变色。 */
    private final List<android.widget.ImageView> tabGlyphs = new ArrayList<>();
    /** 底栏每个 tab 的整块视图，选中时给它挂胶囊底。 */
    private final List<android.widget.LinearLayout> tabItems = new ArrayList<>();
    /** 系统导航条高度：底栏要抬到它上面，内容则铺到它下面（真沉浸）。 */
    private int navHeight;
    /** 同一个值给 NativePage 用（页面算底部留白）。 */
    private static int sNavHeight;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshHeader();
            uiHandler.postDelayed(this, 2000);
        }
    };

    private final Runnable autoRefresh = new Runnable() {
        @Override
        public void run() {
            if (resumed && gatewayReady) {
                currentPage().refresh(false);
            }
            uiHandler.postDelayed(this, AUTO_REFRESH);
        }
    };

    /** 每秒看插件是否请求壳开网页登录（HOME/magpie-browser-login-request.json）；前台才跑。 */
    private final Runnable loginRequestPoll = new Runnable() {
        @Override
        public void run() {
            if (resumed) {
                String[] r = WebLoginActivity.takeLoginRequest(NativeHome.this);
                if (r != null) {
                    startActivity(new Intent(NativeHome.this, WebLoginActivity.class)
                            .putExtra(WebLoginActivity.EXTRA_PROVIDER, r[0])
                            .putExtra(WebLoginActivity.EXTRA_URL, r[1]));
                }
                uiHandler.postDelayed(this, 1000);
            }
        }
    };

    /**
     * 启动后延迟执行的一次性任务（版本弹窗 / 保活引导 / 自动检查）。
     * 存成字段是为了 onPause 能精确撤销；回调里再判 resumed/isFinishing/isDestroyed，
     * 避免用户几秒内就退出后仍然弹框或拉起别的 Activity。
     */
    private final Runnable launchWhatsNew = () -> {
        if (resumed && !isFinishing() && !isDestroyed()) WhatsNew.maybeShow(this);
    };
    private final Runnable launchBackgroundGuide = () -> {
        if (resumed && !isFinishing() && !isDestroyed()) BackgroundGuide.maybeShowOnLaunch(this);
    };
    private final Runnable launchFreezeNudge = () -> {
        if (resumed && !isFinishing() && !isDestroyed()) FreezeGuard.nudgeOnOpen(this);
    };
    private final Runnable launchAutoCheck = () -> {
        // 自更新已关闭：这是本地改造版，去 GitHub 查新版没有意义，
        // 而且真让它装上会把改动全部覆盖。见 autoCheckUpdates 注释。
    };
    /** 外壳自更新已关闭（保留字段避免大改结构）。 */
    private final Runnable launchShellCheck = () -> {
        // 不查、不提示、不下载
    };

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DiagServer.currentActivity = this; // 供诊断端口 /views 抓视图树
        ui = new Ui(this);
        // 先把窗口底色铺成本主题的页面底色：主题切换重建的瞬间露出的是它，
        // 不会闪白/闪黑（深色主题尤其明显）。
        ThemeSwitch.paintWindow(this);
        Prefs.webKey(this);
        // 先量出导航条高度再建底栏：建底栏时要用真实 navHeight 算 margin。
        // 原先先建底栏后 setupImmersive，此刻 navHeight 还是 0，底栏只离底
        // 6dp、被系统导航/手势条盖住；之后才赋值也补不回 margin。
        navHeight = barHeight("navigation_bar_height");
        sNavHeight = navHeight;
        buildShell();
        setupImmersive();
        // 按设置决定是否从系统「最近任务」隐藏（防手滑划掉）
        applyHideFromRecents(this, Prefs.hideFromRecents(this));
        // 按已保存的开关恢复悬浮球 / 保活窗口。
        //
        // sync 原来是个没人调用的死方法：设置页把开关写进了 SP，但重启 App 后
        // 没有任何地方读回来去显示，于是「明明开着却不见了」。
        // 放到 onCreate 里、权限申请之后（sync 内部自己会判断有没有悬浮窗权限）。
        FloatingBall.sync(this);
        // 不再请求 Shizuku：现在跑的是静态链接的内核（musl），
        // 不需要 shell 身份、也不需要 seccomp=0 的启动通道，
        // 请求授权只会平白弹一个和本 App 无关的对话框。
        startGateway();
        pollGateway();
        // WorkBuddy 登录保活：token 剩不到 20 天时主动续期。
        // 放在 startGateway 之后：先让网关起来，保活走后台线程不挡启动。
        WbKeepalive.maybeRun(this);
        if (savedInstanceState != null) {
            tab = savedInstanceState.getInt("tab", TAB_OVERVIEW);
        } else {
            // 允许外部指定一上来停在哪个 tab（调式与快捷方式用）
            tab = getIntent() == null ? TAB_OVERVIEW
                    : getIntent().getIntExtra("tab", TAB_OVERVIEW);
        }
        selectTab(tab, true);

        // 版本更新弹窗 / 保活引导 / 两个自动检查：都排成固定字段，退后台时能撤销；
        // 回调里再判 resumed && !isFinishing()，避免已离开还弹框、拉 Activity。
        uiHandler.postDelayed(launchWhatsNew, 1200);
        uiHandler.postDelayed(launchBackgroundGuide, 2500);
        uiHandler.postDelayed(launchFreezeNudge, 3200);
        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (resumed && !isFinishing() && !isDestroyed()) {
                    FeatureGuide.maybeShowOnLaunch(NativeHome.this);
                }
            }
        }, 4200);
        // 签到站自动执行：启动后检查一遍，缺什么补什么（仅在「自动」模式）
        try {
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    WbAuto.onLaunch(NativeHome.this);
                }
            }, 6000);
        } catch (Throwable ignored) {
        }
        uiHandler.postDelayed(launchAutoCheck, 4000);
        uiHandler.postDelayed(launchShellCheck, 6000);

        // 若这次重建来自切主题：新内容从透明淡入，把重建卡顿藏成一次渐变
        ThemeSwitch.fadeInIfPending(this);

        // 从网页「原生菜单」按钮进来：等界面建好后弹菜单
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_OPEN_MENU, false)) {
            getIntent().removeExtra(EXTRA_OPEN_MENU);
            uiHandler.postDelayed(this::showMenu, 350);
        }
        int runCode = getIntent() == null ? -1
                : getIntent().getIntExtra(EXTRA_RUN_MENU_ACTION, -1);
        if (runCode >= 0) {
            getIntent().removeExtra(EXTRA_RUN_MENU_ACTION);
            final int code = runCode;
            uiHandler.postDelayed(() -> runMenuAction(code / 1000, code % 1000, ""), 400);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_OPEN_MENU, false)) {
            intent.removeExtra(EXTRA_OPEN_MENU);
            uiHandler.postDelayed(this::showMenu, 250);
        }
        int runCode = intent == null ? -1 : intent.getIntExtra(EXTRA_RUN_MENU_ACTION, -1);
        if (runCode >= 0) {
            intent.removeExtra(EXTRA_RUN_MENU_ACTION);
            final int code = runCode;
            uiHandler.postDelayed(() -> runMenuAction(code / 1000, code % 1000, ""), 400);
        }
    }

    /**
     * 静默查 magpie 内核更新：24 小时一次，看到新版就把版本号记下来提醒一句。
     *
     * <p>逻辑跟旧壳一致：不动网关、不自动装，只告诉你有新版，装在「检查更新」页。
     */
    /**
     * 自更新检查——已停用。
     *
     * <p>这个壳是从 magpie 改出来的本地版本，内核也换成了自己编译的静态 musl 版。
     * 再去比对上游版本号毫无意义，更糟的是：真让它判定「有新版本」就会把
     * liba2acore.so 换成官方那份，我们的改动（包名、静态内核、两页界面）全被打回。
     * 所以这里直接返回，保留方法体其余部分作为参考。
     */
    private void autoCheckUpdates() {
        if (true) {
            return;
        }
        long since = System.currentTimeMillis() - Prefs.lastCheck(this);
        if (since < 24L * 60 * 60 * 1000) {
            String known = Prefs.knownLatest(this);
            if (known != null && known.length() > 0) {
                if (Prefs.kernelUpdateTip(this)) {
                    toast("magpie " + known + " 可以更新了（⋮ → 检查 magpie 更新）");
                }
            }
            return;
        }
        bg(() -> {
            try {
                Updater.Release rel = Updater.latest(this);
                String local = Updater.localVersion(this);
                if (local.length() == 0) {
                    local = Prefs.installedVersion(this);
                }
                boolean newer = Updater.newer(rel.version, local);
                Prefs.noteChecked(this, newer ? rel.version : "");
                if (newer && !Updater.isRunning()) {
                    final String v = rel.version;
                    post(() -> {
                        if (Prefs.kernelUpdateTip(this)) {
                            toast("magpie " + v + " 可以更新了（⋮ → 检查 magpie 更新）");
                        }
                    });
                }
            } catch (Exception e) {
                Log.i(TAG, "静默检查更新没成功: " + e.getMessage());
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", tab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        CURRENT = new java.lang.ref.WeakReference<>(this);
        DiagServer.currentActivity = this; // 回前台重新登记（覆盖可能残留的旧 Activity）
        // 端口冲突：变了就重建 header 横幅；进程首次提示一次 Toast（只提示，不改端口）
        int pcNow = GatewayService.portConflict;
        if (pcNow != shownConflictPort) {
            shownConflictPort = pcNow;
            if (headerSlot != null) {
                rebuildHeader();
            }
        }
        if (pcNow != 0 && !Prefs.portConflictToastShown(this)) {
            Prefs.setPortConflictToastShown(this, true);
            toast("端口 " + pcNow + " 被其他程序占用，magpie 可能连不上");
        }
        // 启动/回前台兜底：AppTask 在 onCreate 时可能尚未登记，这里再补一次「排除最近任务」
        uiHandler.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                applyHideFromRecents(this, Prefs.hideFromRecents(this));
            }
        }, 100);
        // 从后台回来：如果刚才后台待得够久（小米 greeze 约 40 秒就冻），
        // 补一条「为什么刚才卡」的提醒；时间戳为 0 时什么都不做。
        FreezeGuard.checkAfterReturn(this, Prefs.freezeLeftAt(this));
        // 前台才起这两条定时器：顶栏状态点每 2 秒、页面数据每 40 秒。
        // 放在 onResume 里成对启停，后台就一次唤醒都没有。
        uiHandler.removeCallbacks(ticker);
        uiHandler.removeCallbacks(autoRefresh);
        uiHandler.postDelayed(ticker, 400);
        uiHandler.postDelayed(autoRefresh, AUTO_REFRESH);
        uiHandler.removeCallbacks(loginRequestPoll);
        uiHandler.postDelayed(loginRequestPoll, 500);
        // 从设置页回来可能换了种子色/莫奈，令牌变了就整页重来
        int[] now = M3.current(this);
        if (now[M3.SURFACE] != ui.col(M3.SURFACE)) {
            ThemeSwitch.recreate(this);
            return;
        }
        refreshHeader(true);
        NativePage p = currentPage();
        p.onAttach();
        if (MainActivity.webReturnAt > lastHandledWebReturn) {
            // 从 magpie 网页（WebView）退出/切走走回原生：强刷当前页，不等节流、不被 inFlight 挡
            lastHandledWebReturn = MainActivity.webReturnAt;
            refreshHeader(true);
            if (!gatewayReady) {
                pollGateway();
            }
            p.forceRefreshOnReturn();
        } else if (gatewayReady) {
            p.refresh(false); // 切 Tab 走 TTL（30s 内不重复拉）
        }
        // 自动模式：回前台补一次检查（30 分钟内不重复）
        try {
            WbAuto.onResume(this);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        NativeHome cur = CURRENT == null ? null : CURRENT.get();
        if (cur == this) {
            CURRENT = null;
        }
        // 后台不再唤醒 CPU：顶栏点不需要实时刷，页面数据等回到前台再说
        uiHandler.removeCallbacks(ticker);
        uiHandler.removeCallbacks(autoRefresh);
        uiHandler.removeCallbacks(loginRequestPoll);
        // 一次性启动任务也撤销：几秒内退到后台就不该再弹框 / 拉 Activity
        uiHandler.removeCallbacks(launchWhatsNew);
        uiHandler.removeCallbacks(launchBackgroundGuide);
        uiHandler.removeCallbacks(launchFreezeNudge);
        uiHandler.removeCallbacks(launchAutoCheck);
        uiHandler.removeCallbacks(launchShellCheck);
        // 停掉网关探测循环：退后台不再每 ~50s 唤醒探测
        stopPolling();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 记下退后台的时间。只在「真的离开 App」时记：
        // 跳到本 App 里的设置页/网页页时 onStop 也会响，但进程仍在前台，
        // 系统不会冻结，不该算成后台。此刻自己的 onActivityStopped 还没跑，
        // 所以 startedActivities()==1 就是「只剩我这一扇窗口了」。
        if (!isChangingConfigurations() && App.startedActivities() <= 1) {
            FreezeGuard.markBackgrounded(this);
        }
        // 后台把页面上的常驻任务全停掉（路由页的长轮询、额度重试），
        // 回到前台时 onResume 会把当前这个页重新挂上。
        for (NativePage p : pages) {
            if (p != null) {
                p.onDetach();
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopPolling();
        uiHandler.removeCallbacksAndMessages(null);
        pool.shutdownNow();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        FloatingBallSheet.onActivityResult(this, requestCode, resultCode, data);
        if (requestCode == FileManager.REQ_IMPORT_FILE) {
            if (resultCode == RESULT_OK && data != null) {
                FileManager.onFilePicked(this, ui, data.getData());
            }
            return;
        }
        if (requestCode == PluginTools.REQ_PLUGIN_DIR) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                PluginTools.onFolderPicked(this, data.getData(), this::styleDialog);
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (tab != TAB_OVERVIEW) {
            selectTab(TAB_OVERVIEW, true);
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------
    // 线程
    // ------------------------------------------------------------------

    void bg(Runnable r) {
        try {
            pool.execute(r);
        } catch (Exception e) {
            Log.w(TAG, "后台任务没排上: " + e);
        }
    }

    void post(Runnable r) {
        uiHandler.post(r);
    }

    void postDelayed(Runnable r, long ms) {
        uiHandler.postDelayed(r, ms);
    }

    /** 撤掉一个挂起的任务（页面切走时要撤重试）。 */
    void cancel(Runnable r) {
        uiHandler.removeCallbacks(r);
    }

    // ------------------------------------------------------------------
    // 骨架
    // ------------------------------------------------------------------

    private void buildShell() {
        FrameLayout root = new FrameLayout(this);
        // 根布局不铺实色：页面自己在 shell 里铺底色，底栏悬浮在外面，
        // 它那圈空隙就透出系统壁纸（酷安那种观感）。
        root.setBackgroundColor(ui.pageBg());

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        // 页面铺满整屏：胶囊是浮在它上面的半透明层，透出来的是下面滚动的
        // 内容（酷安那种），不是壁纸 —— 所以这里不能留空。
        shell.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶栏放进一个可替换的槽位：自定义顶栏切换后要能整块重建
        // （胶囊的 add/remove 只在 buildHeader 里做一次，光改文字刷不出来）
        headerSlot = new LinearLayout(this);
        headerSlot.setOrientation(LinearLayout.VERTICAL);
        headerSlot.addView(buildHeader(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View conflictBanner = buildConflictBanner();
        if (conflictBanner != null) {
            headerSlot.addView(conflictBanner);
        }
        shownConflictPort = GatewayService.portConflict;
        shell.addView(headerSlot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pageHost = new FrameLayout(this);
        shell.addView(pageHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(shell);

        // 底部渐隐罩：内容滚到底时从下往上「逐渐清晰」，不再把半截字硬切在
        // 胶囊栏/导航条下面。放在 shell 之上、底栏之下；不可点、不拦触摸。
        // 高度取 bottomInset + 约 20dp，让渐隐从更高处开始；底部为不透明的页面
        // 底色，顶部同色 alpha=0。切主题会 recreate，按新 SURFACE 重新生成即可。
        View fade = new View(this);
        int fadeSurface = ui.col(M3.SURFACE);
        GradientDrawable fadeBg = new GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{fadeSurface, (fadeSurface & 0x00FFFFFF)});
        fade.setBackground(fadeBg);
        fade.setClickable(false);
        fade.setFocusable(false);
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, bottomInset(ui) + ui.dp(20));
        flp.gravity = Gravity.BOTTOM;
        root.addView(fade, flp);

        // 底栏是浮在内容上面的胶囊：不占布局高度，页面在它下面继续铺。
        // 宽度铺满（左右各留 16dp），像酷安那样一条横贯的胶囊，而不是中间
        // 一小块 —— 四个 tab 平分宽度，手指更好按。
        View bar = buildTabBar();
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM;
        // 照酷安那条的比例：左右只留一点点（8dp），离屏幕底边也近（10dp），
        // 整条细长横贯；上下留白靠胶囊自己的 padding，不靠外边距。
        blp.leftMargin = ui.dp(8);
        blp.rightMargin = ui.dp(8);
        blp.bottomMargin = ui.dp(6) + navHeight;
        root.addView(bar, blp);

        // 注意：这里**不**给 pageHost 留底部空白。内容要一直铺到屏幕底边，
        // 这样滚动时卡片从半透明胶囊下面经过，才有「浮在上面」的观感。
        // 最后一张卡会不会被挡住由页面自己的底部 padding 负责（见 NativePage）。
        setContentView(root);
    }

    /**
     * 悬浮底栏的高度（含外边距），页面用它算底部留白。
     *
     * <p>页面内容铺到屏幕底边（这样胶囊下面才有东西透出来），但最后一屏
     * 要能滚出胶囊，所以滚动内容自己再加这么多底部空白。
     */
    static int bottomInset(Ui ui) {
        // 底栏实际约 54dp（比之前低），外面上下各 14dp，再算上导航条。
        // 额外 +20dp 安全余量：K90 Pro Max 等高分辨率手势导航机上，
        // navigation_bar_height 返回很小（手势条），最后一张卡的标题会从
        // 胶囊栏下沿露出一条——用户（REDMI K90 Pro Max）实测反馈，宁可
        // 空白多留一点也不能露内容。
        return ui.dp(58) + ui.dp(6) * 2 + sNavHeight + ui.dp(20);
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int padH = ui.dp(14), padV = ui.dp(6);
        header.setPadding(padH, padV, ui.dp(6), padV);
        header.setMinimumHeight(ui.dp(60));

        avatar = new ImageView(this);
        avatar.setImageResource(R.drawable.ic_magpie_bird);
        avatar.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable av = new GradientDrawable();
        av.setShape(GradientDrawable.OVAL);
        av.setColor(ui.col(M3.PRIMARY_CONTAINER));
        avatar.setBackground(av);
        header.addView(avatar, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        // 长按喜鹊图标：自定义顶栏显示哪些胶囊
        avatar.setClickable(true);
        avatar.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                TopBarSheet.show(NativeHome.this, ui);
                return true;
            }
        });

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        // 标题优先：WRAP 占位（不被压扁），但限制最大宽度防止极端情况溢出。
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = ui.dp(10);
        tlp.rightMargin = ui.dp(6);
        header.addView(titles, tlp);
        // 弹性空隙：把右侧胶囊推到最右（标题不再吃 weight，靠它顶位）
        header.addView(new View(this), new LinearLayout.LayoutParams(0,
                ui.dp(1), 1f));

        TextView title = ui.textFixed("Agent2API", 19, M3.ON_SURFACE, true);
        // 大字体/窄屏时宁可省略号，也不逐字换行
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        try {
            int sw = getResources().getDisplayMetrics().widthPixels;
            title.setMaxWidth(Math.round(sw * 0.42f));
        } catch (Throwable ignored) {
        }
        titles.addView(title);

        LinearLayout stateRow = ui.row();
        stateRow.setLayoutParams(ui.matchWrap(2));
        stateDot = new View(this);
        stateDot.setBackgroundResource(R.drawable.dot_off);
        stateRow.addView(stateDot, new LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)));
        stateText = ui.textFixed(getString(R.string.header_starting), 12,
                M3.ON_SURFACE_VARIANT, false);
        stateText.setSingleLine(true);
        LinearLayout.LayoutParams slp = ui.wrap();
        slp.leftMargin = ui.dp(6);
        stateRow.addView(stateText, slp);
        titles.addView(stateRow);

        gwPill = ui.textFixed("", 11.5f, M3.ON_SURFACE_VARIANT, false);
        ui.pastelPill(gwPill, R.drawable.ic_gauge, Pastel.SKY);
        gwPill.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        gwPill.setGravity(Gravity.CENTER);
        gwPill.setSingleLine(true);
        gwPill.setEllipsize(android.text.TextUtils.TruncateAt.END);
        gwPill.setMaxWidth(ui.dp(150));
        try {
            gwPill.setAutoSizeTextTypeUniformWithConfiguration(
                    Math.round(Ui.spPxFixedOf(this, 9f)),
                    Math.round(Ui.spPxFixedOf(this, 11.5f)), 1,
                    android.util.TypedValue.COMPLEX_UNIT_PX);
        } catch (Throwable ignored) {
        }
        gwPill.setVisibility(android.view.View.VISIBLE);
        gwPill.setOnClickListener(v -> showGatewayDialog());
        gwPill.setOnLongClickListener(v -> {
            openWebUi();
            return true;
        });
        LinearLayout.LayoutParams glp = ui.wrap();
        glp.rightMargin = ui.dp(4);
        // 「网关」胶囊不再放进顶栏：主页上已经有网关开关、地址和端口了，
        // 顶上再挂一个重复的按钮只会挤地方。对象仍然建出来（refreshHeader
        // 会更新它的文案），只是不加进 header。
        gwPill.setVisibility(android.view.View.GONE);

        // 中间的「插件」胶囊：和「局域网」同一套样式，点一下直接开网页的
        // 插件页（插件安装、登录、开关都在那里，原生做不完）。
        // 与「网关」胶囊同款：SURFACE 底 + OUTLINE_VARIANT 描边，三个按钮颜色一致
        pluginPill = ui.textFixed("插件", 11.5f, M3.ON_SURFACE_VARIANT, false);
        ui.pastelPill(pluginPill, R.drawable.ic_plug, Pastel.VIOLET);
        pluginPill.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        pluginPill.setGravity(Gravity.CENTER);
        pluginPill.setOnClickListener(v -> openWebView("plugins"));
        LinearLayout.LayoutParams plp = ui.wrap();
        plp.rightMargin = ui.dp(4);
        if (Prefs.topbarOn(this, Prefs.TOP_PLUGIN)) {
            header.addView(pluginPill, plp);
        }

        lanPill = ui.textFixed("", 11.5f, M3.ON_SURFACE_VARIANT, false);
        ui.pastelPill(lanPill, R.drawable.ic_radio, Pastel.MINT);
        lanPill.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        lanPill.setGravity(Gravity.CENTER);
        lanPill.setOnClickListener(v -> showLanDialog());
        LinearLayout.LayoutParams llp = ui.wrap();
        llp.rightMargin = ui.dp(2);
        // 「本机 / 局域网」胶囊也不放顶栏了：主页上已经写明当前是仅本机还是
        // 已开局域网，设置页里有对应开关，顶栏这个纯属占地方。
        lanPill.setVisibility(android.view.View.GONE);

        // 「后台」胶囊（默认隐藏，用户可在长按图标里打开）
        // 文案只用两个字：顶栏四个胶囊并排，四个字会把「局域网」挤出去。
        // 配色和另外三个一致（pastelPill + 色相），不用旧的灰底灰字。
        if (Prefs.topbarOn(this, Prefs.TOP_CONSOLE)) {
            TextView consolePill = ui.textFixed("后台", 11.5f,
                    M3.ON_SURFACE_VARIANT, false);
            ui.pastelPill(consolePill, R.drawable.ic_monitor_cog, Pastel.SAND);
            consolePill.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
            consolePill.setGravity(Gravity.CENTER);
            consolePill.setOnClickListener(v -> openWebUi());
            LinearLayout.LayoutParams clp = ui.wrap();
            clp.rightMargin = ui.dp(2);
            header.addView(consolePill, clp);
        }

        TextView menu = ui.textFixed("\u22EE", 20, M3.ON_SURFACE_VARIANT, true);
        menuBtn = menu;
        menu.setGravity(Gravity.CENTER);
        menu.setBackgroundResource(selectableItemBackground());
        menu.setOnClickListener(v -> showMenu());
        header.addView(menu, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        excludeFromGestures(menu);

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.addView(header);
        return wrap;
    }

    private int selectableItemBackground() {
        android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true);
        return tv.resourceId;
    }

    /**
     * 悬浮胶囊底栏。
     *
     * <p>观感照酷安那条：整条是一颗横贯屏幕的胶囊，四周留空隙、透出下面的
     * 内容；四个 tab 平分宽度，选中的那颗带一块更亮的胶囊底。
     * 胶囊本身是一层半透明的亮色玻璃（{@link M3#SURFACE_BRIGHT} + alpha）。
     */
    private View buildTabBar() {
        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setGravity(Gravity.CENTER);

        // ===== 液态玻璃（Liquid Glass）底栏 =====
        //
        // Android 没有「view 的背景模糊」API（RenderEffect 会把自身内容一起糊掉，
        // 图标就成马赛克），WindowManager 的 blurBehind 只对整窗口生效。所以用
        // 多层叠加模拟玻璃质感，四层：
        //   ① 基础层：SURFACE_BRIGHT 高透明（约 82%），内容能从底下透出来
        //   ② 渐变层：上亮下暗的垂直渐变，模拟玻璃的厚度与光折射
        //   ③ 高光描边：顶部亮线 + 1dp 半透明外描边，玻璃边缘的折光
        //   ④ 悬浮阴影：elevation，从内容上浮起
        //
        // 为什么用 SURFACE_BRIGHT：它随明暗主题自动切换（浅色近纯白/深色近黑），
        // alpha 控制通透度，两套主题都成立，不用另写深色分支。
        int bright = ui.col(M3.SURFACE_BRIGHT);
        int rgb = bright & 0x00FFFFFF;

        // ① 基础层：82% 不透明，页面内容从底下隐约透出
        GradientDrawable base = ui.round(rgb | 0xD2000000, 999);
        // ③ 外描边：极淡的亮边，玻璃边缘
        base.setStroke(Math.max(1, ui.dp(1)), rgb | 0x70000000);

        // ② 渐变层：顶部更亮（受光面）、底部略暗（背光面），做出玻璃厚度
        GradientDrawable sheen = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{rgb | 0x38000000, rgb | 0x08000000, 0x00000000});
        sheen.setCornerRadius(ui.dp(999));

        android.graphics.drawable.LayerDrawable layers =
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[]{base, sheen});
        // 内边距调整让高光贴在边缘（inset 0 表示不缩）
        layers.setLayerInset(0, 0, 0, 0, 0);
        layers.setLayerInset(1, 1, 1, 1, 1);

        tabBar.setBackground(layers);
        // ④ 悬浮阴影
        tabBar.setElevation(ui.dp(12));
        tabBar.setClipToOutline(false);
        tabBar.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(android.view.View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), v.getHeight() / 2f);
            }
        });

        int padH = ui.dp(8), padV = ui.dp(8);
        tabBar.setPadding(padH, padV, padH, padV);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBar.setLayoutParams(blp);

        String[] names = {"主页", "设置"};
        // Lucide 矢量图标（替换原来的 ◉ ≡ ◑ ◇ ⇄ 字符符号）
        int[] glyphs = {R.drawable.ic_layout_dashboard, R.drawable.ic_shield_check};
        tabViews.clear();
        tabGlyphs.clear();
        for (int i = 0; i < names.length; i++) {
            final int index = i;

            LinearLayout item = ui.column();
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, ui.dp(5), 0, ui.dp(5));

            android.widget.ImageView glyph = ui.icon(glyphs[i], M3.ON_SURFACE_VARIANT, 22);
            item.addView(glyph);

            TextView t = ui.textFixed(names[i], 11.5f, M3.ON_SURFACE_VARIANT, true);
            t.setGravity(Gravity.CENTER);
            t.setIncludeFontPadding(false);
            LinearLayout.LayoutParams tlp = ui.wrap();
            tlp.topMargin = ui.dp(3);
            item.addView(t, tlp);

            item.setOnClickListener(v -> {
                // 已在这个 tab 上时再点：收起展开的卡片并回到顶部初始位置
                if (index == tab) {
                    currentPage().collapseAndScrollTop();
                    return;
                }
                selectTab(index, true);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(ui.dp(2), 0, ui.dp(2), 0);
            tabBar.addView(item, lp);
            tabViews.add(t);
            tabGlyphs.add(glyph);
            tabItems.add(item);
        }
        return tabBar;
    }

    // ------------------------------------------------------------------
    // tab
    // ------------------------------------------------------------------

    NativePage currentPage() {
        if (pages[tab] == null) {
            pages[tab] = createPage(tab);
        }
        return pages[tab];
    }

    private NativePage createPage(int which) {
        if (which == 1) {
            return new NativePageSettings(this);
        }
        return new NativePageHome(this);
    }

    void selectTab(int which, boolean refresh) {
        tab = Math.max(0, Math.min(1, which));
        // 设计稿：选中态用青色文字 + 青色图标，无胶囊背景，更克制
        // 每个 tab 一个固定色相（概览蓝 / 用量金 / 账号紫 / 脱敏绿 / 路由青）：
        // 选中＝饱和色 + 淡色胶囊底，未选中＝灰。靠色相形成肌肉记忆。
        for (int i = 0; i < tabViews.size(); i++) {
            boolean on = i == tab;
            int hue = Pastel.tabHue(i);
            TextView t = tabViews.get(i);
            t.setTextColor(on ? Pastel.fg(this, hue) : ui.col(M3.ON_SURFACE_VARIANT));
            if (i < tabGlyphs.size()) {
                tabGlyphs.get(i).setColorFilter(on
                        ? Pastel.fg(this, hue) : ui.col(M3.ON_SURFACE_VARIANT));
                tabGlyphs.get(i).setAlpha(on ? 1f : 0.72f);
            }
            if (i < tabItems.size()) {
                // 选中：该 tab 色相的 18% 淡底胶囊；未选中：透明
                tabItems.get(i).setBackground(on
                        ? ui.round(Pastel.fill(this, hue, 0x4A), 999) : null);
            }
        }
        // 上一个页如果挂着常驻轮询，先收掉，别在后台空转；
        // 当前这页在下面 currentPage() 之后**统一 attach 一次**即可，这里不要再
        // 给当前页 onAttach（否则会调两次，非幂等页面会重复注册/重复轮询）。
        for (int i = 0; i < pages.length; i++) {
            if (pages[i] == null) {
                continue;
            }
            if (i != tab) {
                pages[i].onDetach();
            }
        }

        NativePage p = currentPage();
        p.onAttach();
        pageHost.removeAllViews();
        pageHost.addView(p.view(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 切页要从头看：上一个页的滚动位置留着没意义（而且点进来看到一半的内容很奇怪）
        p.view().post(() -> p.view().scrollTo(0, 0));
        // 这里**不要**在网关没就绪时调 p.showWaiting()：那会把页面已经画好的内容
        // 直接清掉，表现为「切到设置页也显示『网关正在启动…』」，而且因为页面自己
        // 的重试随后又被覆盖，怎么下拉都回不来。页面内部已经在 load() 失败时
        // 自己走等待态并排重试，这里只负责触发一次加载、保证轮询在跑。
        if (refresh) {
            p.refresh(false);
        }
        if (!gatewayReady && !polling) {
            pollGateway();
        }
    }

    // ------------------------------------------------------------------
    // 网关
    // ------------------------------------------------------------------

    /**
     * 没拿到 Shizuku 授权就弹一次授权框。
     *
     * <p>必须由 App 主动请求：Shizuku 管理器的应用列表只显示「申请过」的 App，
     * 不请求就压根不在列表里，用户没地方勾。
     *
     * <p>内核要以 shell 身份（seccomp=0）启动，否则 glibc 那个 Rust 二进程会被
     * SIGSYS(159) 杀掉 —— 见 {@link A2aService} 类注释。
     */
    private void requestShizukuIfNeeded() {
        try {
            if (!ShizukuShell.hasBinder() || ShizukuShell.granted()) {
                return;
            }
            ShizukuShell.request(this, granted -> {
                if (granted) {
                    A2aService.restart(this);
                    startGateway();
                    pollGateway();
                } else {
                    toast("未授权 Shizuku，网关可能起不来");
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "请求 Shizuku 授权失败: " + t);
        }
    }

    private void startGateway() {
        try {
            A2aService.start(this);
        } catch (Exception e) {
            Log.e(TAG, "网关服务起不来", e);
        }
    }

    /** 主动停掉网关探测循环：递增代际让在飞循环退出，并复位 polling。 */
    private void stopPolling() {
        pollGen++;
        polling = false;
    }

    private void pollGateway() {
        if (polling) {
            return;
        }
        polling = true;
        final int myGen = ++pollGen;
        bg(() -> {
            String host = Prefs.browserHost(this);
            int port = GatewayService.webPort(this);
            for (int i = 0; i < 200; i++) {
                // 被 pause/destroy 取消、代际被新一次取代、或线程被中断 → 立即退出，
                // 不再在后台空转（原先没这些检查，退后台仍每 ~50s 唤醒探测）。
                if (myGen != pollGen || isDestroyed() || isFinishing()
                        || Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (GatewayService.portOpen(host, port)) {
                    post(() -> {
                        if (myGen != pollGen) {
                            return;   // 已失效：旧代回调不要改状态
                        }
                        polling = false;
                        pollFailCount = 0;
                        pollRetryAt = 0;
                        gatewayReady = true;
                        refreshHeader();
                        // 网关就绪后把壳里的局域网开关推给 magpie（幂等）
                        LanSync.pushIfNeeded(this);
                        currentPage().refresh(false); // 网关就绪走 TTL（30s 内不重复拉）
                    });
                    return;
                }
                GatewayService.sleep(250);
            }
            post(() -> {
                if (myGen != pollGen) {
                    return;
                }
                polling = false;
                gatewayReady = false;
                // 失败退避：连续失败越多，下次允许重扫越晚，上限 60s。仅前台续扫。
                pollFailCount++;
                long backoff = Math.min(60_000L, 3_000L * pollFailCount);
                pollRetryAt = System.currentTimeMillis() + backoff;
                refreshHeader();
                // 轮询没等到端口时**什么都不做**。
                //
                // 原先这里会给当前页铺「网关正在启动…」，问题是它不分页面：
                // 主页和设置页是纯本地操作（按钮、地址复制、跳系统设置），
                // 网关在不在线都不影响它们，被换成等待画面纯属添乱，而且
                // 因为页面自己的重试随后被覆盖，用户怎么下拉都恢复不了。
                //
                // 现在状态只体现在顶栏的状态点和主页的「网关运行中/已停止」，
                // 页面内容归页自己管。
            });
        });
    }

    /**
     * 顶栏状态点、地址胶囊、局域网胶囊。
     *
     * <p>每 2 秒调一次，所以**值没变就别碰 View**：{@code setText} 会触发布局
     * 测量和重绘，两年下来是白白几百次无用的 measure/layout。
     *
     * @param force 忽略缓存强制刷一遍（onResume、改设置后要用）
     */
    void refreshHeader() {
        refreshHeader(false);
    }

    /**
     * 整块重建顶栏。
     *
     * <p>{@link #refreshHeader()} 只更新已有胶囊的文字，**不能增删胶囊**——
     * 「自定义顶栏」里勾选/取消的项，add/remove 只在 {@code buildHeader()} 里
     * 执行一次。所以切换显示项后必须走这个方法重建，而不是只刷文字。
     * 面板保持打开，用户点完就能看到顶栏实时变化。
     */
    void rebuildHeader() {
        if (headerSlot == null) {
            return;
        }
        headerSlot.removeAllViews();
        headerSlot.addView(buildHeader(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View conflictBanner = buildConflictBanner();
        if (conflictBanner != null) {
            headerSlot.addView(conflictBanner);
        }
        // 清掉缓存，让 refreshHeader 认为所有值都变了，强制刷一遍
        headerGw = null;
        headerLan = null;
        headerState = -1;
        refreshHeader(true);
    }

    /** 上次已反映到 header 的端口冲突值（0=无）：变了才重建 header 横幅。 */
    private int shownConflictPort = -1;

    private int headerState = -1;
    private String headerGw, headerLan;

    /**
     * 端口冲突横幅（header 下方常驻，可关）：端口被别的程序占用时提示，点「知道了」按端口记忆。
     * 无冲突 / 该端口已被「知道了」→ 返回 null。
     */
    private View buildConflictBanner() {
        int port = GatewayService.portConflict;
        if (port == 0 || port == Prefs.portConflictDismissedPort(this)) {
            return null;
        }
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.round(ui.col(M3.ERROR_CONTAINER), ui.dp(12)));
        int pad = ui.dp(12);
        card.setPadding(pad, ui.dp(9), pad, ui.dp(9));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(ui.dp(10), ui.dp(2), ui.dp(10), ui.dp(6));
        card.setLayoutParams(clp);

        String owner = GatewayService.portConflictOwner;
        String titleText;
        String bodyText;
        if (owner == null || owner.isEmpty()) {
            // 我们自己的残留（一般已被自动清理；到这里说明清理失败）或未知
            titleText = "⚠ 端口 " + port + " 被占用";
            bodyText = "上次运行的 magpie 进程还没退出。请点「重启网关」或重启手机。";
        } else {
            titleText = "⚠ 端口 " + port + " 被「" + owner + "」占用";
            bodyText = "请先关闭「" + owner + "」，或在设置里换一个端口。";
        }
        TextView title = ui.text(titleText, 13, M3.ON_ERROR_CONTAINER, true);
        card.addView(title);
        TextView body = ui.text(bodyText, 11.5f, M3.ON_ERROR_CONTAINER, false);
        body.setLineSpacing(ui.dp(2), 1f);
        body.setLayoutParams(ui.matchWrap(4));
        card.addView(body);

        TextView ok = ui.pill("知道了", M3.SURFACE_CONTAINER_HIGH, M3.ON_SURFACE);
        ok.setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6));
        ok.setOnClickListener(v -> {
            Prefs.setPortConflictDismissedPort(NativeHome.this, port);
            rebuildHeader();
        });
        LinearLayout.LayoutParams olp = ui.wrap();
        olp.topMargin = ui.dp(6);
        olp.gravity = Gravity.END;
        card.addView(ok, olp);
        return card;
    }
    /** 顶栏槽位：切换「自定义顶栏」后整块重建，让胶囊实时增删。 */
    private LinearLayout headerSlot;

    private void refreshHeader(boolean force) {
        // 状态必须以 A2aService 为准。
        //
        // 原来这里读 GatewayService.isAlive()/gatewayReady —— 那是 magpie 的内核，
        // 跟 Agent2API 完全是两套东西。结果网关明明 200 了，顶栏还是「已停止」，
        // 因为 GatewayService 那边压根没起。
        boolean running = A2aService.isRunning(this);
        boolean starting = !running && A2aService.isStarting();
        int state = running ? 2 : starting ? 1 : 0;

        if (force || state != headerState) {
            headerState = state;
            stateDot.setBackgroundResource(running
                    ? R.drawable.dot_ok : R.drawable.dot_off);
            stateText.setText(running ? "运行中"
                    : starting ? "启动中"
                    : "已停止");
            // 起来了就同步网关就绪标志，让 selectTab 之类的旧逻辑也一致
            gatewayReady = running;
        }
        // 网关没起：只有前台、且过了失败退避时间才续扫，避免退后台还被每 2s 拉起来。
        if (state == 0 && !polling && resumed
                && System.currentTimeMillis() >= pollRetryAt) {
            pollGateway();
        }

        String gw = Prefs.browserHost(this) + ":" + GatewayService.gatewayPort(this);
        // 精简模式只显示「网关」两个字；否则显示完整地址（窄屏靠 autoSize 缩字号）
        String gwShow = Prefs.topbarOn(this, Prefs.TOP_COMPACT) ? "网关" : gw;
        if (force || !gwShow.equals(headerGw)) {
            headerGw = gwShow;
            gwPill.setText(gwShow);
        }
        String lan = Prefs.lan(this) ? "局域网" : "本机";
        if (force || !lan.equals(headerLan)) {
            headerLan = lan;
            lanPill.setText(lan);
        }

        // syncNotification 内部已按状态翻转去重（lastNotifAlive），
        // ticker 每 2 秒调它不会重发通知。
        if (running) {
            GatewayService.syncNotification(this, true);
        }

        // 端口冲突：ticker 每 2s 调一次，冲突值变了就重建 banner + 首次 Toast（只提示不改端口）
        int pc = GatewayService.portConflict;
        if (pc != shownConflictPort) {
            shownConflictPort = pc;
            if (headerSlot != null) {
                rebuildHeader();
            }
        }
        if (pc != 0 && !Prefs.portConflictToastShown(this)) {
            Prefs.setPortConflictToastShown(this, true);
            toast("端口 " + pc + " 被其他程序占用，magpie 可能连不上");
        }
    }

    // ------------------------------------------------------------------
    // 菜单
    // ------------------------------------------------------------------

    /**
     * 顶栏 ⋮：外壳能做的事全在这儿。
     *
     * <p>不用 AlertDialog 的纯文字列表（那样就是一排字，没有边界），改成
     * 自己搭的底部面板：每个动作都是一张带圆角底、描边、涟漪的卡片，
     * 左边一个图标底块，右边标题 + 一行说明。分组标题是浅色小字。
     */
    private void showMenu() {
        MenuSheet.show(this, ui, this::runMenuAction);
    }

    /**
     * 卡片底：浅色主题用「比页面更亮」的近白底、不描边，靠明度差分层；
     * 深色主题反过来——页面已经很暗，卡片再亮就没有层次，所以保留一圈极淡描边。
     */
    /** 菜单动作表：和 {@link #showMenu()} 里的 titles 一一对应。 */
    /** 打开网页界面并落到「供应商」页（账号页的「添加供应商」按钮用）。 */
    void openProvidersPage() {
        openWebView("providers");
    }

    /** 打开壳内 WebView 网页登录（E2Sci / ChatExcel）。 */
    void openWebLogin(String url) {
        String provider = url != null && url.contains("chatexcel") ? "chatexcel" : "e2sci";
        startActivity(new Intent(this, WebLoginActivity.class)
                .putExtra(WebLoginActivity.EXTRA_URL, url)
                .putExtra(WebLoginActivity.EXTRA_PROVIDER, provider));
    }

    void chromeLoginMarvis() {
        PluginTools.promptMarvisCallback(this, ui, this::styleDialog);
    }

    void chromeLoginE2Sci() {
        openWebLogin(WebLoginActivity.URL_E2SCI);
    }

    void chromeLoginChatExcel() {
        openWebLogin(WebLoginActivity.URL_CHATEXCEL);
    }

    void runMenuAction(int group, int index, String title) {
        // 单组菜单，只看 index
        switch (index) {
            case 0:
                openWebUi();
                break;
            case 1:
                ThemeSheet.show(this, ui);
                break;
            case 2:
                LayoutScaleSheet.show(this, ui);
                break;
            case 3:
                TopBarSheet.show(this, ui);
                break;
            case 4:
                openSettings();
                break;
            default:
                showAbout();
                break;
        }
    }



    /** 菜单「安装 Antigravity CLI」：先确认（说明体积），再后台下载安装。 */
    private void installAntigravityCli() {
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("安装 Antigravity CLI")
                .setMessage("给 Antigravity 供应商装 CLI。将从官方源下载 android arm64 包：\n"
                        + "下载约 65MB，约 200MB 磁盘占用。\n"
                        + "装好后去供应商页点“重试”即可登录。\n\n现在开始？")
                .setPositiveButton("开始安装", (d, w) -> runAntigravityInstall())
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    private void runAntigravityInstall() {
        final AlertDialog busy = new AlertDialog.Builder(this)
                .setTitle("安装 Antigravity CLI")
                .setMessage("正在下载安装…（约 65MB，请保持前台）")
                .setCancelable(false)
                .create();
        styleDialog(busy);
        busy.show();
        AntigravityCli.install(this, new AntigravityCli.Progress() {
            @Override
            public void onProgress(int percent) {
                if (percent >= 0 && busy.isShowing()) {
                    busy.setMessage("正在下载… " + percent + "%（约 65MB）");
                }
            }

            @Override
            public void onDone(String version, String path, long size) {
                if (busy.isShowing()) {
                    busy.dismiss();
                }
                toast("已安装 Antigravity CLI " + version + "，去供应商页点“重试”登录");
            }

            @Override
            public void onError(String reason) {
                if (busy.isShowing()) {
                    busy.dismiss();
                }
                toast("安装失败：" + reason);
            }
        });
    }

    /**
     * 复制带 key 的网页登录链接。
     *
     * <p>为什么要有这条：magpie 网页对没带 key 的请求会回一张「magpie web」
     * 登录页，要你粘 MAGPIE_WEB_KEY。用户手上通常没有那串东西，就卡在登录页。
     * 而壳自己就知道 key（{@link GatewayService#webUrl} 拼的就是它）。
     *
     * <p><b>只复制本机回环这一条</b>：用户是在自己手机上复制、粘到本机浏览器，
     * 127.0.0.1 就够。绝不能把局域网地址用换行拼进去 —— 粘进地址栏后换行会
     * 污染 ?k= 参数，magpie 就报「this link's key is not this magpie web's」。
     */
    private void copyWebLoginLink() {
        String link = GatewayService.webUrl(this);
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("magpie", link));
        }
        toast(Prefs.lan(this)
                ? "已复制本机登录链接，粘到浏览器即可"
                : "已复制登录链接，粘到浏览器即可（带 key，不用再输）");
    }

    /** 复制「控制后台最后停留那页」的完整地址（含 k=）；没记录就提示先去逛一圈。 */
    private void copyLastWebUrl() {
        String url = Prefs.lastWebUrl(this);
        if (url == null || url.isEmpty()) {
            toast("还没有记录，先去控制后台逛一圈");
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("magpie", url));
        }
        toast("已复制上次网页地址");
    }

    /** 菜单「固定网关当前访问密钥（K值）」：确认后锁定当前 k，重启网关生效。 */
    private void pinWebKey() {
        final String k = Prefs.webKey(this);
        if (isWebKeyLockedSafe()) {
            AlertDialog dlg = new AlertDialog.Builder(this)
                    .setTitle("固定访问密钥")
                    .setMessage("当前 K 值已固定为 " + k)
                    .setPositiveButton("知道了", null)
                    .create();
            styleDialog(dlg);
            dlg.show();
            return;
        }
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("固定访问密钥")
                .setMessage("将把当前 K 值固定为：\n" + k
                        + "\n\n之后重启网关/App 都不会变（清除 App 数据才会重置）。确定？")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    if (lockWebKeySafe()) {
                        GatewayService.restart(this);
                        toast("已固定，网关重启中…");
                    } else {
                        toast("固定失败：当前版本暂不支持");
                    }
                })
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /** 反射调 Prefs.isWebKeyLocked(Context)（core 新增；未到位时按未锁定处理）。 */
    private boolean isWebKeyLockedSafe() {
        return Prefs.isWebKeyLocked(this);
    }

    /** 反射调 Prefs.lockWebKey(Context)（core 新增；成功返回 true）。 */
    private boolean lockWebKeySafe() {
        Prefs.lockWebKey(this);
        return true;
    }

    /** 菜单「隐藏最近任务（防误删）」：AppTask.setExcludeFromRecents 立即生效，不重启不 finish。 */
    private void toggleHideRecents() {
        boolean newVal = !Prefs.hideFromRecents(this);
        Prefs.setHideFromRecents(this, newVal);
        applyHideFromRecents(this, newVal);
        toast(newVal ? "已隐藏，最近任务里看不到 magpie 了" : "已恢复显示在最近任务");
    }

    /** 通过 Intent 标志把当前 task 从系统「最近任务」排除/恢复（Activity 无 setExcludeFromRecents，这是标准可用的做法）。 */
    static void applyHideFromRecents(android.app.Activity act, boolean hide) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) act.getSystemService(
                    android.content.Context.ACTIVITY_SERVICE);
            if (am == null) {
                return;
            }
            java.util.List<android.app.ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null) {
                return;
            }
            for (android.app.ActivityManager.AppTask t : tasks) {
                t.setExcludeFromRecents(hide);   // 立即生效：true=移出最近任务，false=恢复
            }
        } catch (Throwable ignored) {
        }
    }

    /** 用系统浏览器打开 magpie 网页（带 key，直接登进去）。 */
    private void openInBrowser() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GatewayService.webUrl(this))));
        } catch (Exception e) {
            toast("打不开浏览器：" + e.getMessage());
        }
    }

    /** 给 NativePage 系用的弹窗样式入口（同 {@link #styleDialog}）。 */
    void styleDialogPublic(android.app.AlertDialog dlg) {
        styleDialog(dlg);
    }

    private void styleDialog(AlertDialog dlg) {
        try {
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(ui.dialogBg());
            }
        } catch (Exception ignored) {
        }
        dlg.setOnShowListener(x -> {
            for (int id : new int[]{AlertDialog.BUTTON_POSITIVE,
                    AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE}) {
                android.widget.Button b = dlg.getButton(id);
                if (b != null) {
                    b.setTextColor(ui.col(M3.PRIMARY));
                    b.setBackground(ui.dialogBtnBg());
                    android.view.ViewGroup.LayoutParams blp0 = b.getLayoutParams();
                    if (blp0 instanceof android.widget.LinearLayout.LayoutParams) {
                        android.widget.LinearLayout.LayoutParams blp =
                                (android.widget.LinearLayout.LayoutParams) blp0;
                        blp.setMargins(ui.dp(6), 0, ui.dp(6), 0);
                        b.setLayoutParams(blp);
                    }
                }
            }
        });
    }

    private void openWebUi() {
        openWebView(null);
    }

    /**
     * 打开网页界面，并停在指定的那一页。
     *
     * <p>magpie 的网页是单页应用，页面靠 URL 的 hash 切换（`#view=plugins`）。
     * 传 {@code view} 就直接落到那一页，省得用户自己再点一遍。
     *
     * @param view 要落的页（"plugins" / "providers" / "usage" …），null 就是首页
     */
    void openWebView(String view) {
        try {
            Intent i = new Intent(this, MainActivity.class);
            if (view != null && !view.isEmpty()) {
                i.putExtra(MainActivity.EXTRA_VIEW, view);
            }
            startActivity(i);
        } catch (Exception e) {
            toast("打不开网页界面：" + e.getMessage());
        }
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    private void copyGateway() {
        String url = "http://" + Prefs.browserHost(this) + ":"
                + GatewayService.gatewayPort(this) + "/v1";
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("magpie", url));
        }
        toast("已复制 " + url);
    }

    /**
     * 点顶栏地址胶囊弹出的网关信息卡：本机地址 + 密钥掩码，
     * 三个按钮：复制密钥 / 关闭 / 复制网关。
     */
    private void showGatewayDialog() {
        final String url = "http://" + Prefs.browserHost(this) + ":"
                + GatewayService.gatewayPort(this) + "/v1";
        // 读局域网密钥是磁盘 IO：放后台读，回到主线程再弹窗（别在主线程读文件卡顿）。
        LanInfo.lanSecretAsync(this, secret -> buildGatewayDialog(url, secret));
    }

    private void buildGatewayDialog(String url, final String secret) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("网关地址\n  ").append(url);
        if (secret != null && !secret.isEmpty()) {
            sb.append("\n\n局域网密钥（其它设备连过来用）\n  ").append(LanInfo.mask(secret));
            sb.append("\n\n本机调用不需要密钥（Authorization 填任意值，如 magpie）");
        } else {
            // 没开共享 ≠ 没法用：本机 127.0.0.1 调用网关接受任何值，
            // 上游 gateway.go: "listens on loopback and accepts anything"
            sb.append("\n\n本机调用\n  无需密钥：AI 工具的 Authorization 填任意值"
                    + "（Magpie 默认密钥：magpie），地址填上面那条即可。");
            sb.append("\n\n局域网密钥\n  还没有（共享没开；开了才会生成给其它设备用的密钥）");
        }

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("网关信息")
                .setMessage(sb.toString())
                .setPositiveButton("复制网关", (d, w) -> copyGateway());
        if (secret != null && !secret.isEmpty()) {
            b.setNeutralButton("复制密钥", (d, w) -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("magpie", secret));
                }
                toast("已复制完整密钥");
            });
        } else {
            // 没开共享时给一个「复制本机调用示例」：地址 + Authorization 一起给，
            // 用户粘到 AI 工具配置里就能用，不用自己拼
            b.setNeutralButton("复制本机调用", (d, w) -> {
                String example = "网关地址: " + url + "\n"
                        + "Authorization: Bearer magpie  （Magpie 默认密钥：magpie）";
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("magpie", example));
                }
                toast("已复制地址和调用说明");
            });
        }
        b.setNegativeButton("关闭", null);
        AlertDialog dlg = b.create();
        styleDialog(dlg);
        dlg.show();
    }

    /** 给 NativePage 系用的 toast 入口。 */
    void toastPublic(String s) {
        toast(s);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void showLanDialog() {
        // 网卡枚举 + 读密钥都是阻塞操作：都放后台，两块都回来后再回主线程拼弹窗。
        LanInfo.lanSecretAsync(this, secret ->
                LanInfo.localIpsAsync(ips -> buildLanDialog(ips, secret)));
    }

    private void buildLanDialog(List<String> ips, final String secret) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("网关地址\n");
        if (ips == null || ips.isEmpty()) {
            sb.append("  没找到局域网地址\n");
        } else {
            for (String ip : ips) {
                sb.append("  http://").append(ip).append(':')
                        .append(GatewayService.gatewayPort(this)).append("/v1\n");
            }
        }
        if (secret != null && !secret.isEmpty()) {
            sb.append("\n密钥\n  ").append(LanInfo.mask(secret)).append('\n');
        } else {
            sb.append("\n密钥\n  还没有（共享没开或密钥已停用）\n");
        }
        if (!Prefs.lan(this)) {
            sb.append("\n局域网访问现在是关的，去设置里打开才能被别的设备连上。");
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("局域网访问")
                .setMessage(sb.toString())
                .setPositiveButton("复制地址", (d, w) -> {
                    String url = "http://" + (ips == null || ips.isEmpty()
                            ? "127.0.0.1" : ips.get(0)) + ":" + GatewayService.gatewayPort(this) + "/v1";
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("magpie", url));
                    }
                    toast("已复制 " + url);
                });
        // 密钥能拿到时给一个「复制密钥」按钮（明文进剪贴板）
        if (secret != null && !secret.isEmpty()) {
            b.setNeutralButton("复制密钥", (d, w) -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("magpie", secret));
                }
                toast("已复制完整密钥");
            });
        }
        b.setNegativeButton("关闭", null);
        AlertDialog dlg = b.create();
        styleDialog(dlg);
        dlg.show();
    }

    private void showLog() {
        String log = GatewayService.lastLog(200);
        if (log == null || log.trim().isEmpty()) {
            log = "（还没有输出）";
        }
        ScrollView sc = new ScrollView(this);
        TextView t = new TextView(this);
        t.setText(log);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(11.5f));
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setTextColor(ui.col(M3.ON_SURFACE_VARIANT));
        int p = ui.dp(16);
        t.setPadding(p, p, p, p);
        t.setTextIsSelectable(true);
        sc.addView(t);

        // 自建内容：日志 + 底部按钮行（四个动作，含「导出诊断包」）
        LinearLayout box = ui.column();
        LinearLayout head = ui.row();
        head.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(6));
        head.addView(ui.text("magpie 日志（最后 200 行）", 18, M3.ON_SURFACE, true), ui.weight(1));
        box.addView(head);
        LinearLayout scWrap = ui.column();
        scWrap.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(420)));
        box.addView(scWrap);

        LinearLayout actions = ui.row();
        actions.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(10));
        TextView copy = ui.text("复制全部", 13.5f, M3.PRIMARY, true);
        copy.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("magpie", t.getText().toString()));
            }
            toast("已复制日志");
        });
        actions.addView(copy, ui.weight(1));

        TextView diag = ui.text("导出诊断包", 13.5f, M3.PRIMARY, true);
        diag.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        diag.setOnClickListener(v -> confirmAndDiagnose());
        actions.addView(diag, ui.weight(1));

        TextView report = ui.text("上报问题", 13.5f, M3.PRIMARY, true);
        report.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        report.setOnClickListener(v -> ReportIssue.show(this, ui));
        actions.addView(report, ui.weight(1));

        TextView close = ui.text("关闭", 13.5f, M3.PRIMARY, true);
        close.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        close.setOnClickListener(v -> {
            if (v.getTag() instanceof android.app.Dialog) {
                ((android.app.Dialog) v.getTag()).dismiss();
            }
        });
        actions.addView(close, ui.weight(1));
        box.addView(actions);

        android.app.Dialog dlg = new android.app.Dialog(this, R.style.Theme_Magpie_Sheet);
        close.setTag(dlg);
        GradientDrawable bg = ui.round(ui.pageBg(), 28);
        bg.setCornerRadii(new float[]{
                ui.dp(28), ui.dp(28), ui.dp(28), ui.dp(28), 0, 0, 0, 0});
        box.setBackground(bg);
        dlg.setContentView(box);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setGravity(Gravity.BOTTOM);
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.88f);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.min(maxH, getResources().getDisplayMetrics().heightPixels));
        }
        dlg.show();
    }

    // ==================================================================
    // 错误诊断（菜单 → 控制台 → 错误诊断）
    // ==================================================================

    /**
     * 赞赏作者：微信赞赏码 + 支付宝收款码，两张图纵向排列。
     *
     * <p>纯属自愿，不构成任何服务承诺。magpie 本体由 yetone 开发，
     * 本项目只是非官方 Android 移植。
     */
    private void showDonate() {
        LinearLayout box = ui.column();
        int pad = ui.dp(18);
        box.setPadding(pad, ui.dp(6), pad, ui.dp(10));

        TextView tip = ui.text("如果这个移植对你有用，可以请我喝杯咖啡。\n"
                        + "赞赏纯属自愿，不构成任何服务承诺；magpie 本体由 yetone 开发，"
                        + "本项目只是非官方 Android 移植。",
                12, M3.ON_SURFACE_VARIANT, false);
        tip.setLineSpacing(ui.dp(2), 1f);
        tip.setLayoutParams(ui.matchWrap(8));
        box.addView(tip);

        // 支付宝一键跳转：收款码的二维码内容就是一个 https 链接，
        // 点按钮直接拉起支付宝到付款页，不用扫码
        TextView alipayBtn = ui.pill("用支付宝赞赏（不用扫码）",
                M3.PRIMARY_CONTAINER, M3.ON_PRIMARY_CONTAINER);
        alipayBtn.setPadding(ui.dp(18), ui.dp(11), ui.dp(18), ui.dp(11));
        alipayBtn.setLayoutParams(ui.matchWrap(10));
        alipayBtn.setOnClickListener(v -> openAlipayDonate());
        box.addView(alipayBtn);

        // 微信赞赏码
        box.addView(ui.text("微信", 13, M3.ON_SURFACE, true));
        android.widget.ImageView wx = new android.widget.ImageView(this);
        wx.setImageResource(R.drawable.donate_wechat);
        wx.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        wx.setAdjustViewBounds(true);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(260));
        wlp.topMargin = ui.dp(6);
        wlp.bottomMargin = ui.dp(14);
        box.addView(wx, wlp);
        wx.setOnClickListener(v -> zoomDonate(R.drawable.donate_wechat, "微信赞赏码"));

        // 支付宝收款码
        box.addView(ui.text("支付宝", 13, M3.ON_SURFACE, true));
        android.widget.ImageView ali = new android.widget.ImageView(this);
        ali.setImageResource(R.drawable.donate_alipay);
        ali.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        ali.setAdjustViewBounds(true);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(260));
        alp.topMargin = ui.dp(6);
        box.addView(ali, alp);
        ali.setOnClickListener(v -> zoomDonate(R.drawable.donate_alipay, "支付宝收款码"));

        TextView hint = ui.text("点图片可放大，长按保存或直接扫码", 11,
                M3.ON_SURFACE_VARIANT, false);
        hint.setLayoutParams(ui.matchWrap(8));
        box.addView(hint);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(box);

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("赞赏作者")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /** 支付宝收款码解出的 URL：点开直接跳支付宝付款页。 */
    private static final String ALIPAY_DONATE_URL = "https://qr.alipay.com/fkx14569btoofplf4ketx74";

    /** 一键跳支付宝赞赏：ACTION_VIEW 打开收款链接；没装支付宝则提示。 */
    private void openAlipayDonate() {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(ALIPAY_DONATE_URL));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            // 没装支付宝/浏览器：退回复制链接
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("magpie", ALIPAY_DONATE_URL));
            }
            toast("打不开支付宝，链接已复制：" + ALIPAY_DONATE_URL);
        }
    }

    /** 点赞赏码放大看，方便对方扫码。 */
    private void zoomDonate(int resId, String title) {
        android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setImageResource(resId);
        iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        iv.setAdjustViewBounds(true);
        iv.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(iv)
                .setPositiveButton("关闭", null)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /**
     * 先弹确认（耗时 + 隐私脱敏说明），确认后带百分比进度条收集，
     * 完成后弹三选项（取消 / 保存本地 / 发送至作者邮箱）。
     */
    /**
     * AI 排查端口：用法弹窗。
     *
     * <p>为什么做成弹窗而不是直接开端口：端口的 key 用户不知道的话
     * 外部也连不上，所以第一步永远是把「地址 + key」展示/复制给用户；
     * 顺手把用法写给不会用的人 —— 或者整条地址丢给 AI，让 AI 自己连。
     */
    private void showDiagPort() {
        DiagServer.ensure(this); // 没起就先起（内核活着的话）
        int port = DiagServer.runningPort();
        String key = Prefs.webKey(this);
        String host = Prefs.lan(this) ? lanIp() : "127.0.0.1";
        String base = port > 0
                ? "http://" + host + ":" + port
                : "http://127.0.0.1:" + DiagServer.PORT;
        String addr = base + "/pack?key=" + key;

        LinearLayout box = ui.column();
        int pad = ui.dp(18);
        box.setPadding(pad, ui.dp(6), pad, ui.dp(4));

        TextView t1 = ui.text("这是给 AI 软件看的现场端口：手机上的 AI 助手"
                        + "（或电脑上的 AI）连上来，就能自己读 magpie 的日志、"
                        + "崩溃记录、插件状态，不用你截图描述。",
                13, M3.ON_SURFACE, false);
        t1.setLineSpacing(ui.dp(2), 1f);
        t1.setLayoutParams(ui.matchWrap(8));
        box.addView(t1);

        TextView t2 = ui.text("会用的（AI 软件支持自定义地址）：", 13,
                M3.ON_SURFACE, true);
        t2.setPadding(0, ui.dp(10), 0, ui.dp(2));
        box.addView(t2);

        TextView steps = ui.text("1. 在 AI 软件里让它「访问下面这个地址」\n"
                        + "2. 把地址发给它，AI 自己 curl 读取\n"
                        + "3. 然后 AI 会直接告诉你 magpie 哪里出了问题",
                12.5f, M3.ON_SURFACE_VARIANT, false);
        steps.setLineSpacing(ui.dp(2), 1f);
        steps.setLayoutParams(ui.matchWrap(8));
        box.addView(steps);

        TextView t3 = ui.text("不会用的（最简单）：", 13, M3.ON_SURFACE, true);
        t3.setPadding(0, ui.dp(10), 0, ui.dp(2));
        box.addView(t3);

        TextView t4 = ui.text("点下面的「复制地址」，把整条粘给 AI 软件对话里，"
                        + "加一句「帮我排查 magpie 的问题」就行。剩下的 AI 自己来。",
                12.5f, M3.ON_SURFACE_VARIANT, false);
        t4.setLineSpacing(ui.dp(2), 1f);
        t4.setLayoutParams(ui.matchWrap(10));
        box.addView(t4);

        // 地址卡片
        TextView addrBox = new TextView(this);
        addrBox.setText(addr);
        addrBox.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.spPx(11));
        addrBox.setTypeface(android.graphics.Typeface.MONOSPACE);
        addrBox.setTextColor(ui.col(M3.ON_SURFACE));
        GradientDrawable ab = ui.round(ui.col(M3.SURFACE_CONTAINER_HIGHEST), 12);
        addrBox.setBackground(ab);
        addrBox.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        addrBox.setTextIsSelectable(true);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.setMargins(0, ui.dp(10), 0, 0);
        box.addView(addrBox, alp);

        // 局域网提示
        if (Prefs.lan(this)) {
            TextView lan = ui.text("已开放局域网：同一 Wi-Fi 下的设备都能连这个端口"
                            + "（地址里的 key 就是密码，别发到公开群）。",
                    11.5f, M3.ON_SURFACE_VARIANT, false);
            lan.setPadding(0, ui.dp(8), 0, 0);
            box.addView(lan);
        }

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("AI 排查端口")
                .setView(box)
                .setPositiveButton("复制地址", (d, w) -> {
                    ClipboardManager cm =
                            (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("magpie", addr));
                    }
                    toast("已复制，粘给 AI 软件就能开始排查");
                })
                .setNeutralButton("AI排查复制", (d, w) -> {
                    // 一段现成的排查话术 + 排查链接：粘给 AI 后它自己知道该干嘛
                    String text = "我是 magpie（AI 网关）Android 版的用户，手机上开了一个诊断端口。"
                            + "请访问下面这个地址读取现场信息（日志、崩溃记录、插件状态），"
                            + "然后直接告诉我 magpie 有什么问题、怎么解决：\n" + addr;
                    ClipboardManager cm =
                            (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("magpie", text));
                    }
                    toast("已复制排查文案，直接粘给 AI 即可");
                })
                .setNegativeButton("关闭", null)
                .setCancelable(true)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /** 局域网里本机的 IPv4（开「允许局域网访问」时弹窗地址用它）。 */
    private String lanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.util.Enumeration<java.net.InetAddress> addrs =
                        nis.nextElement().getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    private void confirmAndDiagnose() {
        android.widget.ScrollView sc = new android.widget.ScrollView(this);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(18), ui.dp(4), ui.dp(18), ui.dp(6));
        sc.addView(box);

        box.addView(ui.banner(R.drawable.ic_stethoscope,
                "将收集一份完整的现场信息，用于定位问题。"));

        // 收集项：图标 + 文字，一行一条
        String[][] items = {
                {"ic_file_text", "网关日志、崩溃记录、进程与资源占用"},
                {"ic_package", "插件清单与每个插件的加载错误"},
                {"ic_database", "供应商/额度/路由组配置（不含密钥）"},
                {"ic_activity", "系统口径流量、VPN 状态、外部连接"},
                {"ic_folder", "数据目录结构与各文件大小"},
        };
        LinearLayout list = ui.settingCard();
        LinearLayout.LayoutParams llp = ui.matchWrap(10);
        list.setLayoutParams(llp);
        for (int i = 0; i < items.length; i++) {
            int res = getResources().getIdentifier(items[i][0], "drawable", getPackageName());
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(7), 0, ui.dp(7));
            if (res != 0) {
                row.addView(ui.icon(res, M3.ON_SURFACE_VARIANT, 16));
            }
            TextView t = ui.text(items[i][1], 12.5f, M3.ON_SURFACE, false);
            t.setLineSpacing(ui.dp(1), 1f);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = ui.dp(10);
            row.addView(t, tlp);
            list.addView(row);
            if (i < items.length - 1) {
                list.addView(ui.thinDivider());
            }
        }
        box.addView(list);

        TextView note = ui.text("诊断可能耗时较久（几十秒）。包里的密钥、Token、"
                        + "密码、账号都会自动脱敏或打码，但其余信息仍是你的真实环境数据。",
                11, M3.ON_SURFACE_VARIANT, false);
        note.setLineSpacing(ui.dp(2), 1f);
        note.setLayoutParams(ui.matchWrap(4));
        box.addView(note);

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("错误诊断")
                .setView(sc)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始诊断", (d, w) -> runDiagnose())
                .setCancelable(true)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /** 带百分比进度条的诊断流程。 */
    private void runDiagnose() {
        // 自建对话框：标题 + 百分比大字 + 进度条 + 当前步骤
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("正在诊断…")
                .setNegativeButton("取消", null)
                .setCancelable(false)
                .create();

        LinearLayout box = ui.column();
        int pad = ui.dp(20);
        box.setPadding(pad, ui.dp(8), pad, ui.dp(4));

        final TextView pct = ui.text("0%", 30, M3.PRIMARY, true);
        box.addView(pct);

        final ProgressBar pb = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setProgress(0);
        pb.setProgressTintList(android.content.res.ColorStateList.valueOf(
                ui.col(M3.PRIMARY)));
        pb.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(
                ui.col(M3.SURFACE_CONTAINER_HIGHEST)));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(8));
        plp.topMargin = ui.dp(8);
        box.addView(pb, plp);

        final TextView step = ui.text("准备中…", 12, M3.ON_SURFACE_VARIANT, false);
        step.setLayoutParams(ui.matchWrap(10));
        box.addView(step);

        dlg.setView(box);
        styleDialog(dlg);
        dlg.show();

        // 取消标志：用户点取消就不再往下走
        final boolean[] canceled = {false};
        dlg.setOnDismissListener(d -> canceled[0] = true);

        bg(() -> {
            try {
                final DiagnosticsPack.DiagResult r = DiagnosticsPack.export(this,
                        (percent, what) -> post(() -> {
                            if (canceled[0]) {
                                return;
                            }
                            pct.setText(percent + "%");
                            pb.setProgress(percent);
                            step.setText(what);
                        }));
                post(() -> {
                    if (canceled[0]) {
                        return;
                    }
                    dlg.dismiss();
                    showDiagDoneDialog(r);
                });
            } catch (Exception e) {
                final String why = e.getMessage() == null ? e.toString() : e.getMessage();
                post(() -> {
                    if (canceled[0]) {
                        return;
                    }
                    dlg.dismiss();
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("诊断失败")
                            .setMessage(why)
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        });
    }

    /**
     * 诊断包收集完后的三个选项。
     *
     * <p>保存本地：文件已在 Download（或应用目录），toast 提示位置。
     * 发送至作者邮箱：先确保文件已保存，再拉起系统邮箱
     * （ACTION_SENDTO mailto:，带主题不带附件——附件走邮箱 App 自带
     * 的添加流程；作者邮箱同时复制到剪贴板，用户粘一下就能发）。
     */
    private void showDiagDoneDialog(final DiagnosticsPack.DiagResult r) {
        final java.io.File f = r.file;
        // 完整路径直接显示（爸爸 2026-11-23 要求）：私有目录时用户能照着找
        String msg = f.getName() + "\n大小 " + NativeData.bytes(f.length())
                + "\n位置：" + r.location
                + "\n完整路径：\n" + r.absolutePath
                + "\n\n保存到本地，或发送给作者排查。";
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("诊断包已生成")
                .setMessage(msg)
                .setPositiveButton("发送至作者邮箱",
                        (d, w) -> sendDiagByEmail(f))
                .setNeutralButton("保存本地",
                        (d, w) -> toast("已保存：" + r.location))
                .setNegativeButton("取消", null)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /**
     * 拉起系统邮箱：ACTION_SEND 直接带 zip 附件（FileProvider 授权），
     * 用户不用再手动添加。作者邮箱同时进剪贴板兜底。
     */
    private void sendDiagByEmail(final java.io.File f) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("magpie",
                    DiagnosticsPack.AUTHOR_EMAIL));
        }
        try {
            String ver = "?";
            try {
                ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception ignored) {
            }
            android.net.Uri stream = ApkFileProvider.shareUri(this, f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_EMAIL, new String[]{DiagnosticsPack.AUTHOR_EMAIL});
            i.putExtra(Intent.EXTRA_SUBJECT, "Magpie for Android " + ver + " 诊断反馈");
            i.putExtra(Intent.EXTRA_TEXT, "问题描述：\n\n\n（附件为错误诊断包，"
                    + "含日志/插件状态/流量归属等现场信息，密钥已脱敏）");
            i.putExtra(Intent.EXTRA_STREAM, stream);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "发送诊断包"));
        } catch (Exception e) {
            // 没有 zip 分享能力的邮箱：退化成 mailto 纯文字，附件手动
            try {
                String ver = "?";
                try {
                    ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
                } catch (Exception ignored) {
                }
                Uri uri = Uri.parse("mailto:" + DiagnosticsPack.AUTHOR_EMAIL
                        + "?subject=" + java.net.URLEncoder.encode(
                                "Magpie for Android " + ver + " 诊断反馈", "UTF-8")
                        + "&body=" + java.net.URLEncoder.encode(
                                "问题描述：\n\n诊断包位置：" + f.getAbsolutePath(), "UTF-8"));
                startActivity(new Intent(Intent.ACTION_SENDTO, uri));
            } catch (Exception ignored) {
            }
            toast("邮箱不支持带附件，作者邮箱已复制：" + DiagnosticsPack.AUTHOR_EMAIL
                    + "\n诊断包位置：" + f.getAbsolutePath());
        }
    }

    private void ignoreBattery() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                toast("系统没有这个设置页");
            }
        }
    }

    private void showAbout() {
        String ver = "?";
        int code = 0;
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            ver = pi.versionName == null ? "?" : pi.versionName;
            code = pi.versionCode;
        } catch (Exception ignored) {
        }

        LinearLayout box = ui.column();
        int pad = ui.dp(20);
        box.setPadding(pad, ui.dp(4), pad, 0);

        TextView verView = ui.mono("Magpie for Android " + ver
                + " (code " + code + ")", 12, M3.ON_SURFACE_VARIANT);
        verView.setLayoutParams(ui.matchWrap(2));
        box.addView(verView);

        // ---- 核心：magpie 官方项目（可点）----
        box.addView(linkRow("magpie 官方项目", "github.com/yetone/magpie",
                "https://github.com/yetone/magpie"));

        // ---- 外壳：这个壳自己的仓库（用户要的那条）----
        box.addView(linkRow("本外壳源码", "github.com/yqing004-boop/magpie-android",
                "https://github.com/yqing004-boop/magpie-android"));

        // ---- 作者（酷安，可点）----
        box.addView(linkRow("APK 移植制作者", "酷安 @图图没耳朵",
                "https://www.coolapk.com/u/1642567"));

        // ---- 交流群（QQ 群，可点加入）----
        box.addView(linkRow("交流群", "QQ 群：magpie手机移植版（1053848850）",
                DiagnosticsPack.QQ_GROUP_URL));

        TextView lic = ui.text("magpie 核心：Copyright © 2026 yetone · MIT License",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        lic.setLayoutParams(ui.matchWrap(14));
        box.addView(lic);

        TextView note = ui.text("非官方移植，与 yetone 无关。\n"
                        + "四页界面由外壳直接调本机 magpie 的 HTTP 接口绘制；"
                        + "插件安装、隐私脱敏、同步备份等深度功能在「⋮ → 打开控制后台」的网页里。\n"
                        + "所有数据都来自本机 127.0.0.1，不出手机。",
                11.5f, M3.ON_SURFACE_VARIANT, false);
        note.setLayoutParams(ui.matchWrap(8));
        note.setLineSpacing(ui.dp(2), 1f);
        box.addView(note);

        ScrollView sc = new ScrollView(this);
        sc.addView(box);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("关于")
                .setView(sc)
                .setPositiveButton("知道了", null)
                .create();
        styleDialog(dlg);
        dlg.show();
    }

    /** 关于里的一行：左边标签，下面一行可点的地址。 */
    private View linkRow(String label, String shown, final String url) {
        LinearLayout row = ui.column();
        row.setLayoutParams(ui.matchWrap(10));

        TextView l = ui.text(label, 12, M3.ON_SURFACE_VARIANT, false);
        row.addView(l);

        TextView a = ui.text(shown, 13.5f, M3.PRIMARY, true);
        a.setPadding(0, ui.dp(2), 0, 0);
        a.setBackgroundResource(selectableItemBackground());
        a.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception e) {
                // 没浏览器就退回复制，总不能点了没反应
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("magpie", url));
                }
                toast("已复制 " + url);
            }
        });
        row.addView(a);
        return row;
    }

    // ------------------------------------------------------------------
    // 外观
    // ------------------------------------------------------------------

    /**
     * 真沉浸：状态栏和底部导航条都透明，页面铺满整个屏幕。
     *
     * <p>关键是三个 flag 缺一不可：
     * <ul>
     *   <li>{@code LAYOUT_STABLE} —— 布局不随后续系统栏变化跳动</li>
     *   <li>{@code LAYOUT_FULLSCREEN} —— 内容铺到状态栏下面</li>
     *   <li>{@code LAYOUT_HIDE_NAVIGATION} —— <b>内容铺到导航条下面</b>；
     *       少了这一条，底部会留一条系统栏高度的空白，就是那条「白边」</li>
     * </ul>
     * 再配 {@code LIGHT_*} 让系统栏图标在浅色背景上变深。
     */
    private void setupImmersive() {
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+ 显式关掉导航条的对比度遮罩，不然系统会在
            // 透明导航条底下垫一层半透明的深色/白色，白边就是这么来的
            w.setNavigationBarContrastEnforced(false);
            w.setStatusBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // 手势导航条（小白条）模式下也让内容铺到它下面
            w.getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        int surface = ui.col(M3.SURFACE);
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        boolean light = !MainActivity.darkColor(surface);
        if (light && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (light && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(flags);
        // Android 11+ 还有一层「系统栏插件不出让空间」的开关，手势导航条下
        // 只靠 flag 有时仍会留缝；显式声明内容自己铺到系统栏后面。
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }

        // 顶部让出状态栏；底部**不让** —— 内容一路铺到屏幕最底边，
        // 导航条透明浮在上面，这才是沉浸。底栏自己会抬到导航条之上。
        int sb = barHeight("status_bar_height");
        navHeight = barHeight("navigation_bar_height");
        sNavHeight = navHeight;
        View content = ((ViewGroup) findViewById(android.R.id.content)).getChildAt(0);
        if (content != null) {
            content.setPadding(0, sb, 0, 0);
        }
    }

    private int barHeight(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : ui.dp(24);
    }

    private void excludeFromGestures(View v) {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        v.post(() -> {
            List<android.graphics.Rect> rects = new ArrayList<>(1);
            rects.add(new android.graphics.Rect(0, 0, v.getWidth(), v.getHeight()));
            v.setSystemGestureExclusionRects(rects);
        });
    }
}
