package com.family.voiceremote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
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

import java.util.List;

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
    private Button homeBtn;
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
        homeBtn = addButton(row2, "小团桌面", d);
        homeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openHomeDialog();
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

    private int tickN = 0;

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
                guardBtn.setText(GuardService.enabled(MainActivity.this) ? "守护已开" : "常驻守护");
            }
            // 桌面状态查 PackageManager 比较重，5 秒刷一次就够
            if (homeBtn != null && (tickN % 8) == 0) {
                homeBtn.setText(isOurHome() ? "桌面 已切换" : "小团桌面");
            }
            tickN++;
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
     * 常驻守护：清后台之后系统会自动重绑无障碍/通知守护服务，借它们把语音服务拉回来。
     * 一次开启，以后不用管。
     */
    private void openGuardSetting() {
        try {
            if (!GuardService.enabled(this)) {
                Intent i = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                statusView.setText("请找到「语音遥控守护」并打开，然后返回");
                return;
            }
            if (!notifyAccessEnabled()) {
                try {
                    Intent i = new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS");
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                    statusView.setText("再打开「语音遥控通知守护」（可选，多一条恢复路径）");
                    return;
                } catch (Throwable ignored) {
                }
            }
            statusView.setText("常驻守护已开启（清后台会自动恢复）");
        } catch (Exception e) {
            statusView.setText("无法打开设置: " + e);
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
     * 小团桌面：把本应用设为系统桌面（Launcher）。
     *
     * 这是本机唯一能做到「解锁到桌面后 100% 能唤醒」的办法：
     * 后台保活只能提高概率（清理工具会把闹钟/任务/进程一起清），
     * 但 Launcher 是系统每次解锁、开机、按主页键都必须拉起的进程，
     * 只要桌面是我们，服务一定会在那一刻被拉起来。
     */
    private void openHomeDialog() {
        try {
            final boolean isHome = isOurHome();
            String msg = isHome
                    ? "当前已经是「小团桌面」。\n\n想换回小度桌面，点下面的按钮，或者到系统设置里把主屏幕应用改回去。"
                    : "把小度桌面换成「小团桌面」后：\n\n"
                    + "· 每次解锁、开机，系统都会先进小团桌面，小团一定会被叫醒\n"
                    + "· 桌面上有大字时间、看电视按钮，老人更好用\n"
                    + "· 想回小度原桌面，随时点桌面右下角的「小度桌面」\n\n"
                    + "如果系统设置里能选「主屏幕应用」，直接选「语音遥控」即可；\n"
                    + "找不到的话，用电脑执行一条 adb 命令（下面可以复制）。";
            new AlertDialog.Builder(this)
                    .setTitle("小团桌面")
                    .setMessage(msg)
                    .setPositiveButton(isHome ? "打开小团桌面" : "去系统设置选",
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    if (isHome) {
                                        try {
                                            startActivity(new Intent(MainActivity.this, HomeActivity.class));
                                        } catch (Throwable ignored) {
                                        }
                                    } else {
                                        enableHome(true);
                                        openHomeSettings();
                                    }
                                }
                            })
                    .setNeutralButton(isHome ? "改回小度桌面" : "看 adb 命令",
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    if (isHome) restoreStockHome();
                                    else showHomeAdb();
                                }
                            })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            statusView.setText("打开桌面设置失败: " + t);
        }
    }

    /**
     * 启用/停用「小团桌面」这个 HOME 组件。
     *
     * 默认停用：不参与 HOME 解析，按主页键不会跳选择框，老人完全无感。
     * 点「小团桌面」时才启用 —— 启用后系统设置里才会出现「语音遥控」这个主屏幕选项。
     */
    private void enableHome(boolean on) {
        try {
            getPackageManager().setComponentEnabledSetting(
                    new ComponentName(this, HomeActivity.class),
                    on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Throwable ignored) {
        }
    }

    /** 打开系统的「主屏幕应用 / 默认桌面」设置页。 */
    private void openHomeSettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_HOME_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            statusView.setText("请选择「语音遥控」作为主屏幕应用");
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            statusView.setText("请在设置里找到「主屏幕 / 默认桌面」，选「语音遥控」");
        } catch (Throwable t) {
            statusView.setText("无法打开设置: " + t);
        }
    }

    private void showHomeAdb() {
        final String cmd = "adb shell cmd package set-home-activity "
                + getPackageName() + "/.HomeActivity";
        new AlertDialog.Builder(this)
                .setTitle("用 adb 设为默认桌面")
                .setMessage("在电脑上执行：\n\n" + cmd
                        + "\n\n想改回小度桌面：\n"
                        + "adb shell cmd package set-home-activity <小度桌面包名>/<Activity>\n\n"
                        + "（长按下面的文字可以复制）")
                .setPositiveButton("知道了", null)
                .show();
    }

    /** 把默认桌面改回小度原来的桌面（找系统里第一个非本应用的 HOME 应用）。 */
    private void restoreStockHome() {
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
                statusView.setText("已切回 " + p + "；也可到系统设置里改回");
                // 停用我们的桌面组件，避免以后按主页弹出选择框
                enableHome(false);
                return;
            }
            statusView.setText("没找到其他桌面，请到系统设置里改");
        } catch (Throwable t) {
            statusView.setText("切回失败: " + t);
        }
    }

    /** 当前默认桌面是不是本应用。 */
    private boolean isOurHome() {
        return VoiceService.isOurHome(this);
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
            openGuardSetting();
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
                            VoiceService.kick(MainActivity.this);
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
