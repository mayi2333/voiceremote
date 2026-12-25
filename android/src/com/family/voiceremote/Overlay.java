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
 *   3) 收起      —— 本轮结束
 *
 * 形象刻意和小度区分：小度是蓝色光球，我们是暖橙色圆标 +「团」字。
 *
 * 收起规则（v5.7 重做）：
 *   卡片可见 = 本轮对话还活着，所以「任何一次 show 都必须自带兜底收起时间」。
 *   之前 show() 不带计时器，靠调用方自己记着 hideAfterSpeech —— 只要有一条分支
 *   忘了（比如「没找到这个节目」「没事了」），卡片就会永远挂在屏幕上。
 *   现在：普通结果按字数估时自动收起；多轮反问（等老人回答）用 showHold 保持，
 *   由唤醒超时来收；所有路径最长 45 秒也会自动消失，绝不可能卡死。
 */
final class Overlay {

    private static WindowManager wm;
    private static LinearLayout card;
    private static TextView avatar;
    private static TextView mainText;
    private static TextView subText;
    private static TextView dots;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final String[] FRAMES = {"·", "··", "···"};

    /** 卡片被收起时回调（用来结束本轮对话窗口）。 */
    static volatile Runnable onClosed;

    private static boolean thinking = false;
    /** 当前这张卡片是不是「留着等老人接话」的（反问 / 只说唤醒词）。 */
    private static boolean holding = false;
    /** 播报预计结束时刻（由 VoiceService 在真正起播时写入）。 */
    private static volatile long speechUntil = 0;
    /**
     * 当前排着的「收起链」只允许有一条。
     *
     * 之前用「代次 + 多个定时器」，看似防串台，实际有两个坑：
     *   1) hideAfterSpeech 常常紧跟在 show() 后面调用，而 show 是 post 到 UI 线程的，
     *      代次还没 +1，任务一比对就误判成「过期」，卡片反而不收了；
     *   2) 多条链同时存在时，旧的会收掉新一轮的卡片。
     * 现在统一成一条链：每次 render / 重新排收起，先 cancel 旧的，再挂新的。
     * 谁最后动过卡片，就由谁决定它什么时候收。
     */
    private static Runnable hideChain;
    /**
     * 轮次编号：每弹一张新卡片 / 收一次卡片 +1。
     * 延时收起必须绑定轮次，否则「上一轮的收起到点」会把老人刚喊出来的新一轮收掉。
     */
    private static int round = 0;
    private static int frame = 0;

    // 逐字浮现用的状态
    private static String fullText = "";
    private static int typed = 0;
    private static Runnable typeTask;

    private static void cancelHideChain() {
        if (hideChain != null) {
            ui.removeCallbacks(hideChain);
            hideChain = null;
        }
    }

    /** 挂一条「到点就收」的链（先把旧的撤掉）。 */
    private static void scheduleHide(long delayMs) {
        scheduleHide(delayMs, round);
    }

    private static void scheduleHide(long delayMs, final int round0) {
        cancelHideChain();
        final Runnable fire = new Runnable() {
            @Override
            public void run() {
                hideChain = null;
                if (round0 != round) return;    // 这一轮已经过去了，别收新卡片
                hideNow();
            }
        };
        hideChain = fire;
        ui.postDelayed(fire, Math.max(200, delayMs));
    }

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

    /**
     * 结果播报：主文案逐字浮现，按字数估时后自动收起。
     * 任何调用方都不用再记着去收 —— 卡片自己会走，绝不会挂在屏幕上。
     */
    static void show(Context ctx, final String main, final String sub) {
        render(ctx, main, sub, false, estMs(main), false);
    }

    /** 指定兜底时长的普通结果卡片（例如「正在打开影视」要等端口，可能 7 秒）。 */
    static void showFor(Context ctx, final String main, final String sub, long ms) {
        render(ctx, main, sub, false, ms, false);
    }

    /**
     * 需要「卡片留着等老人接话」的场景（反问选哪个、只说唤醒词等指令）。
     * 不用估时收起，由 VoiceService 的唤醒超时来收；45 秒兜底，防任何意外卡死。
     */
    static void showHold(Context ctx, final String main, final String sub) {
        render(ctx, main, sub, false, 45000, true);
    }

    /** 播报真正起播时由 VoiceService 告知预计结束时刻，收卡片按它来算。 */
    static void noteSpeech(long until) {
        speechUntil = until;
    }

