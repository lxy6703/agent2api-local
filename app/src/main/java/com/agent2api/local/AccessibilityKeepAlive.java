package com.agent2api.local;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍防冻结通道：**故意什么都不做**。
 *
 * <p>只为拿一个「正在辅助用户」的身份，让系统把本 App 的进程优先级抬高、后台清理更宽松。
 * 不读取屏幕内容、不监听按键、不收集任何信息（配置里 {@code canRetrieveWindowContent="false"}）。
 */
public final class AccessibilityKeepAlive extends AccessibilityService {

    private static volatile boolean connected = false;
    /** 弱引用，避免静态持有 Service 实例造成泄漏。 */
    private static volatile java.lang.ref.WeakReference<AccessibilityKeepAlive> inst =
            new java.lang.ref.WeakReference<>(null);

    static boolean isConnected() {
        return connected;
    }

    /** 已连接就让服务自我注销（API 24+），不需要用户手动去系统设置关。 */
    static void disableSelfIfConnected() {
        AccessibilityKeepAlive s = inst.get();
        if (s != null) {
            try {
                s.disableSelf();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        inst = new java.lang.ref.WeakReference<>(this);
    }

    /** 故意什么都不做：我们只要「绑定」这个身份，不读任何事件内容。 */
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        connected = false;
        inst = new java.lang.ref.WeakReference<>(null);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        connected = false;
        inst = new java.lang.ref.WeakReference<>(null);
        super.onDestroy();
    }
}
