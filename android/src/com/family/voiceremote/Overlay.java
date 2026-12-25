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
 * 对话层：像小度那样在屏幕底部弹一个卡片。
 *
 * 三种状态：
 *   1) thinking —— 刚被唤醒 / 正在理解，主文案下方是跳动的省略号
 *   2) typing   —— 结果出来了，文字逐字浮现（像小度那样），比整段蹦出来显得快
 *   3) idle     —— 若干秒后自动收起
 *
 * 形象刻意和小度区分：小度是蓝色光球，我们是暖橙色圆标 +「团」字。
 */
final class Overlay {

    private static WindowManager wm;
    private static LinearLayout card;
    private static TextView avatar;
    private static TextView mainText;
    private static TextView subText;
    private static TextView dots;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    /**
     * 卡片可见 = 本轮对话还活着。
     *
     * 所以这里「不按定时器自动收起」：只有两种情况会收
     *   1) 本轮操作已经执行完  （由 exec 结束后调 hideNow）
     *   2) 本轮超时           （由 wakeTimeout 调 hideNow）
     * 收起后必须重新喊唤醒词才会进入下一轮 —— 这样「看到卡片 = 可以直接说话」
     * 才是一致的，不会再出现"卡片没了但还能接着说"的混乱。
     */
    private static final String[] FRAMES = {"·", "··", "···"};

    /** 卡片被收起时回调（用来结束本轮对话窗口）。 */
    static volatile Runnable onClosed;

    private static boolean thinking = false;
    private static int frame = 0;

    // 逐字浮现用的状态
    private static String fullText = "";
    private static int typed = 0;
    private static Runnable typeTask;

    private static final Runnable hideTask = new Runnable() {
        @Override
        public void run() {
            hideNow();
        }
    };

    /** 处理中的跳动省略号：一眼能看出「在办，不是没听到」。 */
    private static final Runnable dotTask = new Runnable() {
        @Override
        public void run() {
            if (!thinking || dots == null) return;
            frame = (frame + 1) % FRAMES.length;
            dots.setText(FRAMES[frame]);
            ui.postDelayed(this, 280);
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

    /** 结果播报：主文案逐字浮现，若干秒后自动收起。 */
    static void show(Context ctx, final String main, final String sub) {
        // 按字数估算播报时长（中文约 5 字/秒），再加 2 秒余量。
        // 之前固定 4.2 秒，长句（"你说的是哆啦A梦A，还是哆啦A梦B？"）播到一半卡片就没了。
        render(ctx, main, sub, false);
    }



    /**
     * 本轮结束，收起卡片（并且只有这里会让卡片消失）。
     * 收起后本轮对话即告结束，必须重新喊唤醒词。
     */
    static void hideNow() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean wasVisible = card != null && card.getVisibility() == View.VISIBLE;
                    thinking = false;
                    ui.removeCallbacks(dotTask);
                    ui.removeCallbacks(hideTask);
                    ui.removeCallbacks(typeTask);
                    if (card != null) card.setVisibility(View.GONE);
                    if (wasVisible) {
                        Runnable cb = onClosed;
                        if (cb != null) cb.run();
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    /**
     * 等播报说完再收卡片。
     * @param quietUntil 收音被屏蔽到的时刻（播报结束时间点）
     * @param maxMs      最多等多久，防止长句把卡片挂太久
     */
    static void hideAfterSpeech(final long quietUntil, final long maxMs) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    long left = quietUntil - System.currentTimeMillis();
                    if (left <= 0) left = 500;
                    ui.removeCallbacks(hideTask);
                    ui.postDelayed(hideTask, Math.min(maxMs, left + 400));
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 卡片当前是否可见 = 本轮对话是否还活着。 */
    static boolean isShowing() {
        try {
            return card != null && card.getVisibility() == View.VISIBLE;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 唤醒即弹：主文案「我在」+ 跳动省略号，表示正在听 / 正在办。
     * 不等云端结果，先把「听到了」这件事告诉老人。
     */
    static void wake(Context ctx) {
        render(ctx, "我在", "正在听", true);
    }

    /**
     * 处理中只更新副文案（例如「正在理解…」），主文案保持「我在」不动。
     * 之前这里传「好的」，会让弹层从「我在」跳成「好的」，看着像闪了一下。
     */
    static void thinking(Context ctx, final String sub) {
        render(ctx, null, sub, true);
    }

    private static void render(final Context ctx, final String main, final String sub,
                               final boolean pending) {
        if (!canDraw(ctx)) return;
        final Context app = ctx.getApplicationContext();
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    build(app);
                    if (mainText == null) return;

                    boolean hasSub = sub != null && !sub.isEmpty();
                    subText.setText(hasSub ? sub : "");
                    subText.setVisibility(hasSub ? View.VISIBLE : View.GONE);

                    thinking = pending;
                    ui.removeCallbacks(dotTask);
                    ui.removeCallbacks(typeTask);

                    if (pending) {
                        // 处理中：main 为 null 时保留已有主文案（通常是「我在」）
                        fullText = "";
                        if (main != null) mainText.setText(main);
                        frame = 0;
                        dots.setText(FRAMES[0]);
                        dots.setVisibility(View.VISIBLE);
                        ui.postDelayed(dotTask, 280);
                    } else {
                        // 出结果：逐字浮现，读完自己停
                        if (dots != null) dots.setVisibility(View.GONE);
                        startType(main == null ? "" : main);
                    }

                    if (card.getVisibility() != View.VISIBLE) {
                        card.setVisibility(View.VISIBLE);
                        playIn();
                    }
                    // 不再自动收起：卡片可见就代表本轮对话还活着，
                    // 由 exec 执行完或超时后显式调用 hideNow()。
                    ui.removeCallbacks(hideTask);
                } catch (Exception ignored) {
                    // 权限被撤、系统限制等情况静默失败
                }
            }
        });
    }

    /** 逐字浮现：每 ~26ms 出两个字，长句也不会拖太久。 */
    private static void startType(String text) {
        fullText = text;
        typed = 0;
        if (mainText != null) mainText.setText("");
        if (text.isEmpty()) return;
        typeTask = new Runnable() {
            @Override
            public void run() {
                if (mainText == null) return;
                typed = Math.min(fullText.length(), typed + 2);
                mainText.setText(fullText.substring(0, typed));
                if (typed < fullText.length()) {
                    ui.postDelayed(this, 26);
                }
            }
        };
        ui.postDelayed(typeTask, 30);
    }

    /** 只把卡片收起来（唤醒超时、说「没事了」时用）。 */
    static void dismiss() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    thinking = false;
                    ui.removeCallbacks(dotTask);
                    ui.removeCallbacks(hideTask);
                    ui.removeCallbacks(typeTask);
                    if (card != null) card.setVisibility(View.GONE);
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
        card.setPadding((int) (18 * d), (int) (14 * d), (int) (24 * d), (int) (14 * d));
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

        LinearLayout line = new LinearLayout(app);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);

        mainText = new TextView(app);
        mainText.setTextColor(Color.WHITE);
        mainText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        line.addView(mainText);

        dots = new TextView(app);
        dots.setText(FRAMES[0]);
        dots.setTextColor(0xFFB0BEC5);
        dots.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        dots.setVisibility(View.GONE);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.leftMargin = (int) (4 * d);
        line.addView(dots, dlp);

        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = (int) (3 * d);
        col.addView(line, mlp);

        subText = new TextView(app);
        subText.setTextColor(0xFFAEB6BF);
        subText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = (int) (5 * d);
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
        set.setDuration(170);
        card.startAnimation(set);
    }
}