    /**
     * 播报结束后收卡片（执行完 / 报错 / 没找到 时调用）。
     * 正在「等老人接话」的卡片不收 —— 那是多轮对话，收了他就没法回答了。
     *
     * 播报是异步的（要先去网关取 mp3），调用时 quietUntil 可能还是 0，
     * 所以要等它被设上再按「播报结束 + 400ms」收，避免卡片先没了声音还在响。
     *
     * 只用在「说完就完事」的场景（执行完操作、说没事了）；
     * 老人可能还要接话的（反问、没找到、报错）一律用 showHold，由唤醒超时来收。
     */
    static void hideAfterSpeech(final long quietUntil, final long maxMs) {
        ui.post(new Runnable() {
            private final long asked = System.currentTimeMillis();
            /** 首次执行时绑定当时轮次（render 在同一 UI 队列里先跑，此处已是稳定状态）。 */
            private int myRound = -1;

            @Override
            public void run() {
                try {
                    if (myRound < 0) myRound = round;
                    if (myRound != round) return;              // 已经换了新一轮，作废
                    // 等老人接话的卡片：这里直接不管，但绝不能 cancelHideChain ——
                    // 那条链是 showHold 的 45 秒兜底，撤掉的话一旦唤醒超时也没触发，
                    // 卡片就永远挂着了（正是我们要修的 bug）。
                    if (holding) return;
                    long now = System.currentTimeMillis();
                    long cur = speechUntil;
                    long delay;
                    if (cur > now) {
                        delay = cur - now + 400;       // 正在播：播完再收
                    } else if (cur > 0) {
                        delay = 900;                   // 早就播完了：稍等就收
                    } else if (now - asked < 6000) {
                        // 播报还没起（mp3 还在路上）：250ms 后再看一次，最多等 6 秒
                        ui.postDelayed(this, 250);
                        return;
                    } else {
                        delay = 1200;                  // 一直没播（TTS 失败）：别一直挂着
                    }
                    if (delay > maxMs) delay = maxMs;
                    if (delay < 800) delay = 800;
                    scheduleHide(delay, myRound);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /**
     * 「本轮已结束」：立刻收卡片（并通知 VoiceService 清掉免唤醒窗口）。
     *
     * 与 hideNow 完全一致；保留单独的名字，让「唤醒超时」这类调用点读起来更清楚。
     */
    static void endRound() {
        hideNow();
    }

    /**
     * 收起卡片 = 本轮对话结束（这是用户定死的规则：
     * 「弹窗关闭后必须重新唤醒才进下一轮」）。
     *
     * 会通知 VoiceService 清窗口（onClosed 里还有一道「刚唤醒保护」）。
     */
    static void hideNow() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean wasVisible = card != null && card.getVisibility() == View.VISIBLE;
                    thinking = false;
                    holding = false;
                    round++;
                    cancelHideChain();
                    ui.removeCallbacks(dotTask);
                    ui.removeCallbacks(typeTask);
                    speechUntil = 0;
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

    /** 按字数估播报时长（中文约 5 字/秒），再加 2.4 秒余量，最短 4.2 秒。 */
    private static long estMs(String main) {
        int n = main == null ? 0 : main.length();
        long ms = 2600 + n * 240L;
        if (ms < 4200) ms = 4200;
        if (ms > 12000) ms = 12000;
        return ms;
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
        render(ctx, "我在", "正在听", true, 30000, false);
    }

    /**
     * 处理中只更新副文案（例如「正在理解…」），主文案保持「我在」不动。
     * 之前这里传「好的」，会让弹层从「我在」跳成「好的」，看着像闪了一下。
     */
    static void thinking(Context ctx, final String sub) {
        render(ctx, null, sub, true, 30000, false);
    }

    private static void render(final Context ctx, final String main, final String sub,
                               final boolean pending, final long autoHideMs, final boolean hold) {
        if (!canDraw(ctx)) return;
        final Context app = ctx.getApplicationContext();
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    build(app);
                    if (mainText == null) return;

                    // 新的一轮：轮次 +1，上一轮的延时收起自动作废
                    round++;
                    speechUntil = 0;           // 新一轮的播报还没开始
                    holding = hold;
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
                        // 出结果：逐字浮现
                        if (dots != null) dots.setVisibility(View.GONE);
                        startType(main == null ? "" : main);
                    }

                    if (card.getVisibility() != View.VISIBLE) {
                        card.setVisibility(View.VISIBLE);
                        playIn();
                    }
                    // 兜底收起：哪怕调用方忘了收，到点也会自己消失
                    if (autoHideMs > 0) scheduleHide(autoHideMs);
                    else cancelHideChain();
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
