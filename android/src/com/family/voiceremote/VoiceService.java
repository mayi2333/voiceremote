package com.family.voiceremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Locale;

/**
 * 免唤醒语音遥控：常驻收音 -> 本地端点检测 -> 网关识别+理解 -> 驱动 FongMi。
 * 防误触发三重门槛：能量突增、有效语音时长、服务端意图必须命中。
 */
public class VoiceService extends Service {

    private static final String TAG = "VoiceRemote";
    private static final int SR = 16000;
    private static final String CHANNEL_ID = "voiceremote";
    private static final int NOTI_ID = 1002;

    // 端点检测参数
    private static final double ENERGY_ON = 0.028;      // 起录阈值
    private static final double ENERGY_KEEP = 0.014;    // 续录阈值
    private static final int MIN_SPEECH_MS = 420;       // 有效语音最短时长
    private static final int SILENCE_END_MS = 620;      // 静音多久判定说完
    private static final int MAX_RECORD_MS = 6000;      // 单句上限
    private static final int PREROLL_MS = 260;          // 前置缓冲，避免吃掉首字
    private static final long COOLDOWN_MS = 900;        // 两次识别最小间隔
    private static final long WAKE_WINDOW_MS = 6500;    // 唤醒后等指令的时间，超时自动取消（对齐小度）
    private static final long CLARIFY_MS = 18000;       // 反问后等老人回答，窗口放宽

    public static volatile boolean RUNNING = false;
    public static volatile String STATUS = "未启动";
    public static volatile String LOG = "";
    public static volatile boolean KWS_OK = false;      // 唤醒模型是否加载成功
    public static volatile String KWS_ERR = "";        // 失败原因，排障关键
    static volatile String CLIENT_ID = "";

    private volatile boolean stop = false;
    private Thread worker;
    private AudioRecord recorder;
    private TextToSpeech tts;
    private AudioManager audio;
    private SharedPreferences sp;
    private volatile long lastFire = 0;
    private android.os.PowerManager.WakeLock cpuLock;
    private Kws kws;
    private volatile long wakeAt = 0;
    private volatile long wakeWindow = WAKE_WINDOW_MS;
    private volatile long quietUntil = 0;          // 播报期间不收音，避免把自己的声音当指令
    private volatile long ackAt = 0;               // 本地已应过「我在」的时间，避免重复播报
    private android.media.MediaPlayer mp;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    /** 唤醒后一直没听到指令：像小度一样超时自动取消，不出声。 */
    private final Runnable wakeTimeout = new Runnable() {
        @Override
        public void run() {
            long idle = System.currentTimeMillis() - wakeAt;
            if (idle < wakeWindow) {
                ui.postDelayed(this, wakeWindow - idle + 60);
                return;
            }
            wakeAt = 0;
            wakeWindow = WAKE_WINDOW_MS;
            Overlay.dismiss();
            STATUS = "监听中（等唤醒词）";
            log("唤醒后没听到指令，已自动取消");
        }
    };

    private void armWakeTimeout() {
        ui.removeCallbacks(wakeTimeout);
        long left = wakeWindow - (System.currentTimeMillis() - wakeAt);
        if (left > 200) ui.postDelayed(wakeTimeout, left + 60);
    }

    /**
     * KWS 一命中就立刻弹层 + 应声，不等云端。
     * 老人必须马上知道「听到了」，否则分不清是没听到还是在处理。
     */
    private void ackNow() {
        ackAt = System.currentTimeMillis();
        STATUS = "我在听…";
        Overlay.wake(this);
        speak(rules_ack());
    }

    /** 应答词跟随服务端配置，拿不到就用「我在」。 */
    private String rules_ack() {
        return "我在";
    }

    private static final int LOG_KEEP_CHARS = 12000;   // 内存里多留一些，上传诊断时用

