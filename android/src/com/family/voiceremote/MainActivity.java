package com.family.voiceremote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;


public class MainActivity extends Activity {

    private static final int REQ_PERM = 1001;

    private EditText serverBox;
    private EditText fongmiBox;
    private TextView statusView;
    private TextView logView;
    private Button toggle;
    private ScrollView logScroll;
    private String logShown = "";
    private Button overlayBtn;
    private Button diagBtn;
    private Button guardBtn;
    private SharedPreferences sp;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);

        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (12 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        // 标题与状态并成一行，把竖向空间留给下面的日志
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("语音遥控");
        title.setTextSize(19);
        head.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setPadding((int) (12 * d), 0, 0, 0);
        statusView.setText("未启动");
        head.addView(statusView);
        root.addView(head);

        // 地址与端口并成一行：地址 2/3，端口 1/3
        LinearLayout rowAddr = new LinearLayout(this);
        rowAddr.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = (int) (8 * d);
        rowAddr.setLayoutParams(rlp);

        serverBox = new EditText(this);
        serverBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverBox.setText(sp.getString("server", "192.168.1.204:3070"));
        serverBox.setTextSize(13);
        serverBox.setHint("服务地址");
        rowAddr.addView(serverBox, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 2f));

        fongmiBox = new EditText(this);
        fongmiBox.setInputType(InputType.TYPE_CLASS_NUMBER);
        fongmiBox.setText(sp.getString("fongmi", ""));
        fongmiBox.setTextSize(13);
        fongmiBox.setHint("端口");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        flp.leftMargin = (int) (8 * d);
        rowAddr.addView(fongmiBox, flp);
        root.addView(rowAddr);

        // 按钮压成两列三行，高度统一 44dp，把剩下的高度全给日志
        LinearLayout row1 = buttonRow(d);
        toggle = addButton(row1, "开启语音控制", d);
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onToggle();
            }
        });
        Button oneKey = addButton(row1, "一键授权", d);
        oneKey.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startOneKeyAuth();
            }
        });
        root.addView(row1);

        LinearLayout row2 = buttonRow(d);
        overlayBtn = addButton(row2, "对话气泡", d);
        overlayBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openOverlaySetting();
            }
        });
        diagBtn = addButton(row2, "上传日志", d);
        diagBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                diagBtn.setText("正在上传…");
                diagBtn.setEnabled(false);
                VoiceService.uploadDiag(MainActivity.this);
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        diagBtn.setEnabled(true);
                        diagBtn.setText("上传日志");
                        statusView.setText("日志已上传，可以让小团看问题了");
                    }
                }, 2600);
            }
        });
        root.addView(row2);

        LinearLayout row3 = buttonRow(d);
        Button t1 = addButton(row3, "测 下一集", d);
        t1.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                VoiceService.testText(MainActivity.this, "下一集");
            }
        });
        Button t2 = addButton(row3, "测 中央一台", d);
        t2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                VoiceService.testText(MainActivity.this, "看中央一台");
            }
        });
        guardBtn = addButton(row3, "常驻守护", d);
        guardBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openGuardSetting();
            }
        });
        root.addView(row3);

        root.addView(label("最近动作（长按可复制）", d));
        ScrollView scroll = new ScrollView(this);
        logScroll = scroll;
        logView = new TextView(this);
        // 日志区吃掉全部剩余空间，不再被上面的控件挤成一行半
        logView.setTextSize(15);
        logView.setLineSpacing(7f * d, 1f);
        logView.setTextIsSelectable(true);
        logView.setText("");
        scroll.addView(logView);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, slp);

        setContentView(root);
        ensurePermissions();
        ui.post(tick);
    }

    private TextView label(String s, float d) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setPadding(0, (int) (10 * d), 0, 0);
        return t;
    }

    /** 一行两列按钮，统一高度 46dp，省出竖向空间给日志。 */
    private LinearLayout buttonRow(float d) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (8 * d);
        row.setLayoutParams(lp);
        return row;
    }

    private Button addButton(LinearLayout row, String text, float d) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(15);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, (int) (46 * d), 1f);
        if (row.getChildCount() > 0) lp.leftMargin = (int) (8 * d);
        row.addView(b, lp);
        return b;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            statusView.setText(VoiceService.STATUS + authSummary());
            // 日志只在内容变化时才刷新，且保留当前滚动位置：
            // 之前每 600ms 无条件 setText，会把老人正在看的旧记录顶回去。
            String cur = VoiceService.logTail(4000);
            if (!cur.equals(logShown)) {
                logShown = cur;
                final int keepY = logScroll == null ? 0 : logScroll.getScrollY();
                logView.setText(cur);
                if (logScroll != null) {
                    logScroll.post(new Runnable() {
                        @Override
                        public void run() {
                            logScroll.scrollTo(0, keepY);
                        }
                    });
                }
            }
            toggle.setText(VoiceService.RUNNING ? "关闭语音控制" : "开启语音控制");
            if (overlayBtn != null) {
                boolean ok = Build.VERSION.SDK_INT < 23
                        || android.provider.Settings.canDrawOverlays(MainActivity.this);
                overlayBtn.setText(ok ? "对话气泡 已开" : "对话气泡");
            }
            if (diagBtn != null && diagBtn.isEnabled()) {
                diagBtn.setText("上传日志");
            }
            if (guardBtn != null) {
                boolean a11yOn = GuardService.enabled(MainActivity.this);
                boolean notifOn = notifyAccessEnabled();
                guardBtn.setText((a11yOn || notifOn) ? "守护已开" : "常驻守护");
            }
            ui.postDelayed(this, 600);
        }
    };

    private void save() {
        sp.edit()
                .putString("server", serverBox.getText().toString().trim())
                .putString("fongmi", fongmiBox.getText().toString().trim())
                .apply();
    }

    /**
     * 开 / 关整个语音控制。
     * 状态会存下来：关掉之后开机不再自启，避免老人关了又被莫名其妙拉起来。
     */
    private void onToggle() {
        save();
        if (VoiceService.RUNNING) {
            sp.edit().putBoolean("enabled", false).putBoolean("autostart", false).apply();
            WatchdogReceiver.cancel(this);
            stopService(new Intent(this, VoiceService.class));
            statusView.setText("语音控制已关闭（开机不会自启）");
            return;
        }
        if (!hasAudio()) {
            ensurePermissions();
            return;
        }
        sp.edit().putBoolean("enabled", true).putBoolean("autostart", true).apply();
        WatchdogReceiver.schedule(this);
        KeepJobService.schedule(this);
        Intent i = new Intent(this, VoiceService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    /** 跳系统设置页申请"显示在其他应用上层"。 */
    private void openOverlaySetting() {
        try {
            if (Build.VERSION.SDK_INT >= 23
                    && !android.provider.Settings.canDrawOverlays(this)) {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
            statusView.setText("对话气泡已就绪");
        } catch (Exception e) {
            statusView.setText("无法打开悬浮窗设置: " + e);
        }
    }

    /**
     * 常驻守护：弹一个对话框，两条守护路径（无障碍 / 通知监听）各自显示状态，
     * 点哪条都能进对应的系统设置页 —— 随时可以重进，不会被"已开启"挡住。
     *
     * 以前是顺序式：开了无障碍就只剩"去开通知"，两个都开了就什么都不弹，
     * 之后再点毫无反应（用户说的「后面再也点不进」就是这个）。
     */
    private void openGuardSetting() {
        try {
            final boolean a11y = GuardService.enabled(this);
            final boolean notif = notifyAccessEnabled();
            String msg = "两条守护路径，开哪条都能让「清后台 / 重启」后自动恢复：\n\n"
                    + "1) 语音遥控守护（无障碍）  " + (a11y ? "已开" : "未开") + "\n"
                    + "   · 系统会重绑它来拉起小团\n"
                    + "   · 有些机器重启后会被系统自动关掉，掉了就回来再点开\n\n"
                    + "2) 语音遥控通知守护  " + (notif ? "已开" : "未开") + "\n"
                    + "   · 系统重绑它时会拉起小团\n"
                    + "   · 实测这条最稳（日志里「通知守护已连接 → 服务不在了，拉起来」）\n\n"
                    + "两个都开也没关系，谁先醒谁拉。";
            new AlertDialog.Builder(this)
                    .setTitle("常驻守护")
                    .setMessage(msg)
                    .setPositiveButton("开 无障碍守护",
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    openA11ySettings();
                                }
                            })
                    .setNeutralButton("开 通知守护",
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    openNotifSettings();
                                }
                            })
                    .setNegativeButton("关闭", null)
                    .show();
        } catch (Exception e) {
            statusView.setText("无法打开常驻守护: " + e);
        }
    }

    private void openA11ySettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            statusView.setText("请找到「语音遥控守护」并打开，然后返回");
        } catch (Exception e) {
            statusView.setText("无法打开无障碍设置: " + e);
        }
    }

    private void openNotifSettings() {
        try {
            Intent i = new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            statusView.setText("请找到「语音遥控通知守护」并打开，然后返回");
        } catch (Throwable t) {
            statusView.setText("无法打开通知监听设置: " + t);
        }
    }

    /** 通知监听权限是否已开（读系统设置项）。 */
    private boolean notifyAccessEnabled() {
        try {
            String s = android.provider.Settings.Secure.getString(
                    getContentResolver(), "enabled_notification_listeners");
            return s != null && s.contains(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }


    /**
     * 一键授权：把四个必须的权限/设置串起来，老人只需一路点“允许”。
     * 1) 录音 + 通知（系统弹窗）2) 悬浮窗 3) 电池优化白名单
     */
    private void startOneKeyAuth() {
        save();
        if (!hasAudio()) {
            authChain = CHAIN_PERM;
            ensurePermissions();
            return;
        }
        // 录音早就授权过时，authChain 还是 CHAIN_NONE，直接调 nextInChain()
        // 会在第一行就「授权已完成」返回 —— 悬浮窗和电池白名单永远不会被处理。
        // 这就是「一键授权点了一点反应都没有」的原因。
        // 每次重新点「一键授权」都把计数清零：上次放弃了，这次还能再试。
        permTries = 0;
        overlayTries = 0;
        batteryTries = 0;
        sp.edit().putBoolean("autostart_shown", false).putBoolean("guard_tried", false).apply();
        authChain = CHAIN_PERM;
        nextInChain();
    }

    private static final int CHAIN_NONE = 0;
    private static final int CHAIN_PERM = 1;
    private static final int CHAIN_OVERLAY = 2;
    private static final int CHAIN_BATTERY = 3;
    private static final int CHAIN_AUTOSTART = 4;
    private int authChain = CHAIN_NONE;
    // 每一步最多尝试几次：老人拒绝某项权限时不能死循环弹同一个页面
    private int permTries = 0, overlayTries = 0, batteryTries = 0;

    /**
     * 推进授权链：每次「从头重新校验」，而不是记到哪一步了。
     *
     * 原来的写法用 authChain 记进度，有个漏洞：从悬浮窗设置返回时它已经跳到
     * CHAIN_BATTERY 了，于是「悬浮窗到底给没给」不再检查 —— 老人拒绝过悬浮窗，
     * 也会被当成已完成。改成每次重新判断，谁没满足就补谁，这才是幂等的。
     */
    private void nextInChain() {
        if (authChain == CHAIN_NONE) {
            statusView.setText("授权已完成");
            return;
        }
        // 1) 录音（+ Android 13 通知）
        if (!hasAudio()) {
            if (permTries >= 2) {
                statusView.setText("录音权限没给，语音控制用不了");
                authChain = CHAIN_NONE;
                return;
            }
            permTries++;
            authChain = CHAIN_PERM;
            ensurePermissions();
            return;
        }
        // 2) 悬浮窗
        if (Build.VERSION.SDK_INT >= 23
                && !android.provider.Settings.canDrawOverlays(this)) {
            if (overlayTries >= 2) {
                statusView.setText("悬浮窗没开，对话气泡看不到（可稍后再点「对话气泡」）");
            } else {
                overlayTries++;
                authChain = CHAIN_OVERLAY;
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + getPackageName())));
                    statusView.setText("请允许「显示在其他应用上层」，然后返回");
                    return;
                } catch (Exception e) {
                    statusView.setText("无法打开悬浮窗设置: " + e);
                }
            }
        }
        // 3) 电池优化白名单（息屏/后台被杀的主因）
        if (Build.VERSION.SDK_INT >= 23 && !isIgnoringBattery()) {
            if (batteryTries >= 2) {
                statusView.setText("「电池优化」没加入白名单，息屏后可能被系统清理");
            } else {
                batteryTries++;
                authChain = CHAIN_BATTERY;
                if (openBatteryWhitelist()) {
                    statusView.setText("请允许「不受电池优化限制」，然后返回");
                    return;
                }
            }
        }
        // 4) 自启动 / 后台运行（国产 ROM 独有，没有 API 可查，只能打开页面让老人点）
        if (!sp.getBoolean("autostart_shown", false)) {
            sp.edit().putBoolean("autostart_shown", true).apply();
            authChain = CHAIN_AUTOSTART;
            openAutoStartSettings();
            statusView.setText("请把「自启动 / 后台运行」也打开，然后返回");
            return;
        }
        // 5) 常驻守护（无障碍）：清后台后系统自动重绑它，借它把语音服务拉回来
        if (!GuardService.enabled(this) && !sp.getBoolean("guard_tried", false)) {
            sp.edit().putBoolean("guard_tried", true).apply();
            openA11ySettings();
            return;
        }
        authChain = CHAIN_NONE;
        statusView.setText("授权已完成，可以开启语音控制了");
    }

    /**
     * 打开「不受电池优化限制」的设置页。
     * 优先用系统直连弹窗（一键允许），失败退回电池优化列表页。
     */
    private boolean openBatteryWhitelist() {
        try {
            startActivity(new Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + getPackageName())));
            return true;
        } catch (Exception e) {
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return true;
            } catch (Exception e2) {
                statusView.setText("无法打开电池优化设置: " + e2);
                return false;
            }
        }
    }

    /**
     * 打开「自启动 / 后台运行」页面。
     * 国产 ROM 各家的类名不一样，逐个试；都打不开就退到应用详情页，
     * 让老人自己找「自启动」开关。
     */
    private void openAutoStartSettings() {
        String[][] targets = {
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
                {"com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"},
                {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
        };
        for (String[] t : targets) {
            try {
                Intent i = new Intent();
                i.setComponent(new android.content.ComponentName(t[0], t[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
                // 这家 ROM 没有这个页面，试下一个
            }
        }
        // 都不行：退到应用详情页，让用户自己找
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    /** 授权就绪情况摘要，贴在状态栏后面，一眼能看出还差哪一项。 */
    private String authSummary() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(hasAudio() ? " 录音✓" : " 录音✗");
            boolean ov = Build.VERSION.SDK_INT < 23
                    || android.provider.Settings.canDrawOverlays(this);
            sb.append(ov ? " 悬浮窗✓" : " 悬浮窗✗");
            sb.append(isIgnoringBattery() ? " 电池✓" : " 电池✗");
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isIgnoringBattery() {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    private boolean hasAudio() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void ensurePermissions() {
        java.util.ArrayList<String> need = new java.util.ArrayList<String>();
        if (!hasAudio()) need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERM);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到 App 就顺手把服务拉起来：被清理后老人（或家里人）打开 App 看一眼，
        // 语音服务就自动回来了，不用再找那个按钮点一下。
        try {
            if (sp.getBoolean("enabled", true) && sp.getBoolean("autostart", true)
                    && hasAudio() && !VoiceService.alive()) {
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!VoiceService.alive()) {
                            VoiceService.log("回到前台：服务不在，自动拉起");
                            VoiceService.kick(MainActivity.this, "回到前台");
                            WatchdogReceiver.schedule(MainActivity.this);
                            KeepJobService.schedule(MainActivity.this);
                        }
                    }
                }, 800);
            }
        } catch (Throwable ignored) {
        }
        if (authChain != CHAIN_NONE) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    nextInChain();
                }
            }, 600);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perm, int[] res) {
        super.onRequestPermissionsResult(code, perm, res);
        if (code == REQ_PERM) {
            if (hasAudio()) {
                statusView.setText("录音已授权，继续下一步…");
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        nextInChain();
                    }
                }, 400);
            } else {
                statusView.setText("未授权录音，无法工作");
            }
        }
    }
}
