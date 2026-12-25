package com.family.voiceremote;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

/**
 * 亮屏中继：锁屏状态下被语音指令拉起，负责
 * 1) 点亮屏幕（turnScreenOn）
 * 2) 无视锁屏显示（showWhenLocked）并主动请求解除（无密码时直接进桌面）
 * 3) 需要时把影视 App 带到前台（cast 才有画面可落）
 * 然后立刻自己消失，不留界面。
 *
 * 小度能在锁屏下亮屏就是走的系统级这条路径；我们有悬浮窗权限，
 * 后台启动 Activity 是被系统放行的。
 */
public class RelayActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean done = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            getWindow().setBackgroundDrawable(new ColorDrawable(0));
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true);
                setTurnScreenOn(true);
            } else {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            }
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    km.requestDismissKeyguard(this, null);
                } else {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
                }
            }
        } catch (Throwable ignored) {
            // 各 ROM 实现差异大，失败就交给兜底 wakelock
        }

        boolean front = getIntent() != null && getIntent().getBooleanExtra("fongmi", false);
        if (front) {
            try {
                Intent i = getPackageManager().getLaunchIntentForPackage("com.fongmi.android.tv");
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                }
            } catch (Throwable ignored) {
            }
        }

        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                done = true;
                finish();
            }
        }, front ? 500 : 260);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (!done && !isFinishing()) finish();
    }
}