    static void log(String s) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new java.util.Date());
        String line = t + "  " + s;
        LOG = line + "\n" + LOG;
        if (LOG.length() > LOG_KEEP_CHARS) LOG = LOG.substring(0, LOG_KEEP_CHARS);
        Log.i(TAG, s);
    }

    /** 界面上只显示最近一段，避免一屏塞太多。 */
    static String logTail(int n) {
        String s = LOG;
        return s.length() <= n ? s : s.substring(0, n);
    }

    /**
     * 主界面「上传运行日志」：只在老人遇到问题时手动点，平时不产生任何上传。
     * 打包内容：最近 12000 字运行日志 + 状态 + 唤醒模型结果 + 权限/机型信息。
     * 不含录音，只含识别出来的文字（排障必需）。
     */
    public static void uploadDiag(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                SharedPreferences p = app.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                String host = p.getString("server", "192.168.1.204:3070").trim();
                try {
                    org.json.JSONObject j = new org.json.JSONObject();
                    j.put("ts", System.currentTimeMillis());
                    j.put("status", STATUS);
                    j.put("running", RUNNING);
                    j.put("kws_ok", KWS_OK);
                    j.put("kws_err", KWS_ERR);
                    j.put("log", LOG);
                    j.put("server", host);
                    j.put("fongmi_port", port(app, p));
                    j.put("device", Build.MANUFACTURER + " " + Build.MODEL);
                    j.put("android", Build.VERSION.RELEASE + " (" + Build.VERSION.SDK_INT + ")");
                    j.put("apk", app.getPackageName());
                    j.put("mic", checkPerm(app, android.Manifest.permission.RECORD_AUDIO));
                    j.put("overlay", canOverlay(app));
                    j.put("battery_free", batteryFree(app));
                    String resp = post(host, "/diag", j.toString().getBytes("UTF-8"),
                            "application/json", "", false);
                    log("诊断已上传: " + resp);
                } catch (Exception e) {
                    log("诊断上传失败: " + e);
                }
            }
        }, "diag").start();
    }

    private static boolean checkPerm(Context c, String perm) {
        try {
            return c.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean canOverlay(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            return Settings.canDrawOverlays(c);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean batteryFree(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            android.os.PowerManager pm = (android.os.PowerManager)
                    c.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    /** 主界面上的“测试”按钮：不走麦克风，直接把文字发给网关验证链路。 */
    public static void testText(Context ctx, String text) {
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SharedPreferences p = app.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                    String host = p.getString("server", "192.168.1.204:3070");
                    JSONObject body = new JSONObject();
                    body.put("text", text);
                    // 测试按钮是人工点击，等价于已经唤醒，固定带 X-Wake=1
                    String resp = post(host, "/intent", body.toString().getBytes("UTF-8"),
                            "application/json", "", true);
                    log("测试: " + text + " -> " + resp);
                    JSONObject j = new JSONObject(resp);
                    exec(app, j, p);
                } catch (Exception e) {
                    log("测试失败: " + e);
                }
            }
        }).start();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sp = getSharedPreferences("cfg", MODE_PRIVATE);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannel();
        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS) {
                    tts.setLanguage(Locale.CHINA);
                    tts.setSpeechRate(1.15f);
                }
            }
        });
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "语音遥控", NotificationManager.IMPORTANCE_LOW);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private void notifyForeground() {
        Intent i = new Intent(this, MainActivity.class);
        int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, flag);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("语音遥控运行中")
                .setContentText("说“下一集”“声音大点”“看中央一台”")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .setContentIntent(pi);
        startForeground(NOTI_ID, b.build());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (RUNNING) return START_STICKY;
        notifyForeground();
        acquireCpuLock();
        RUNNING = true;
        stop = false;
        try {
            CLIENT_ID = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {
        }
        if (CLIENT_ID == null || CLIENT_ID.isEmpty()) CLIENT_ID = "tv";
        STATUS = "启动中…";
        log("服务启动");
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "voice-loop");
        worker.start();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stop = true;
        RUNNING = false;
        STATUS = "已停止";
        log("服务停止");
        ui.removeCallbacks(wakeTimeout);
        releaseRecorder();
        releaseCpuLock();
        if (mp != null) {
            try {
                mp.release();
            } catch (Exception ignored) {
            }
            mp = null;
        }
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 关屏后 CPU 会休眠，AudioRecord 就停了；持一把 partial wakelock 保持常听。 */
    private void acquireCpuLock() {
        try {
            if (cpuLock != null && cpuLock.isHeld()) return;
            android.os.PowerManager pm = (android.os.PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            cpuLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "voiceremote:cpu");
            cpuLock.setReferenceCounted(false);
            cpuLock.acquire();
            log("已保持后台收音");
        } catch (Exception e) {
            Log.w(TAG, "wakelock fail " + e);
        }
    }

    private void releaseCpuLock() {
        try {
            if (cpuLock != null && cpuLock.isHeld()) cpuLock.release();
        } catch (Exception ignored) {
        }
        cpuLock = null;
    }

    private void releaseRecorder() {
        AudioRecord r = recorder;
        recorder = null;
        if (r != null) {
            try {
                r.stop();
            } catch (Exception ignored) {
            }
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void loop() {
        int min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(min, SR / 5 * 2);
        try {
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 4);
        } catch (Exception e) {
            log("麦克风初始化失败: " + e);
            STATUS = "麦克风不可用";
            return;
        }
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            log("麦克风被占用或未授权");
            STATUS = "麦克风不可用";
            return;
        }
        kws = new Kws();
        boolean kwsReady = kws.init(this);
        KWS_OK = kwsReady;
        KWS_ERR = kwsReady ? "" : String.valueOf(kws.lastError());
        STATUS = kwsReady ? "监听中（等唤醒词）" : "监听中";
        log(kwsReady ? "本地唤醒已启用" : "本地唤醒不可用，改由服务端按唤醒词判断");

        short[] buf = new short[bufSize];
        ByteArrayOutputStream cur = null;
        int prerollBytes = SR * 2 * PREROLL_MS / 1000;
        byte[] preroll = new byte[prerollBytes];
        int preLen = 0;
        int speechMs = 0;
        int silenceMs = 0;
        boolean active = false;

        try {
            recorder.startRecording();
        } catch (Exception e) {
            log("录音启动失败: " + e);
            STATUS = "录音失败";
            return;
        }

        while (!stop) {
            int n = recorder.read(buf, 0, buf.length);
            if (n <= 0) {
                sleep(20);
                continue;
            }
            // 正在播报：这段音频是我们自己的声音，不能当指令收（否则会自我唤醒）
            if (System.currentTimeMillis() < quietUntil) {
                if (active) {
                    active = false;
                    cur = null;
                    speechMs = 0;
                    silenceMs = 0;
                    preLen = 0;
                }
                continue;
            }
            double rms = rms(buf, n);
            int chunkMs = (int) (n * 1000L / SR);
            byte[] pcm = toBytes(buf, n);

            if (!active) {
                preLen = pushRing(preroll, preLen, pcm);
                if (rms >= ENERGY_ON) {
                    active = true;
                    speechMs = chunkMs;
                    silenceMs = 0;
                    cur = new ByteArrayOutputStream();
                    cur.write(preroll, 0, preLen);
                    cur.write(pcm, 0, pcm.length);
                    preLen = 0;
                    STATUS = "听到声音…";
                }
                continue;
            }

            cur.write(pcm, 0, pcm.length);
            if (rms >= ENERGY_KEEP) {
                speechMs += chunkMs;
                silenceMs = 0;
            } else {
                silenceMs += chunkMs;
            }

            int totalMs = speechMs + silenceMs;
            boolean done = (silenceMs >= SILENCE_END_MS && speechMs >= MIN_SPEECH_MS)
                    || totalMs >= MAX_RECORD_MS;
            if (!done) continue;

            byte[] audioData = cur.toByteArray();
            cur = null;
            boolean usable = speechMs >= MIN_SPEECH_MS;
            active = false;
            speechMs = 0;
            silenceMs = 0;
            preLen = 0;
            STATUS = kwsReady ? "监听中（等唤醒词）" : "监听中";

            if (!usable) continue;
            if (System.currentTimeMillis() - lastFire < COOLDOWN_MS) continue;
            lastFire = System.currentTimeMillis();

            // 本地唤醒门控：只认 KWS 命中的「小团小团」，命中后一段时间内免再喊。
            // KWS 不可用时把 X-Wake 置 0，交回服务端按句首唤醒词判断。
            boolean woke = false;
            if (kwsReady && kws != null && kws.isReady()) {
                boolean inWindow = System.currentTimeMillis() - wakeAt < wakeWindow;
                if (inWindow) {
                    woke = true;
                } else if (kws.hit(toFloats(audioData))) {
                    wakeAt = System.currentTimeMillis();
                    wakeWindow = WAKE_WINDOW_MS;
                    armWakeTimeout();
                    woke = true;
                    // 本地一命中就立刻弹层 + 应声，不等云端 —— 老人需要立刻知道「听到了」
                    ackNow();
                    log("听到唤醒词");
                }
                if (!woke) continue;
            }

            STATUS = "识别中…";
            try {
                handle(audioData, woke);
            } catch (Exception e) {
                log("处理失败: " + e);
            }
            STATUS = kwsReady ? "监听中（等唤醒词）" : "监听中";
        }
        releaseRecorder();
    }

    private void handle(byte[] pcm, boolean woke) throws Exception {
        String host = sp.getString("server", "192.168.1.204:3070").trim();
        int fp = port(this, sp);
        // 把电视当前状态一并上报：模型据此判断"继续播放"等有歧义的说法
        String state = fp > 0 ? tvState(fp) : "";
        long t0 = System.currentTimeMillis();
        STATUS = "识别中…";

        String resp;
        try {
            resp = post(host, "/voice", pcm, "application/octet-stream", state, woke);
        } catch (java.net.SocketTimeoutException te) {
            log("服务端超时");
            if (woke) speakFail("网络有点慢，再说一遍", "响应超时", host);
            return;
        } catch (Exception e) {
            log("连不上服务端: " + e);
            if (woke) speakFail("网络好像断了，等一下再喊", "连不上服务器", host);
            return;
        }

        JSONObject j;
        try {
            j = new JSONObject(resp);
        } catch (Exception e) {
            log("返回格式异常: " + resp);
            if (woke) speakFail("服务出了点问题，等一下再喊", "返回格式异常", host);
            return;
        }

        String text = j.optString("text", "");
        String action = j.optString("action", "none");
        String reply = j.optString("reply", "");
        String via = j.optString("via", "");
        long cost = System.currentTimeMillis() - t0;
        log("听: " + text + " -> " + action + "（" + cost + "ms）");

        // 没唤醒就不出声：电视里的说话、厨房的动静都不该换来一句「没听清」
        if ("no-wake".equals(via)) return;

        if (text.isEmpty()) {
            speakFail(reply.isEmpty() ? "没听清，再说一遍" : reply, "没识别到内容", "");
            return;
        }

        // 多轮澄清：反问一句，并把免喊窗口拉长，老人直接回答“第二个”就行
        if ("clarify".equals(action)) {
            // 反问之后老人会直接回答“第二个”，免喊窗口从现在重新计时
            wakeAt = System.currentTimeMillis();
            wakeWindow = CLARIFY_MS;
            armWakeTimeout();
            Overlay.show(this, reply.isEmpty() ? "你是想看哪一个？" : reply, text);
            speak(reply);
            return;
        }

        // 纯播报类：只出声 + 弹层，不动画面（也不需要 FongMi 在跑）
        if ("wake_only".equals(action)) {
            Overlay.show(this, reply.isEmpty() ? "我在" : reply, "请说指令");
            // 端上刚命中唤醒词时已经应过「我在」，这里别再重复说一遍
            if (System.currentTimeMillis() - ackAt > 2600) speak(reply);
            return;
        }
        if ("dismiss".equals(action)) {
            Overlay.show(this, reply.isEmpty() ? "好" : reply, text);
            speak(reply);
            return;
        }
        if ("none".equals(action)) {
            if (!reply.isEmpty()) {
                Overlay.show(this, reply, text);
                speak(reply);
            } else {
                Overlay.dismiss();
            }
            return;
        }

        // 执行完一句：对话窗口从现在重新计时，老人可以接着补一句，不用再喊唤醒词
        wakeAt = System.currentTimeMillis();
        wakeWindow = WAKE_WINDOW_MS;
        armWakeTimeout();
        Overlay.show(this, reply.isEmpty() ? text : reply, text);
        exec(this, j, sp);
    }

    /** 异常时既出声又弹层，让老人知道发生了什么。 */
    private void speakFail(String say, String sub, String detail) {
        STATUS = "监听中（等唤醒词）";
        Overlay.show(this, say, detail == null || detail.isEmpty() ? sub : detail);
        speak(say);
    }

    /**
     * 通用步骤执行器。
     * APK 只认 6 种原语，所有业务逻辑（频道、片名解析、纠错词、播报语）都在服务端。
     * 以后加台、换源、改说法，只改服务端 rules.json，APK 不用重装。
     */
    static void exec(Context ctx, JSONObject j, SharedPreferences p) throws Exception {
        String reply = j.optString("reply", "");
        JSONArray steps = j.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            log("服务端没有下发步骤");
            return;
        }
        JSONObject first = steps.optJSONObject(0);
        boolean onlyHome = steps.length() == 1 && first != null
                && "home".equals(first.optString("op", ""));
        // 只有真正要驱动影视的步骤才去探测端口。
        // 调音量、回主页、纯播报都不需要影视在跑，否则会白等 7 秒还挡住收音。
        boolean needTv = false;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject st0 = steps.optJSONObject(i);
            if (st0 == null) continue;
            String op0 = st0.optString("op", "none");
            if ("control".equals(op0) || "push".equals(op0) || "key".equals(op0)
                    || "cast".equals(op0) || "open".equals(op0) || "back".equals(op0)) {
                needTv = true;
                break;
            }
        }
        int port = needTv ? port(ctx, p) : 0;
        boolean launched = false;
        if (needTv && port <= 0) {
            // 影视被系统回收时不能把指令丢掉：拉起后等端口就绪，再把步骤重放一遍
            log("影视没就绪，拉起后等它");
            if (ctx instanceof VoiceService) {
                ((VoiceService) ctx).speak("播放软件没开，我先开一下");
                Overlay.show(ctx, "正在打开影视", "稍等一下");
            }
            bringFront(ctx);
            launched = true;
            for (int i = 0; i < 14 && port <= 0; i++) {
                sleep(500);
                // 必须 force：刚扫过没找到会被缓存 20 秒，不强制就永远等不到
                port = port(ctx, p, true);
            }
            if (port <= 0) {
                log("等不到影视就绪，指令放弃");
                return;
            }
            log("影视已就绪，重放指令");
        }
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);

        boolean wakeNeeded = !isScreenOn(ctx) || isLocked(ctx);
        // 亮屏/解锁与"把影视带到前面"合并成一次中继，避免两次启动互相打断
        if (wakeNeeded) wakeScreen(ctx, !onlyHome);
        for (int i = 0; i < steps.length(); i++) {
            JSONObject st = steps.optJSONObject(i);
            if (st == null) continue;
            String op = st.optString("op", "none");
            switch (op) {
                case "control":
                    control(port, st.optString("type", "play"));
                    break;
                case "volume": {
                    String mode = st.optString("mode", "up");
                    if ("mute".equals(mode)) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                    } else if ("up".equals(mode)) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0);
                    } else {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0);
                    }
                    break;
                }
                case "home":
                    ctx.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    break;
                case "back":
                    openFongMi(ctx, port);
                    break;
                case "open":
                    openFongMi(ctx, port);
                    sleep(st.optLong("wait", 350));
                    break;
                case "push":
                    push(port, st.optString("url", ""));
                    break;
                case "key":
                    key(port, st.optString("key", "ok"));
                    break;
                case "cast":
                    cast(port, st.optString("config", ""), st.optString("site", ""),
                            st.optString("vod_id", ""), st.optString("title", ""),
                            st.optString("ep_label", ""), st.optString("flag", ""));
                    break;
                case "toast":
                    break;
                case "none":
                default:
                    log("无动作");
                    break;
            }
            long wait = st.optLong("wait", 0);
            if (wait > 0 && i < steps.length() - 1) sleep(wait);
        }
        if (ctx instanceof VoiceService) ((VoiceService) ctx).speak(reply);
    }

    /**
     * 播报：优先用网关合成的小度音色（更像小度），拿不到再退回系统 TTS。
     * 播报期间把收音屏蔽掉，否则自己的声音会被当成新指令（自我唤醒）。
     */
    private void speak(String s) {
        if (s == null || s.isEmpty()) return;
        final String text = s;
        new Thread(new Runnable() {
            @Override
            public void run() {
                File f = null;
                try {
                    String host = sp.getString("server", "192.168.1.204:3070").trim();
                    f = fetchTts(host, text);
                } catch (Exception ignored) {
                }
                final File file = f;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (file != null && play(file)) return;
                        fallbackTts(text);
                    }
                });
            }
        }, "tts").start();
    }

    /** 从网关取合成好的 mp3；本地已缓存就直接用，避免每次都等网络。 */
    private File fetchTts(String host, String text) {
        try {
            File dir = new File(getCacheDir(), "tts");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = new File(dir, Integer.toHexString(text.hashCode()) + ".mp3");
            if (f.isFile() && f.length() > 512) return f;
            String url = (host.startsWith("http") ? host : "http://" + host)
                    + "/tts?text=" + URLEncoder.encode(text, "UTF-8");
            byte[] body = httpGetBytes(url, 6000);
            if (body == null || body.length < 512) return null;
            FileOutputStream out = new FileOutputStream(f);
            out.write(body);
            out.flush();
            out.close();
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean play(File f) {
        try {
            if (mp != null) {
                try {
                    mp.release();
                } catch (Exception ignored) {
                }
                mp = null;
            }
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(f.getAbsolutePath());
            mp.prepare();
            int ms = mp.getDuration();
            quietUntil = System.currentTimeMillis() + Math.max(1400, ms + 450);
            mp.start();
            return true;
        } catch (Exception e) {
            log("播报失败: " + e);
            return false;
        }
    }

    /** 网关不通时的兜底（系统 TTS，音色不如小度）。 */
    private void fallbackTts(String s) {
        if (tts == null || s == null || s.isEmpty()) return;
        try {
            quietUntil = System.currentTimeMillis() + 700 + s.length() * 240L;
            tts.speak(s, TextToSpeech.QUEUE_FLUSH, null, "vr");
        } catch (Exception ignored) {
        }
    }

    /** 读 FongMi 的 /media，压缩成 {state,title,position,duration} 并 URL 编码。 */
    private static String tvState(int port) {
        String body = httpGet("http://127.0.0.1:" + port + "/media", 900);
        if (body.isEmpty()) return "";
        try {
            JSONObject o = new JSONObject(body);
            JSONObject st = new JSONObject();
            st.put("state", o.optInt("state", 0));
            st.put("title", o.optString("title", ""));
            st.put("position", o.optLong("position", 0));
            st.put("duration", o.optLong("duration", 0));
            return URLEncoder.encode(st.toString(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isScreenOn(Context ctx) {
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return true;
            if (Build.VERSION.SDK_INT >= 20) return pm.isInteractive();
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean isLocked(Context ctx) {
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager)
                    ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 锁屏亮屏：走透明 RelayActivity，带 showWhenLocked + turnScreenOn，
     * 并请求解除锁屏（无密码的机器直接进桌面）。这是小度同款的系统路径。
     * 屏幕全黑时先用旧 wakelock 把屏点亮，再让中继解掉锁屏。
     * front=true 时顺带把影视带到前台（锁屏刚解开时桌面会盖住它）。
     */
    private static void wakeScreen(Context ctx, boolean front) {
        if (!isScreenOn(ctx)) {
            try {
                android.os.PowerManager pm = (android.os.PowerManager)
                        ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    @SuppressWarnings("deprecation")
                    android.os.PowerManager.WakeLock wl = pm.newWakeLock(
                            android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP
                                    | android.os.PowerManager.ON_AFTER_RELEASE, "voiceremote:cmd");
                    wl.acquire(3000);
                    wl.release();
                }
            } catch (Exception e) {
                Log.w(TAG, "wake fail " + e);
            }
        }
        try {
            Intent i = new Intent(ctx, RelayActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            if (front) i.putExtra("fongmi", true);
            ctx.startActivity(i);
            sleep(front ? 620 : 320);
        } catch (Exception e) {
            Log.w(TAG, "relay fail " + e);
            if (front) openFongMi(ctx, 0);
        }
    }

    /** 把影视带到前台（等价于一次带 front 的亮屏中继）。 */
    private static void bringFront(Context ctx) {
        wakeScreen(ctx, true);
    }


    private static String httpGet(String url, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            if (c.getResponseCode() >= 400) return "";
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[1024];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            in.close();
            return bo.toString("UTF-8");
        } catch (Exception e) {
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 取原始字节（合成好的 mp3 用）。 */
    private static byte[] httpGetBytes(String url, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            if (c.getResponseCode() >= 400) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            in.close();
            return bo.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }


    /** 自动探测 FongMi 本地服务端口（9978-9998）。 */
    private static int cachedPort = 0;
    private static long cachedAt = 0;

    static int port(Context ctx, SharedPreferences p) {
        return port(ctx, p, false);
    }

    /**
     * 探测 FongMi 本地服务端口（9978-9998）。
     *
     * force=false 时，刚扫过且没找到就在 20 秒内直接返回 0 ——
     * 全扫最坏 21×120ms ≈ 2.5 秒，每句话都扫会把识别拖成两三秒，
     * 日志里的 "none（2662ms）" 就是这么来的。
     */
    static int port(Context ctx, SharedPreferences p, boolean force) {
        String fixed = p.getString("fongmi", "").trim();
        if (!fixed.isEmpty()) {
            try {
                return Integer.parseInt(fixed);
            } catch (Exception ignored) {
            }
        }
        long now = System.currentTimeMillis();
        if (!force && cachedPort <= 0 && cachedAt > 0 && now - cachedAt < 20000) return 0;
        if (cachedPort > 0 && now - cachedAt < 60000 && probe(port0(cachedPort))) return cachedPort;
        for (int pt = 9978; pt < 9999; pt++) {
            if (probe(port0(pt))) {
                cachedPort = pt;
                cachedAt = now;
                return pt;
            }
        }
        cachedPort = 0;
        cachedAt = now;   // 记住"扫过但没找到"，避免下一句重新全扫
        return 0;
    }

    private static String port0(int pt) {
        return "http://127.0.0.1:" + pt;
    }

    private static boolean probe(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/device").openConnection();
            c.setConnectTimeout(120);
            c.setReadTimeout(120);
            int code = c.getResponseCode();
            return code >= 200 && code < 500;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void control(int port, String type) {
        get("http://127.0.0.1:" + port + "/action?do=control&type=" + type);
    }

    /** 直接推送可播放地址：FongMi 会把它交给播放器打开，绕开搜索结果点选。 */
    private static void push(int port, String url) {
        try {
            get("http://127.0.0.1:" + port + "/action?do=push&url=" + URLEncoder.encode(url, "UTF-8"));
        } catch (Exception e) {
            log("推送失败: " + e);
        }
    }


    /**
     * FongMi 自带投屏协议：/action?do=cast
     * config 指向已配置的采集站（type=0 点播），history 指定剧集与集数。
     * FongMi 会自己拉详情、选集、起播并接管后续的一切（自动下一集 / 进度保存）。
     */
    private static void cast(int port, String configUrl, String siteKey, String vodId,
                             String title, String epLabel, String flag) {
        HttpURLConnection c = null;
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("type", 0);
            cfg.put("url", configUrl);

            JSONObject dev = new JSONObject();
            dev.put("name", "语音遥控");

            JSONObject his = new JSONObject();
            his.put("key", siteKey + "@@@" + vodId + "@@@0");
            his.put("cid", 0);
            his.put("vodName", title);
            his.put("vodFlag", flag);
            his.put("vodRemarks", epLabel);
            his.put("revSort", false);
            his.put("revPlay", false);
            his.put("createTime", System.currentTimeMillis());
            his.put("position", -1);
            his.put("duration", -1);
            his.put("opening", -1);
            his.put("ending", -1);
            his.put("speed", 1.0);
            his.put("scale", -1);

            String qs = "do=cast"
                    + "&config=" + URLEncoder.encode(cfg.toString(), "UTF-8")
                    + "&device=" + URLEncoder.encode(dev.toString(), "UTF-8")
                    + "&history=" + URLEncoder.encode(his.toString(), "UTF-8");

            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/action?" + qs).openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(4000);
            int code = c.getResponseCode();
            InputStream in = c.getInputStream();
            byte[] b = new byte[256];
            while (in.read(b) > 0) {
                // drain
            }
            in.close();
            Log.i(TAG, "cast " + title + " -> " + code);
        } catch (Exception e) {
            log("投屏失败: " + e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 注入遥控按键：FongMi 的 /remote/key 只接受 POST，press 动作无需 id。 */
    private static void key(int port, String name) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/remote/key").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2500);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            OutputStream os = c.getOutputStream();
            os.write(("key=" + name).getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = c.getResponseCode();
            Log.i(TAG, "key " + name + " -> " + code);
        } catch (Exception e) {
            log("按键失败: " + e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 影视 App 的包名。改过包名的版本优先，原版兜底，两种都能用。
     */
    static final String[] TV_PKGS = {"com.family.hometv.app", "com.fongmi.android.tv"};

    static Intent tvIntent(android.content.pm.PackageManager pm) {
        for (String p : TV_PKGS) {
            try {
                Intent i = pm.getLaunchIntentForPackage(p);
                if (i != null) return i;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static void openFongMi(Context ctx, int port) {
        try {
            Intent i = tvIntent(ctx.getPackageManager());
            if (i == null) {
                log("未安装影视 App");
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(i);
        } catch (Exception e) {
            log("打开失败: " + e);
        }
    }

    private static void get(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.getResponseCode();
            InputStream in = c.getInputStream();
            byte[] b = new byte[256];
            while (in.read(b) > 0) {
                // 丢掉返回体，只关心是否执行
            }
            in.close();
        } catch (Exception e) {
            Log.w(TAG, "get fail " + url + " " + e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String post(String host, String path, byte[] body, String ctype) throws Exception {
        return post(host, path, body, ctype, "");
    }

    static String post(String host, String path, byte[] body, String ctype, String tvState) throws Exception {
        return post(host, path, body, ctype, tvState, false);
    }

    static String post(String host, String path, byte[] body, String ctype, String tvState, boolean woke) throws Exception {
        if (!host.startsWith("http")) host = "http://" + host;
        HttpURLConnection c = (HttpURLConnection) new URL(host + path).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(20000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", ctype);
        if (tvState != null && !tvState.isEmpty()) c.setRequestProperty("X-TV-State", tvState);
        if (CLIENT_ID != null && !CLIENT_ID.isEmpty()) c.setRequestProperty("X-Client-Id", CLIENT_ID);
        if (woke) c.setRequestProperty("X-Wake", "1");
        OutputStream os = c.getOutputStream();
        os.write(body);
        os.flush();
        os.close();
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[2048];
        int r;
        while ((r = in.read(b)) > 0) bo.write(b, 0, r);
        in.close();
        c.disconnect();
        return bo.toString("UTF-8");
    }

    /** PCM16 → float32，给 KWS 用。 */
    private static float[] toFloats(byte[] pcm) {
        int n = pcm.length / 2;
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            int lo = pcm[i * 2] & 0xff;
            int hi = pcm[i * 2 + 1];
            short v = (short) ((hi << 8) | lo);
            out[i] = v / 32768.0f;
        }
        return out;
    }

    private static double rms(short[] buf, int n) {
        double s = 0;
        for (int i = 0; i < n; i++) {
            double v = buf[i] / 32768.0;
            s += v * v;
        }
        return Math.sqrt(s / Math.max(1, n));
    }

    private static byte[] toBytes(short[] buf, int n) {
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            out[i * 2] = (byte) (buf[i] & 0xff);
            out[i * 2 + 1] = (byte) ((buf[i] >> 8) & 0xff);
        }
        return out;
    }

    private static int pushRing(byte[] ring, int len, byte[] add) {
        int cap = ring.length;
        if (add.length >= cap) {
            System.arraycopy(add, add.length - cap, ring, 0, cap);
            return cap;
        }
        if (len + add.length <= cap) {
            System.arraycopy(add, 0, ring, len, add.length);
            return len + add.length;
        }
        int drop = len + add.length - cap;
        System.arraycopy(ring, drop, ring, 0, len - drop);
        System.arraycopy(add, 0, ring, len - drop, add.length);
        return cap;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
