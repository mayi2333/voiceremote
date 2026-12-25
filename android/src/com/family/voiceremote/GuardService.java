package com.family.voiceremote;

import android.accessibilityservice.AccessibilityService;
import android.content.SharedPreferences;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍守护：系统绑定的服务，用来在「一键清理」把语音服务杀掉之后把它拉回来。
 *
 * 为什么需要它：小度闺蜜机的「清理后台」会把进程连同 AlarmManager 闹钟一起清掉，
 * 单纯靠定时器醒不过来（实测清完 40 分钟没动静）。
 * 而无障碍服务是系统（AccessibilityManagerService）按设置里开启的开关去绑定的：
 * 进程被杀后系统会自动重新绑定服务，onServiceConnected 一回调，就顺手把语音服务拉起来。
 * 这是该类设备上不 root 也能做到「清理后自动恢复」的少数几条路之一。
 *
 * 只监听窗口切换事件、不读屏幕内容（canRetrieveWindowContent=false），
 * 不做任何点击、不干扰老人正常使用；没开这个开关时整个 App 照常工作，只是少了这条复活路径。
 */
public class GuardService extends AccessibilityService {

    private static volatile long lastCheck = 0;
    private static volatile GuardService INSTANCE;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        lastCheck = 0;      // 重连后立刻允许第一次检查，不用等 20 秒
        try {
            // 配置的主副本在 res/xml/accessibility_service_config.xml（manifest 里 meta-data 引用）；
            // 这里再 set 一次是为了老 ROM 兜底 —— 有些机器只认运行时设置。
            android.accessibilityservice.AccessibilityServiceInfo info =
                    new android.accessibilityservice.AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.feedbackType =
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_GENERIC;
            // 默认 flags=0 即可：只监听窗口切换事件，不抓取屏幕内容
            info.notificationTimeout = 200;
            setServiceInfo(info);
        } catch (Throwable ignored) {
        }
        VoiceService.log("无障碍守护已连接");
        check("连接");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 窗口切换很频繁，限流：最多 20 秒看一次
        long now = System.currentTimeMillis();
        if (now - lastCheck < 20000) return;
        lastCheck = now;
        check("窗口切换");
    }

    private void check(String why) {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (!sp.getBoolean("enabled", true)) return;
            if (!sp.getBoolean("autostart", true)) return;
            if (VoiceService.alive()) return;
            VoiceService.log("无障碍守护（" + why + "）：服务不在了，拉起来");
            VoiceService.kick(getApplicationContext());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        INSTANCE = null;
        return super.onUnbind(intent);
    }

    /** 是否已被系统启用（读设置项，任何应用都可读）。 */
    static boolean enabled(android.content.Context ctx) {
        try {
            String s = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (s == null) return false;
            String me = ctx.getPackageName() + "/" + GuardService.class.getName();
            String me2 = ctx.getPackageName() + "/." + GuardService.class.getSimpleName();
            return s.contains(me) || s.contains(me2);
        } catch (Throwable t) {
            return false;
        }
    }
}
