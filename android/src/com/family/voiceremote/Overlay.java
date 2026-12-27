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
 *   2) typing   —— 结果出来了，文字逐字浮现（像小度那样）
 *   3) 收起      —— 本轮结束
 *
 * 形象刻意和小度区分：小度是蓝色光球，我们是暖橙色圆标 +「团」字。
 *
 * v5.12 的两条改动：
 *   ① 字声同步：结果卡片的文字不再「先蹦出来干等声音」。先显示跳动省略号，
 *      等 VoiceService 真正起播时调 startSpeech() 才逐字浮现。
 *      以前文字比声音早 1~1.5 秒（要先去网关取 mp3），看着就是「字先出、声后到」。
 *   ② 统一时长：卡片何时收由 VoiceService 的 wakeTimeout 一个公式决定，
 *      这里只留一个安全兜底（防止意外卡死）。不再有「留着等老人回答」的长挂。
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
    /** 播报预计结束时刻（由 VoiceService 在真正起播时写入）。 */
    private static volatile long speechUntil = 0;
    /** 播报真正结束的时刻（MediaPlayer.onCompletion 时写入；0=还没结束）。 */
    private static volatile long speechEndedAt = 0;
    /** 播报结束之后多久收卡片。用户要求「从语音播报完毕开始算」，留一点尾巴让字看完。 */
    private static final long SPEECH_AFTER_MS = 1400;
    /** 当前排着的「收起链」只允许有一条：每次 render / 重新排收起，先 cancel 旧的再挂新的。 */
    private static Runnable hideChain;
    /** 轮次编号：每弹一张新卡片 / 收一次卡片 +1；延时收起必须绑定轮次，防误收新一轮。 */
    private static int round = 0;
    private static int frame = 0;

    // 逐字浮现用的状态
    private static String fullText = "";
    private static int typed = 0;
    private static Runnable typeTask;

    // 等语音起播再显示的文字（字声同步）
    private static String waitMain = "";
    private static boolean waitingSpeech = false;
    /** 等语音起播的兜底：2.5 秒还没起播（TTS 失败等），也把字显示出来，别让省略号转圈。 */
    private static final long REVEAL_FALLBACK_MS = 2500;

    private static void cancelHideChain() {
        if (hideChain != null) {
            ui.removeCallbacks(hideChain);
            hideChain = null;
        }
    }

    /** 挂一条「到点就收」的链（先把旧的撤掉）。 */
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
     * 结果卡片：文字等语音起播再逐字浮现（字声同步）。
     * 安全兜底 15 秒（真正何时收由 VoiceService 的 wakeTimeout 统一决定）。
     */
    static void show(Context ctx, final String main, final String sub) {
        render(ctx, main, sub, false, 15000, true);
    }

    /** 不等语音的卡片（「正在打开影视」这种没有播报的过渡提示）。 */
    static void showFor(Context ctx, final String main, final String sub, long ms) {
        render(ctx, main, sub, false, ms, false);
    }

    /** 播报真正起播时由 VoiceService 告知预计结束时刻。 */
    static void noteSpeech(long until) {
        speechUntil = until;
        speechEndedAt = 0;
    }

    /** MediaPlayer 真正播完时由 VoiceService 调用。 */
    static void noteSpeechEnded() {
        speechEndedAt = System.currentTimeMillis();
    }

    /**
     * 语音真正开始播了：把等着的那段文字逐字浮现出来。
     * 由 VoiceService 在 mp.start() / tts.speak() 那一刻调用（另有 2.5 秒兜底调用）。
     */
    static void startSpeech() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!waitingSpeech) return;
                    waitingSpeech = false;
                    ui.removeCallbacks(revealTask);
                    thinking = false;
                    ui.removeCallbacks(dotTask);
                    if (dots != null) dots.setVisibility(View.GONE);
                    startType(waitMain == null ? "" : waitMain);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 兜底：语音迟迟不起播时，也把文字显示出来。 */
    private static final Runnable revealTask = new Runnable() {
        @Override
        public void run() {
            try {
                if (!waitingSpeech) return;
                waitingSpeech = false;
                thinking = false;
                ui.removeCallbacks(dotTask);
                if (dots != null) dots.setVisibility(View.GONE);
                startType(waitMain == null ? "" : waitMain);
            } catch (Exception ignored) {
            }
        }
    };

    /**
     * 播完就收：等语音真正起播、按「播报结束 + 1.2 秒」收起卡片。
     *
     * 用在 wakeAt 已经清零（不再收音）的分支：说「没事了」、执行类动作做完。
     * 这些分支没有 wakeTimeout 兜底，所以必须由这里来收。
     * 语音还没起播（mp3 还在路上）时每 250ms 看一次，最多等 5 秒；
     * 一直没播（TTS 失败）就 1.2 秒后收，绝不挂死。
     */
    static void closeAfterSpeech() {
        closeAfterSpeech(SPEECH_TOTAL_MS);
    }

    /**
     * @param minTotalMs 卡片至少显示这么久（从调用时刻算起）。
     *                   统一用 SPEECH_TOTAL_MS = 5.5 秒，和 wakeTimeout 的窗口一致：
     *                   「我在 / 反问 / 没找到 / 执行结果」全都同一个时间消失。
     */
    static void closeAfterSpeech(final long minTotalMs) {
        ui.post(new Runnable() {
            /** 首次在 UI 线程执行时才绑定轮次：调用方多在非 UI 线程，
             *  那时 show() 的 render 还没跑，此刻的 round 是上一轮的。 */
            private int myRound = -1;
            /** 调用时刻：用来给「播报迟迟不起（TTS 失败）」兜底，不参与正常计时。 */
            private long asked = -1;
            /** 卡片已经挂着的总时长：只在完全没播报时用于保底显示。 */
            private int polls = 0;

            @Override
            public void run() {
                try {
                    if (myRound < 0) {
                        myRound = round;
                        asked = System.currentTimeMillis();
                    }
                    if (myRound != round) return;        // 已经换了一轮，作废
                    long now = System.currentTimeMillis();
                    // ① 播报已真正结束：从现在起再留 SPEECH_AFTER_MS 收卡片。
                    if (speechEndedAt > 0) {
                        long left = speechEndedAt + SPEECH_AFTER_MS - now;
                        if (left <= 0) { hideNow(); return; }
                        ui.postDelayed(this, Math.min(left, 200));
                        return;
                    }
                    // ② 播报进行中：等到预计结束时刻（MediaPlayer 播完会写 speechEndedAt；
                    //    万一 onCompletion 没回调，用 speechUntil 兜底）。
                    if (speechUntil > now) {
                        ui.postDelayed(this, Math.min(speechUntil - now + 50, 250));
                        return;
                    }
                    // ③ 预计该播完了但几个小时没回调（异常）：再等 2 秒就收
                    if (speechUntil > 0 && now >= speechUntil + 2000) {
                        hideNow();
                        return;
                    }
                    // ④ 还没起播（TTS 合成中）：等；最多等 8 秒，然后直接收（否则卡片挂死）
                    polls++;
                    if (pollShown(now, asked, polls)) {
                        hideNow();
                        return;
                    }
                    ui.postDelayed(this, 200);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 完全没播报（TTS 一直失败）时的保底：卡片挂着不超过 8 秒。 */
    private static final long NO_SPEECH_MAX_MS = 8000;

    private static boolean pollShown(long now, long asked, int polls) {
        return now - asked > NO_SPEECH_MAX_MS && speechUntil <= 0;
    }

    /** 播报结束后留的尾巴（与 VoiceService.SPEECH_GRACE_MS 一致）。 */
    private static final long SPEECH_TAIL_MS = 1200;
    /** 卡片统一存活时长（与 VoiceService.WAKE_WINDOW_MS 一致）。 */
    private static final long SPEECH_TOTAL_MS = 5500;

    /**
     * 「本轮已结束」：立刻收卡片（并通知 VoiceService 清掉免唤醒窗口）。
     */
    static void endRound() {
        hideNow();
    }

    /**
     * 收起卡片 = 本轮对话结束（用户定死的规则：弹窗关闭后必须重新唤醒才进下一轮）。
     */
    static void hideNow() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean wasVisible = card != null && card.getVisibility() == View.VISIBLE;
                    thinking = false;
                    waitingSpeech = false;
                    round++;
                    cancelHideChain();
                    ui.removeCallbacks(dotTask);
                    ui.removeCallbacks(typeTask);
                    ui.removeCallbacks(revealTask);
                    speechUntil = 0;
                    speechEndedAt = 0;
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
     */
    static void wake(Context ctx) {
        render(ctx, "我在", "正在听", true, 30000, false);
    }

    /**
     * 处理中只更新副文案（例如「正在理解…」），主文案保持「我在」不动。
     */
    static void thinking(Context ctx, final String sub) {
        render(ctx, null, sub, true, 30000, false);
    }

    /**
     * 执行动作期间（探端口 / 拉起影视 / 换台）的等待动画。
     *
     * 这段最长能有 2.5 秒（扫端口）+ 7 秒（等影视起来），屏幕上必须一直有东西在动，
     * 否则老人以为卡死了 —— 用户反馈的「感觉像卡了」就是这一段。
     * 用 12 秒的自动收起兜底：正常情况执行完会 closeAfterSpeech 立刻收，
     * 万一执行线程异常退出，也不会把卡片永远挂在那儿。
     */
    static void working(Context ctx, final String main, final String sub) {
        render(ctx, main == null || main.isEmpty() ? "稍等" : main, sub, true, 12000, false);
    }

    /**
     * @param waitSpeech true = 主文案先不显示，等语音起播（startSpeech）再逐字浮现
     */
    private static void render(final Context ctx, final String main, final String sub,
                               final boolean pending, final long autoHideMs,
                               final boolean waitSpeech) {
        if (!canDraw(ctx)) return;
        final Context app = ctx.getApplicationContext();
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    build(app);
                    if (mainText == null) return;

                    round++;                   // 新的一轮：上一轮的延时收起自动作废
                    speechUntil = 0;           // 新一轮的播报还没开始
                    boolean hasSub = sub != null && !sub.isEmpty();
                    subText.setText(hasSub ? sub : "");
                    subText.setVisibility(hasSub ? View.VISIBLE : View.GONE);

                    ui.removeCallbacks(dotTask);
                    ui.removeCallbacks(typeTask);

                    if (pending) {
                        // 处理中：main 为 null 时保留已有主文案（通常是「我在」）
                        thinking = true;
                        waitingSpeech = false;
                        fullText = "";
                        if (main != null) mainText.setText(main);
                        frame = 0;
                        dots.setText(FRAMES[0]);
                        dots.setVisibility(View.VISIBLE);
                        ui.postDelayed(dotTask, 280);
                    } else if (waitSpeech) {
                        // 结果已出但声音还没起：先显示省略号，等 startSpeech() 再出字
                        String m = main == null ? "" : main;
                        String cur = mainText.getText() == null ? "" : mainText.getText().toString();
                        if (m.equals(cur) && !cur.isEmpty()) {
                            // 文字和卡片上已经显示的一样（「我在」→「我在」）：
                            // 不用清空重打一遍，否则会闪一下
                            thinking = false;
                            waitingSpeech = false;
                            if (dots != null) dots.setVisibility(View.GONE);
                        } else {
                            thinking = true;
                            waitingSpeech = true;
                            waitMain = m;
                            mainText.setText("");
                            frame = 0;
                            dots.setText(FRAMES[0]);
                            dots.setVisibility(View.VISIBLE);
                            ui.postDelayed(dotTask, 280);
                            ui.removeCallbacks(revealTask);
                            ui.postDelayed(revealTask, REVEAL_FALLBACK_MS);
                        }
                    } else {
                        thinking = false;
                        waitingSpeech = false;
                        if (dots != null) dots.setVisibility(View.GONE);
                        startType(main == null ? "" : main);
                    }

                    if (card.getVisibility() != View.VISIBLE) {
                        card.setVisibility(View.VISIBLE);
                        playIn();
                    }
                    // 安全兜底：哪怕调用方忘了收，到点也会自己消失
                    if (autoHideMs > 0) scheduleHide(autoHideMs, round);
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
