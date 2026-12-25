package com.family.voiceremote;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 小团桌面：把「语音遥控」本身做成系统桌面（Launcher）。
 *
 * 为什么这么做：小度闺蜜机的「清理后台」会把进程连同闹钟、任务一起清掉，
 * 纯靠后台保活（闹钟 / JobScheduler / 无障碍 / 通知监听）只能提高概率，做不到 100%。
 * 但「解锁到桌面」这个动作是系统自己发起的 —— 只要这个桌面就是我们，
 * 系统每次解锁、开机、按主页键都会把本 Activity 拉到前台，
 * onResume 里顺手把语音服务拉起来，就得到「解锁到桌面后一定能唤醒」的确定性。
 *
 * 设为默认桌面的方法（二选一）：
 *   1) 系统设置 → 主屏幕应用 → 选「语音遥控」
 *   2) adb shell cmd package set-home-activity com.family.voiceremote/.HomeActivity
 * 想回小度原桌面：点本页的「小度桌面」按钮，或把默认桌面改回去。
 *
 * 不设为默认桌面时，本 Activity 也可以当普通页面打开，不影响原有功能。
 */
public class HomeActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat fmtTime = new SimpleDateFormat("HH:mm", Locale.CHINA);
    private final SimpleDateFormat fmtDate = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA);

    private TextView timeView;
    private TextView dateView;
    private TextView statusView;
    private SharedPreferences sp;

    private final Runnable tick = new Runnable() {
        private int n = 0;

        @Override
        public void run() {
            updateClock();
            updateStatus();
            // 桌面在前台时每 10 秒兜一次：服务若在桌面停留期间被清掉，立刻拉回来。
            // 这不是后台保活，而是「桌面本来就在前台」顺带做的检查，不依赖任何闹钟。
            if (++n >= 10) {
                n = 0;
                ensureService();
            }
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);
        try {
            getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } catch (Throwable ignored) {
        }
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 解锁 / 开机 / 按主页键回到这里 —— 系统一定会走到 onResume。
        // 服务不在就立刻拉起：这是「解锁到桌面后 100% 能唤醒」的关键一步。
        ensureService();
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }

    /** 桌面不响应返回键：老人误按返回不该退出桌面。 */
    @Override
    public void onBackPressed() {
        // 留在桌面
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true;
        return super.onKeyDown(keyCode, event);
    }

    private void ensureService() {
        try {
            if (!sp.getBoolean("enabled", true)) return;
            if (!sp.getBoolean("autostart", true)) return;
            if (VoiceService.alive()) return;
            VoiceService.log("小团桌面：服务不在，自动拉起");
            VoiceService.kick(this);
            WatchdogReceiver.schedule(this);
            KeepJobService.schedule(this);
        } catch (Throwable ignored) {
        }
    }

    private void updateClock() {
        try {
            Date now = new Date();
            if (timeView != null) timeView.setText(fmtTime.format(now));
            if (dateView != null) dateView.setText(fmtDate.format(now));
        } catch (Throwable ignored) {
        }
    }

    private void updateStatus() {
        try {
            if (statusView == null) return;
            if (VoiceService.alive()) {
                if (VoiceService.KWS_OK) {
                    statusView.setText("● 小团在听");
                    statusView.setTextColor(0xFF7CE38B);
                } else {
                    statusView.setText("● 小团准备中…");
                    statusView.setTextColor(0xFFFFC857);
                }
            } else {
                statusView.setText("● 正在叫醒小团…");
                statusView.setTextColor(0xFFFFC857);
            }
        } catch (Throwable ignored) {
        }
    }

    private View buildUi() {
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (36 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0F1216);
        root.setPadding(pad, pad, pad, pad);

        // 顶部：左边时间日期，右边状态
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        timeView = new TextView(this);
        timeView.setTextColor(0xFFFFFFFF);
        timeView.setTextSize(64);
        timeView.setIncludeFontPadding(false);
        dateView = new TextView(this);
        dateView.setTextColor(0xFF9AA4B2);
        dateView.setTextSize(20);
        left.addView(timeView);
        left.addView(dateView);
        top.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusView = new TextView(this);
        statusView.setTextSize(20);
        statusView.setPadding((int) (18 * d), (int) (10 * d), (int) (18 * d), (int) (10 * d));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xFF1B222C);
        pill.setCornerRadius(24 * d);
        statusView.setBackground(pill);
        statusView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!VoiceService.alive()) {
                    VoiceService.kick(HomeActivity.this);
                    WatchdogReceiver.schedule(HomeActivity.this);
                }
            }
        });
        top.addView(statusView);
        root.addView(top);

        // 中间：大字提示
        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER);

        TextView hint = new TextView(this);
        hint.setText("说「小团小团」");
        hint.setTextColor(0xFFFFFFFF);
        hint.setTextSize(46);
        hint.setGravity(Gravity.CENTER);
        mid.addView(hint);

        TextView sub = new TextView(this);
        sub.setText("就能换台 · 点播 · 调声音");
        sub.setTextColor(0xFF9AA4B2);
        sub.setTextSize(22);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = (int) (14 * d);
        mid.addView(sub, subLp);

        root.addView(mid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部：三个大按钮
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);

        Button tv = bigButton("看电视", 0xFFFFB74D, 0xFF1A1A1A, 28, d);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openTv();
            }
        });
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, (int) (78 * d), 2f);
        bottom.addView(tv, tvLp);

        Button set = bigButton("设置", 0xFF2A313B, 0xFFE6EAF0, 24, d);
        set.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(HomeActivity.this, MainActivity.class));
                } catch (Throwable ignored) {
                }
            }
        });
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(0, (int) (78 * d), 1f);
        setLp.leftMargin = (int) (14 * d);
        bottom.addView(set, setLp);

        Button xd = bigButton("小度桌面", 0xFF2A313B, 0xFFE6EAF0, 24, d);
        xd.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openOtherHome();
            }
        });
        LinearLayout.LayoutParams xdLp = new LinearLayout.LayoutParams(0, (int) (78 * d), 1f);
        xdLp.leftMargin = (int) (14 * d);
        bottom.addView(xd, xdLp);

        root.addView(bottom);
        return root;
    }

    private Button bigButton(String text, int bg, int fg, float sizeSp, float d) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(sizeSp);
        b.setTextColor(fg);
        b.setAllCaps(false);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(18 * d);
        b.setBackground(g);
        b.setPadding((int) (12 * d), 0, (int) (12 * d), 0);
        return b;
    }

    private void openTv() {
        try {
            Intent i = VoiceService.tvIntent(getPackageManager());
            if (i == null) {
                VoiceService.log("小团桌面：未安装影视 App");
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
        } catch (Throwable t) {
            VoiceService.log("小团桌面：打开影视失败 " + t);
        }
    }

    /** 打开小度原桌面（或其他非本应用的桌面）。 */
    private void openOtherHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> list = getPackageManager().queryIntentActivities(home, 0);
            for (ResolveInfo ri : list) {
                if (ri == null || ri.activityInfo == null) continue;
                String p = ri.activityInfo.packageName;
                if (p == null || p.equals(getPackageName())) continue;
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.addCategory(Intent.CATEGORY_HOME);
                i.setComponent(new ComponentName(p, ri.activityInfo.name));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            }
        } catch (Throwable t) {
            VoiceService.log("小团桌面：打开原桌面失败 " + t);
        }
    }
}
