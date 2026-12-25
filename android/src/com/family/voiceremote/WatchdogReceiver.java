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
 * 为什么要这么多层：
 *   1) 国产 ROM 的「一键清理」会把进程连同广播/闹钟一起清掉 —— 只靠 AlarmManager
 *      是不够的，清理时闹钟也一起没了。
 *   2) 所以还有两条路：
 *      - 服务活着时每 15 分钟自己重新排一次闹钟（把被清理掉的闹钟补回来）；
 *      - 服务被销毁时立刻排一次 3 秒后的复活（不等 15 分钟）。
 *   3) 判断「活着」不能只看 RUNNING 标志，要服务线程真的在跑、最近有音频进来
 *      （见 VoiceService.alive()）——否则会出现「标志为真、其实已经哑了」的假活。
 */
public class WatchdogReceiver extends BroadcastReceiver {

    private static final String ACTION = "com.family.voiceremote.WATCHDOG";
    // 1 分钟一次：服务被杀后要尽快复活（老人喊一嗓子就得有反应）。
    // Doze 下系统会把它限到 ~9 分钟一次，这是系统行为，可接受。
    private static final long INTERVAL_MS = 60 * 1000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        // 用户主动关掉了语音控制，就别自作主张拉起来
        if (!sp.getBoolean("enabled", true)) return;
        if (!sp.getBoolean("autostart", true)) return;

        if (!VoiceService.alive()) {
            try {
                VoiceService.log("看门狗：服务不在了，拉起来");
                VoiceService.kick(context, "看门狗");
            } catch (Throwable t) {
                VoiceService.log("看门狗拉起失败: " + t);
            }
        }
        // 重新排下一次
        schedule(context);
        // 顺手把 JobScheduler 周期任务补上（清理后它可能被系统取消）
        try {
            KeepJobService.schedule(context);
        } catch (Throwable ignored) {
        }
    }

    /** 排下一次巡检（幂等，重复调用只是覆盖同一个 PendingIntent）。 */
    public static void schedule(Context context) {
        scheduleAt(context, INTERVAL_MS);
    }

    /** 被清掉时用：几秒后立刻复活一次。 */
    public static void scheduleSoon(Context context, long delayMs) {
        scheduleAt(context, delayMs);
    }

    private static void scheduleAt(Context context, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(context, WatchdogReceiver.class);
            i.setAction(ACTION);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(context, 1001, i, flags);
            long at = SystemClock.elapsedRealtime() + delayMs;
            // 精确闹钟更可靠（Doze 下也能准时醒），Android 12+ 没给精确闹钟权限会抛异常，
            // 那就退回 setAndAllowWhileIdle —— 不精确但同样能醒。
            if (Build.VERSION.SDK_INT >= 23) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                } catch (Throwable t) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            }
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
