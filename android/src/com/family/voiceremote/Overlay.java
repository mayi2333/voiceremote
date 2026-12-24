package com.family.voiceremote;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 对话层：像小度那样在屏幕底部弹一个气泡，显示"听到了什么 / 正在做什么"。
 * 3 秒后自动消失，不抢焦点、不挡操作。
 */
final class Overlay {

    private static WindowManager wm;
    private static LinearLayout box;
    private static TextView mainText;
    private static TextView subText;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final long HIDE_MS = 3200;

    private static final Runnable hideTask = new Runnable() {
        @Override
        public void run() {
            dismiss();
        }
    };

    private Overlay() {
    }

    /** 没有悬浮窗权限时不弹（不崩溃、不影响主流程）。 */
    static boolean canDraw(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            return Settings.canDrawOverlays(ctx);
        } catch (Exception e) {
            return false;
        }
    }

    static void show(Context ctx, final String main, final String sub) {
        if (!canDraw(ctx)) return;
        final Context app = ctx.getApplicationContext();
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (wm == null) {
                        wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
                    }
                    if (wm == null) return;
                    float d = app.getResources().getDisplayMetrics().density;
                    if (box == null) {
                        box = new LinearLayout(app);
                        box.setOrientation(LinearLayout.VERTICAL);
                        box.setPadding((int) (22 * d), (int) (14 * d), (int) (22 * d), (int) (14 * d));
                        GradientDrawable bg = new GradientDrawable();
                        bg.setColor(0xE6202124);
                        bg.setCornerRadius(26 * d);
                        box.setBackground(bg);

                        mainText = new TextView(app);
                        mainText.setTextColor(Color.WHITE);
                        mainText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
                        box.addView(mainText);

                        subText = new TextView(app);
                        subText.setTextColor(0xFFB0BEC5);
                        subText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT);
                        slp.topMargin = (int) (6 * d);
                        box.addView(subText, slp);

                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                WindowManager.LayoutParams.WRAP_CONTENT,
                                WindowManager.LayoutParams.WRAP_CONTENT,
                                Build.VERSION.SDK_INT >= 26
                                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                        : WindowManager.LayoutParams.TYPE_PHONE,
                                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                                PixelFormat.TRANSLUCENT);
                        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                        lp.y = (int) (80 * d);
                        wm.addView(box, lp);
                    }
                    mainText.setText(main == null ? "" : main);
                    boolean hasSub = sub != null && !sub.isEmpty();
                    subText.setText(hasSub ? sub : "");
                    subText.setVisibility(hasSub ? View.VISIBLE : View.GONE);
                    box.setVisibility(View.VISIBLE);
                    ui.removeCallbacks(hideTask);
                    ui.postDelayed(hideTask, HIDE_MS);
                } catch (Exception ignored) {
                    // 权限被撤、系统限制等情况静默失败
                }
            }
        });
    }

    static void dismiss() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (box != null) box.setVisibility(View.GONE);
                } catch (Exception ignored) {
                }
            }
        });
    }
}
