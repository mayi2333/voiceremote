package com.family.voiceremote;

import android.content.ComponentName;
import android.content.SharedPreferences;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * 通知监听守护：系统绑定型服务，进程被杀后系统会自动重绑。
 *
 * 实测这台设备上「清后台 / 重启后自动恢复」真正起作用的是这条（日志证据）：
 *     07:00:26  通知守护已连接
 *     07:00:26  通知守护：服务不在了，拉起来
 *     07:00:26  服务启动
 * 系统在重绑 NotificationListenerService 时会把我们的进程一起拉起来，
 * onListenerConnected 回调里检查语音服务，不在就把它 kick 起来。
 *
 * 只关心「有通知进来 / 监听连接」这些事件，不读、不上传任何通知内容。
 */
public class KeepAliveService extends NotificationListenerService {

    private static volatile long lastKickAt = 0;

    /**
     * 系统重新把通知监听服务绑上来的时刻 —— 这也是「进程刚被重建」的信号，
     * 顺手检查并拉起语音服务。系统清理后重绑时会走到这里。
     */
    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        VoiceService.log("通知守护已连接");
        check("重绑连接");
    }

    /**
     * 被系统解绑（比如被清理）：主动请求重绑。
     * Android 7.0+ 支持 requestRebind，这是文档里唯一允许在断开后调用的方法。
     */
    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        VoiceService.log("通知守护被断开，请求重绑");
        try {
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                requestRebind(new ComponentName(getPackageName(), KeepAliveService.class.getName()));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        check("来通知");
    }

    /** 节流：系统重绑/通知可能连续来，2 秒内只认真检查一次。 */
    private void check(String why) {
        try {
            long now = System.currentTimeMillis();
            if (now - lastKickAt < 2000) return;
            lastKickAt = now;
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (!sp.getBoolean("enabled", true)) return;
            if (!sp.getBoolean("autostart", true)) return;
            if (VoiceService.alive()) return;
            VoiceService.log("通知守护（" + why + "）：服务不在了，拉起来");
            VoiceService.kick(getApplicationContext(), "通知守护(" + why + ")");
        } catch (Throwable ignored) {
        }
    }
}
