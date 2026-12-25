package com.family.voiceremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 解锁接收器：这是本方案里最可靠的一条「醒来」路径。
 *
 * 原理：
 *   Android 8.0 起禁止在 Manifest 里静态注册隐式广播，但这条限制**只针对
 *   targetSdkVersion >= 26 的应用**（官方文档：Background Execution Limits）。
 *   本 APK 把 targetSdk 定在 25，于是 ACTION_USER_PRESENT（用户解锁完成）
 *   这个广播可以在 Manifest 里静态注册 —— 老人一把屏幕解锁，系统就会把
 *   我们的进程拉起来执行 onReceive，哪怕进程之前已经被清理掉了。
 *
 *   同理，targetSdk < 26 的应用在后台 startService 也不受 Android 8.0 的
 *   后台服务限制，所以这里可以直接 startService（服务自己会 startForeground）。
 *
 * 这条路径不依赖任何「常驻」：进程可以死，但只要设备被解锁，系统就会叫醒我们。
 */
public class UnlockReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String a = intent == null ? "" : String.valueOf(intent.getAction());
            SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
            if (!sp.getBoolean("enabled", true)) return;
            if (!sp.getBoolean("autostart", true)) return;

            VoiceService.log("解锁广播 " + a + "：检查语音服务");
            if (VoiceService.alive()) return;
            VoiceService.kick(context, "解锁广播");
            WatchdogReceiver.schedule(context);
            KeepJobService.schedule(context);
        } catch (Throwable ignored) {
        }
    }
}
