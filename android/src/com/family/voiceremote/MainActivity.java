package com.family.voiceremote;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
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
    private Button overlayBtn;
    private SharedPreferences sp;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);

        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("语音遥控");
        title.setTextSize(26);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(15);
        statusView.setPadding(0, (int) (8 * d), 0, (int) (12 * d));
        statusView.setText("未启动");
        root.addView(statusView);

        root.addView(label("语音服务地址（IP:端口）", d));
        serverBox = new EditText(this);
        serverBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverBox.setText(sp.getString("server", "192.168.1.204:3070"));
        root.addView(serverBox);

        root.addView(label("FongMi 端口（留空自动探测 9978-9998）", d));
        fongmiBox = new EditText(this);
        fongmiBox.setInputType(InputType.TYPE_CLASS_NUMBER);
        fongmiBox.setText(sp.getString("fongmi", ""));
        root.addView(fongmiBox);


        toggle = new Button(this);
        toggle.setText("开始免唤醒");
        toggle.setTextSize(20);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (64 * d));
        lp.topMargin = (int) (16 * d);
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onToggle();
            }
        });
        root.addView(toggle, lp);

        overlayBtn = new Button(this);
        overlayBtn.setText("开启对话气泡（悬浮窗权限）");
        overlayBtn.setTextSize(14);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (48 * d));
        olp.topMargin = (int) (8 * d);
        overlayBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openOverlaySetting();
            }
        });
        root.addView(overlayBtn, olp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (52 * d));
        lp.topMargin = (int) (10 * d);
        row.setLayoutParams(lp);

        Button t1 = new Button(this);
        t1.setText("测 下一集");
        t1.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                VoiceService.testText(MainActivity.this, "下一集");
            }
        });
        row.addView(t1, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        Button t2 = new Button(this);
        t2.setText("测 中央一台");
        t2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                VoiceService.testText(MainActivity.this, "看中央一台");
            }
        });
        row.addView(t2, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        root.addView(row);

        root.addView(label("最近动作", d));
        ScrollView scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(13);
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

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            statusView.setText(VoiceService.STATUS);
            logView.setText(VoiceService.LOG);
            toggle.setText(VoiceService.RUNNING ? "停止" : "开始免唤醒");
            if (overlayBtn != null) {
                boolean ok = Build.VERSION.SDK_INT < 23
                        || android.provider.Settings.canDrawOverlays(MainActivity.this);
                overlayBtn.setText(ok ? "对话气泡：已开启" : "开启对话气泡（悬浮窗权限）");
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

    private void onToggle() {
        save();
        if (VoiceService.RUNNING) {
            stopService(new Intent(this, VoiceService.class));
            return;
        }
        if (!hasAudio()) {
            ensurePermissions();
            return;
        }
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
    public void onRequestPermissionsResult(int code, String[] perm, int[] res) {
        super.onRequestPermissionsResult(code, perm, res);
        if (code == REQ_PERM) {
            statusView.setText(hasAudio() ? "已授权录音，可以开始了" : "未授权录音，无法工作");
        }
    }
}
