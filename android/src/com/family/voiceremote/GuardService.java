package com.family.voiceremote;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.view.accessibility.AccessibilityEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * 无障碍守护：系统绑定的服务，用来在「一键清理」把语音服务杀掉之后把它拉回来。
 *
 * 为什么需要它：小度闺蜜机的「清理后台」会把进程连同 AlarmManager 闹钟一起清掉，
 * 单纯靠定时器醒不过来（实测清完 40 分钟没动静）。
 * 而无障碍服务是系统（AccessibilityManagerService）按设置里开启的开关去绑定的：
 * 进程被杀后系统会自动重新绑定服务，onServiceConnected 一回调，就顺手把语音服务拉起来。
 * 这是该类设备上不 root 也能做到「清理后自动恢复」的少数几条路之一。
 *
 * 另外它还负责「解锁到桌面」这个信号：
 *   - 动态监听 ACTION_USER_PRESENT（解锁）/ ACTION_SCREEN_ON（亮屏）→ 立刻拉起；
 *   - 窗口切换到桌面（Launcher）时立刻检查（不再等 20 秒限流）。
 * 这样即使没把本应用设成桌面，解锁到小度桌面那一刻也会把服务拉起来。
 *
 * 只监听窗口切换事件、不读屏幕内容（canRetrieveWindowContent=false），
 * 不做任何点击、不干扰老人正常使用；没开这个开关时整个 App 照常工作，只是少了这条复活路径。
 */
public class GuardService extends AccessibilityService {

    private static volatile long lastCheck = 0;
    private static volatile GuardService INSTANCE;

    /** 桌面（HOME）包名缓存：用来识别「解锁后回到桌面」这个事件。 */
    private static volatile Set<String> homePkgs;
    private static volatile long homePkgsAt = 0;

    private BroadcastReceiver unlockRx;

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
        registerUnlock();
        VoiceService.log("无障碍守护已连接");
        check("连接");
    }

    /**
     * 动态注册「解锁 / 亮屏」广播。
     * 这两个广播在 Android 8.0+ 不能静态注册（不在隐式广播豁免清单里），
     * 但无障碍服务被系统绑着、进程是活的，动态注册就能收到。
     */
    private void registerUnlock() {
        try {
            if (unlockRx != null) return;
            unlockRx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String a = intent == null ? null : intent.getAction();
                    VoiceService.log("守护收到 " + a);
                    lastCheck = 0;
                    check("解锁/亮屏");
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_USER_PRESENT);
            f.addAction(Intent.ACTION_SCREEN_ON);
            registerReceiver(unlockRx, f);
        } catch (Throwable ignored) {
        }
    }

    private void unregisterUnlock() {
        try {
            if (unlockRx != null) {
                unregisterReceiver(unlockRx);
                unlockRx = null;
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        long now = System.currentTimeMillis();
        // 桌面窗口出现 = 解锁完成 / 按了主页键：这是「解锁到桌面」最准的信号，立刻检查
        if (isHomePackage(event.getPackageName())) {
            if (now - lastCheck < 1000) return;
            lastCheck = now;
            check("回到桌面");
            return;
        }
        // 其它窗口切换很频繁，限流：最多 20 秒看一次
        if (now - lastCheck < 20000) return;
        lastCheck = now;
        check("窗口切换");
    }

    private boolean isHomePackage(CharSequence pkg) {
        if (pkg == null) return false;
        String p = pkg.toString();
        long now = System.currentTimeMillis();
        if (homePkgs == null || now - homePkgsAt > 60000) {
            try {
                Set<String> s = new HashSet<>();
                Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                for (ResolveInfo ri : getPackageManager().queryIntentActivities(i, 0)) {
                    if (ri != null && ri.activityInfo != null) s.add(ri.activityInfo.packageName);
                }
                homePkgs = s;
                homePkgsAt = now;
            } catch (Throwable ignored) {
            }
        }
        Set<String> s = homePkgs;
        return s != null && s.contains(p);
    }

    private void check(String why) {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (!sp.getBoolean("enabled", true)) return;
            if (!sp.getBoolean("autostart", true)) return;
            if (VoiceService.alive()) return;
            VoiceService.log("无障碍守护（" + why + "）：服务不在了，拉起来");
            VoiceService.kick(getApplicationContext(), "无障碍守护(" + why + ")");
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        INSTANCE = null;
        unregisterUnlock();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        unregisterUnlock();
        super.onDestroy();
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
