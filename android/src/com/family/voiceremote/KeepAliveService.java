package com.family.voiceremote;

import android.content.SharedPreferences;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * 通知监听守护：系统绑定型服务，进程被杀后系统会自动重绑。
 *
 * 小度闺蜜机清理后台时，系统通常会弹一条「已清理」通知；这条通知进来时顺手检查
 * 语音服务是否还活着，不在就拉起来。它是 AlarmManager / JobScheduler 之外又一条复活路径。
 * 只关心「有通知进来」这个事件，不读、不上传任何通知内容。
 */
public class KeepAliveService extends NotificationListenerService {

    /**
     * 系统重新把通知监听服务绑上来的时刻 —— 这也是「进程刚被重建」的信号，
     * 顺手检查并拉起语音服务。系统清理后重绑时会走到这里。
     */
    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        VoiceService.log("通知守护已连接");
        check();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        check();
    }

    private void check() {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (!sp.getBoolean("enabled", true)) return;
            if (!sp.getBoolean("autostart", true)) return;
            if (VoiceService.alive()) return;
            VoiceService.log("通知守护：服务不在了，拉起来");
            VoiceService.kick(getApplicationContext());
        } catch (Throwable ignored) {
        }
    }
}
