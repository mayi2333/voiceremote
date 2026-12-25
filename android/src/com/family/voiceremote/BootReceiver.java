package com.family.voiceremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 开机自启：手机/平板重启后自动把语音服务拉起来，不需要人手动点。
 * 前提是用户已经在 App 里开过「开机自启」（默认开）。
 *
 * 同时把三条复活路径都排上：AlarmManager 看门狗、JobScheduler 周期任务。
 * （无障碍守护由系统自己绑定，不用这里排。）
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(a)
                || "android.intent.action.QUICKBOOT_POWERON".equals(a)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(a)
                || "android.intent.action.HTC.QUICKBOOT_POWERON".equals(a)
                // 应用被强制停止后重新安装/更新也会发这个：顺带拉起，别让老人等
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a);
        if (!boot) return;
        // LOCKED_BOOT_COMPLETED 阶段读不了 SharedPreferences（direct boot），跳过等 BOOT_COMPLETED
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(a)) return;

        SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        // 只有用户在 App 里开着「语音控制」时才自启；关掉后重启也不再自己跑起来
        if (!sp.getBoolean("enabled", true)) return;
        if (!sp.getBoolean("autostart", true)) return;

        try {
            VoiceService.kick(context, "开机自启");
            WatchdogReceiver.schedule(context);
            KeepJobService.schedule(context);
        } catch (Throwable t) {
            VoiceService.log("开机自启失败: " + t);
        }
    }
}
