package com.family.voiceremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 开机自启：手机/平板重启后自动把语音服务拉起来，不需要人手动点。
 * 前提是用户已经在 App 里开过“开机自启”（默认开）。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(a)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.HTC.QUICKBOOT_POWERON".equals(a)) {
            return;
        }
        SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        // 只有用户在 App 里开着「语音控制」时才自启；关掉后重启也不再自己跑起来
        if (!sp.getBoolean("enabled", true)) return;
        if (!sp.getBoolean("autostart", true)) return;

        try {
            Intent svc = new Intent(context, VoiceService.class);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc);
            else context.startService(svc);
            // 排上看门狗：万一开机这次没起来，15 分钟内会被再拉一次
            WatchdogReceiver.schedule(context);
        } catch (Throwable t) {
            VoiceService.log("开机自启失败: " + t);
        }
    }
}
