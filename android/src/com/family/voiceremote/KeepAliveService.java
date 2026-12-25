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

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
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
