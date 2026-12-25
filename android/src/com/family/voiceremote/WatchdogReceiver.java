package com.family.voiceremote;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;

/**
 * 看门狗：定时检查语音服务是否还活着，死了就拉起来。
 *
 * 为什么需要它：国产 ROM 的「一键清理」会把后台服务连同进程一起杀掉，
 * 而 START_STICKY 只在系统资源回收时有效，用户手动清理不一定触发重启。
 * AlarmManager 是系统级的，清后台清不掉它，所以用它当最后一道保险。
 *
 * 注意：不是「常驻」，是「被杀后自动复活」。真正防杀还得靠
 * 前台服务 + 电池白名单，这里只负责兜底。
 */
public class WatchdogReceiver extends BroadcastReceiver {

    private static final String ACTION = "com.family.voiceremote.WATCHDOG";
    private static final long INTERVAL_MS = 15 * 60 * 1000L;   // 15 分钟一次

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        // 用户主动关掉了语音控制，就别自作主张拉起来
        if (!sp.getBoolean("enabled", true)) return;
        if (!sp.getBoolean("autostart", true)) return;

        if (!VoiceService.RUNNING) {
            try {
                VoiceService.log("看门狗：服务不在了，拉起来");
                Intent svc = new Intent(context, VoiceService.class);
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc);
                else context.startService(svc);
            } catch (Throwable t) {
                VoiceService.log("看门狗拉起失败: " + t);
            }
        }
        // 重新排下一次
        schedule(context);
    }

    /** 排下一次巡检（幂等，重复调用只是覆盖同一个 PendingIntent）。 */
    public static void schedule(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(context, WatchdogReceiver.class);
            i.setAction(ACTION);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(context, 1001, i, flags);
            long at = SystemClock.elapsedRealtime() + INTERVAL_MS;
            // 用 setAndAllowWhileIdle：Doze 下也能醒，不需要精确闹钟权限
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Throwable ignored) {
        }
    }

    /** 取消巡检（用户关掉语音控制时调用）。 */
    public static void cancel(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(context, WatchdogReceiver.class);
            i.setAction(ACTION);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            am.cancel(PendingIntent.getBroadcast(context, 1001, i, flags));
        } catch (Throwable ignored) {
        }
    }
}
