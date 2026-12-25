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
import android.view.animation.AlphaAnimation;
import android.view.animation.AnimationSet;
import android.view.animation.TranslateAnimation;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 对话层：像小度那样在屏幕底部弹一个卡片，显示「听到了什么 / 正在做什么」。
 *
 * 形象刻意和小度区分：小度是蓝色光球，我们是暖橙色圆标 +「团」字。
 * 3.6 秒后自动淡出，不抢焦点、不挡操作。
 */
final class Overlay {

    private static WindowManager wm;
    private static LinearLayout card;
    private static TextView avatar;
    private static TextView mainText;
    private static TextView subText;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final long HIDE_MS = 3600;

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
                    build(app);
                    mainText.setText(main == null ? "" : main);
                    boolean hasSub = sub != null && !sub.isEmpty();
                    subText.setText(hasSub ? sub : "");
                    subText.setVisibility(hasSub ? View.VISIBLE : View.GONE);
                    if (card.getVisibility() != View.VISIBLE) {
                        card.setVisibility(View.VISIBLE);
                        playIn();
                    }
                    ui.removeCallbacks(hideTask);
                    ui.postDelayed(hideTask, HIDE_MS);
                } catch (Exception ignored) {
                    // 权限被撤、系统限制等情况静默失败
                }
            }
        });
    }

    /** 只把卡片收起来，不动内容（唤醒超时、说“没事了”时用）。 */
    static void dismiss() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (card != null && card.getVisibility() == View.VISIBLE) {
                        card.setVisibility(View.GONE);
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static void build(Context app) {
        if (card != null) return;
        if (wm == null) wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;
        float d = app.getResources().getDisplayMetrics().density;

        card = new LinearLayout(app);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding((int) (18 * d), (int) (14 * d), (int) (22 * d), (int) (14 * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21F2124);
        bg.setCornerRadius(30 * d);
        card.setBackground(bg);

        // 形象：暖橙色圆标 +「团」字，和小度的蓝色光球区分开
        avatar = new TextView(app);
        avatar.setText("团");
        avatar.setTextColor(Color.WHITE);
        avatar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        avatar.setGravity(Gravity.CENTER);
        GradientDrawable av = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFFFFC46B, 0xFFF78326});
        av.setShape(GradientDrawable.OVAL);
        avatar.setBackground(av);
        int avSize = (int) (46 * d);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(avSize, avSize);
        alp.rightMargin = (int) (14 * d);
        card.addView(avatar, alp);

        LinearLayout col = new LinearLayout(app);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView name = new TextView(app);
        name.setText("小团");
        name.setTextColor(0xFFFFC46B);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        col.addView(name);

        mainText = new TextView(app);
        mainText.setTextColor(Color.WHITE);
        mainText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = (int) (3 * d);
        col.addView(mainText, mlp);

        subText = new TextView(app);
        subText.setTextColor(0xFFAEB6BF);
        subText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = (int) (4 * d);
        col.addView(subText, slp);

        card.addView(col);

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
        lp.y = (int) (88 * d);
        wm.addView(card, lp);
    }

    private static void playIn() {
        AnimationSet set = new AnimationSet(true);
        set.addAnimation(new AlphaAnimation(0f, 1f));
        set.addAnimation(new TranslateAnimation(0, 0, 26, 0));
        set.setDuration(180);
        card.startAnimation(set);
    }
}
