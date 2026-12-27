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
    // 门限不写死：由实时噪声分布算出（中位数 + 3×MAD），只保留物理上的地板/上限。
    // 之前的 ENERGY_WAKE_ON 固定阈值在电视外放时必然失效——电视声本身就比它响。
    private static final double ENERGY_ON = 0.028;      // 仅 KWS 不可用时的回退阈值
    private static final double ENERGY_KEEP = 0.014;    // 仅 KWS 不可用时的回退阈值
    private static final double FLOOR_MIN = 0.008;      // 绝对地板：再安静也不低于此值（挡风扇/空调底噪）
    private static final double FLOOR_MAX = 0.12;       // 绝对上限：再吵也不超过此值（否则老人得喊破嗓子）
    private static final int NOISE_WIN = 40;            // 噪声统计窗口：40 帧 × 160ms ≈ 6.4 秒
    private static final int MIN_SPEECH_MS = 420;       // 有效语音最短时长
    // 唤醒之后的最低说话时长：只喊了唤醒词就闭嘴时，这段音频里没有指令，
    // 绝不能上传（ASR 对静音会产生幻听，服务端拿去搜片就是「没找到还起」）。
    private static final int MIN_SPEECH_AFTER_WAKE_MS = 260;
    private static final int SILENCE_END_MS = 620;      // 静音多久判定说完
    private static final int SILENCE_AFTER_WAKE_MS = 950; // 唤醒后放宽，容纳「小团小团…看中央一台」中间的停顿
    private static final int MAX_RECORD_MS = 6000;      // 单句上限
    // 唤醒后这一句另有更短的上限：电视一直在响时端点永远切不出静音，
    // 沿用 6 秒会让老人等足 6 秒才听到回应。2.8 秒足够说完「看中央一台」。
    private static final int WAKE_MAX_RECORD_MS = 2400;
    private static final int PREROLL_MS = 260;          // 前置缓冲，避免吃掉首字
    private static final long COOLDOWN_MS = 900;        // 两次识别最小间隔
    /**
     * 卡片统一存活时长：从「回复出来」算起 5.5 秒。
     *
     * 用户反馈：喊完「小团小团」后卡片消失的时间还算正常（6.5 秒），可以再短 1 秒；
     * 而反问 / 没找到 那些要等 30 秒才收，明显不合理。
     * 现在所有回复（我在 / 反问 / 没找到 / 报错 / 执行结果）都按这一个时间收：
     *   close = max(回复时刻 + 5.5s, 播报结束 + 1.2s)
     * 播报很长时按播完再留 1.2 秒，不会把正在说的话截断。
     */
    private static final long WAKE_WINDOW_MS = 5500;
    private static final long WAKE_LISTEN_MS = 4200;    // 窗口内真正开录的时间，之后只保留唤醒能力
    private static final long ACK_WAIT_MS = 900;         // 唤醒后等这么久还没听到人声，就应「我在」
    /** 播报结束后额外留的 1.2 秒（统一时长的下限保护，别把正在说的话截断）。 */
    private static final long SPEECH_GRACE_MS = 1200;
    /**
     * 卡片收起口径（用户明确要求）：从「语音播报完毕」开始算，再留一小段尾巴。
     * 以前是「卡片挂满 5.5 秒就收」—— 如果 TTS 合成慢（1~2 秒才出声），
     * 话刚说到一半卡片就没了，老人感觉「字还没看完/话没说完就消失了」。
     * 现在：播报真正结束的时刻 + SPEECH_TAIL_MS 才收；播报还没开始就继续等（最多等 6 秒）。
     */
    static final long SPEECH_TAIL_MS = 1200;

    public static volatile boolean RUNNING = false;
    public static volatile String STATUS = "未启动";
    public static volatile String LOG = "";
    public static volatile boolean KWS_OK = false;      // 唤醒模型是否加载成功
    public static volatile String KWS_ERR = "";        // 失败原因，排障关键
    static volatile String CLIENT_ID = "";
    /** 收音循环最后一次读到音频的时刻。看门狗用它判断「线程在不在干活」。 */
    static volatile long LAST_TICK = 0;
    /** 本次服务启动时刻：刚起来的 20 秒内不算「卡死」，避免误判。 */
    static volatile long STARTED_AT = 0;
    private static volatile VoiceService INSTANCE;

    /** 服务是否真的在收音：标志为真 + 线程活着 + 最近 20 秒内有音频进来。 */
    static boolean alive() {
        VoiceService s = INSTANCE;
        if (!RUNNING || s == null || s.worker == null || !s.worker.isAlive()) return false;
        long now = System.currentTimeMillis();
        if (now - STARTED_AT < 20000) return true;      // 刚启动，给一点预热时间
        long t = LAST_TICK;
        return t > 0 && now - t < 20000;
    }

    /** 拉起语音服务（看门狗 / 开机 / 解锁 / 回到前台 / 各类守护服务共用）。 */
    static void kick(Context ctx) {
        kick(ctx, "");
    }

    /**
     * 带来源的拉起：日志里记下是谁叫的（解锁/看门狗/通知守护/定时任务/开机/前台），
     * 清完后台看日志就能一眼知道是哪条路径把人拉起来的。
     */
    static void kick(Context ctx, String from) {
        if (from != null && !from.isEmpty()) log("【" + from + "】拉起语音服务");
        Context app = ctx.getApplicationContext();
        // targetSdk < 26 时，后台 startService 不受 Android 8.0 后台服务限制，
        // 这是最稳的一条（没有 startForegroundService 的 5 秒死线）。
        boolean legacy = true;
        try {
            legacy = app.getApplicationInfo().targetSdkVersion < 26;
        } catch (Throwable ignored) {
        }
        if (legacy) {
            try {
                app.startService(new Intent(app, VoiceService.class).setAction("kick"));
                return;
            } catch (Throwable t) {
                log("拉起服务失败(legacy): " + t);
            }
        }
        try {
            Intent svc = new Intent(app, VoiceService.class);
            svc.setAction("kick");
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(svc);
            else app.startService(svc);
            return;
        } catch (Throwable t) {
            log("拉起服务失败(foreground): " + t);
        }
        // Android 12+ 在后台调 startForegroundService 可能被拒；
        // 退回普通 startService（若服务已在运行，这次调用只会触发 onStartCommand，无害）。
        try {
            app.startService(new Intent(app, VoiceService.class).setAction("kick"));
        } catch (Throwable t2) {
            log("拉起服务失败(service): " + t2);
        }
    }

    private volatile boolean stop = false;
    private Thread worker;
    private Thread hbThread;
    private Thread selfWatchThread;
    private AudioRecord recorder;
    private android.media.audiofx.AcousticEchoCanceler aec;
    private android.media.audiofx.NoiseSuppressor ns;
    private TextToSpeech tts;
    private AudioManager audio;
    private SharedPreferences sp;
    private volatile long lastFire = 0;
    private android.os.PowerManager.WakeLock cpuLock;
    private Kws kws;
    private volatile long wakeAt = 0;
    // 「只喊了唤醒词」的本地应答标志：命中唤醒词后如果整段没听到有效人声，
    // 说明老人只是喊了一声在等回应 —— 这时由本地直接播「我在」，
    // 不再把静音上传给服务端（那会得到 ASR 幻听）。
    private volatile boolean needAck = false;
    // 与循环里的局部 active 同步：ackTask 在别的线程判断"老人是不是已经在说了"
    private volatile boolean capturing = false;
    // 正在等服务端结果：这段时间收到的全是电视/环境声，一律丢弃。
    // 不带 EPOCH 的话会出问题：上一句还在处理，老人又喊了一声，新一轮的录音
    // 会被这里的 handling 标志整段吞掉（老人喊完发现没反应）。
    private volatile boolean handling = false;
    /** handling 属于哪一轮；旧一轮收尾时不能把新一轮的 handling 清掉。 */
    private volatile int handlingEpoch = -1;
    private volatile long wakeWindow = WAKE_WINDOW_MS;
    private volatile long quietUntil = 0;          // 播报期间不收音，避免把自己的声音当指令
    // 执行队列：影视操作串行跑。收音线程只负责录和上传，
    // 这样「推开影视最多等 7 秒」不会再冻住麦克风。
    private static final java.util.concurrent.ThreadPoolExecutor EXEC_QUEUE =
            new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<Runnable>());
    // 每次唤醒自增。正在执行/排队的操作发现变了就立刻放弃 ——
    // 老人又喊了一声「小团小团」，说明他要重新说，前面的操作该丢掉。
    static volatile int EPOCH = 0;

    /** 丢掉还没开始的操作（新唤醒时调用）。 */
    static void dropPendingOps() {
        try {
            EXEC_QUEUE.getQueue().clear();
        } catch (Throwable ignored) {
        }
    }
    private android.media.MediaPlayer mp;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    /** 唤醒后一直没听到指令：像小度一样超时自动取消，不出声。 */
    private final Runnable wakeTimeout = new Runnable() {
        @Override
        public void run() {
            // 播报期间收音被屏蔽，这段时间不能算进「老人没说话」
            long now = System.currentTimeMillis();
            if (now < quietUntil) {
                ui.postDelayed(this, quietUntil - now + 120);
                return;
            }
            // 老人正在说：窗口到点也不能把卡片收掉（他话还没说完），
            // 边说边消失看着像「被掐断」，等这句录完再说。
            if (capturing || handling) {
                ui.postDelayed(this, 400);
                return;
            }
            long idle = now - wakeAt;
            if (idle < wakeWindow) {
                ui.postDelayed(this, wakeWindow - idle + 60);
                return;
            }
            // 刚播完还在接话宽限期里：别收，老人可能正在组织语言
            if (now < quietUntil + SPEECH_GRACE_MS) {
                ui.postDelayed(this, quietUntil + SPEECH_GRACE_MS - now + 120);
                return;
            }
            wakeAt = 0;
            wakeWindow = WAKE_WINDOW_MS;
            needAck = false;
            // 超时 = 本轮确实结束了，走 endRound（会触发 onClosed 做收尾）
            Overlay.endRound();
            STATUS = "监听中（等唤醒词）";
            log("唤醒后没听到指令，已自动取消");
        }
    };

    /**
     * 只喊了唤醒词时的应答：等一小会儿，确认老人没有接着说话就回一声「我在」。
     *
     * 之前的做法是把这段静音上传给服务端，指望它返回 wake_only —— 但 ASR 对静音
     * 会产生幻听（"来""还起"），服务端再拿去搜片，就成了「没找到还起」这种乱回复。
     * 现在改成端上自己判断：这段音频里没听到有效人声，就不上传，直接本地应声。
     */
    private final Runnable ackTask = new Runnable() {
        @Override
        public void run() {
            if (!needAck || !RUNNING) return;
            if (System.currentTimeMillis() - wakeAt >= WAKE_WINDOW_MS) return;
            if (capturing) return;           // 老人已经在说了，别插话
            needAck = false;
            log("只喊了唤醒词，本地应「我在」");
            Overlay.show(VoiceService.this, "我在", "请说指令");
            speak("我在");
        }
    };

    private void armAck() {
        ui.removeCallbacks(ackTask);
        ui.postDelayed(ackTask, ACK_WAIT_MS);
    }

    private void armWakeTimeout() {
        ui.removeCallbacks(wakeTimeout);
        if (wakeAt <= 0) return;   // 窗口已关，不要再排任务
        long left = wakeWindow - (System.currentTimeMillis() - wakeAt);
        if (left > 200) ui.postDelayed(wakeTimeout, left + 60);
    }

    /**
     * KWS 一命中就立刻弹层，只做视觉反馈，不出声。
     *
     * 「我在」由服务端判定：只喊唤醒词时返回 wake_only，端上才播一句；
     * 唤醒词后面直接跟了指令时，服务端返回真动作，端上不插话 ——
     * 既不盖住后半句，也不会把应答录进录音里。
     */
    private void ackNow() {
        STATUS = "我在听…";
        Overlay.wake(this);
        // 唤醒即亮屏：之前只有 exec 里才 wakeScreen，喊了唤醒词屏幕还是黑的，
        // 老人以为没反应；对话过程中屏幕超时熄灭后也没人再点亮它。
        try {
            if (!isScreenOn(this) || isLocked(this)) wakeScreen(this, false);
        } catch (Throwable ignored) {
        }
    }

    private static final int LOG_KEEP_CHARS = 12000;   // 内存里多留一些，上传诊断时用
    private static final long HB_INTERVAL_MS = 60000;   // 每 60 秒向服务端报一次心跳
    private static final long WD_INTERVAL_MS = 15 * 60000; // 看门狗：15 分钟查一次服务还在不在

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
                    // 四条复活路径的当前状态：下次看日志就能知道哪扇门是开的，
                    // 不用再猜「为什么清完后台没反应」。
                    j.put("keep", keepSummary(app));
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

    /**
     * 复活路径的自检摘要，随诊断日志一起上传。
     *
     * 排查「清完后台喊不醒」时最怕瞎猜：通知监听开没开、JobScheduler 还在不在、
     * 服务是不是真的在收音？这里把能查到的都列出来。
     * 查不到的（比如闹钟是否还在队列）标 unknown，不硬编一个假的 true。
     */
    static String keepSummary(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("job=").append(keepJobOk(c));
        } catch (Throwable t) {
            sb.append("job=?");
        }
        try {
            sb.append(" notif=").append(notifyAccess(c));
        } catch (Throwable t) {
            sb.append(" notif=?");
        }
        try {
            sb.append(" alive=").append(alive());
        } catch (Throwable t) {
            sb.append(" alive=?");
        }
        return sb.toString();
    }

    /** JobScheduler 里我们的周期任务还在不在、周期对不对。 */
    private static String keepJobOk(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 24) return "n/a";
            android.app.job.JobScheduler js = (android.app.job.JobScheduler)
                    c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return "?";
            android.app.job.JobInfo ji = js.getPendingJob(7101);
            if (ji == null) return "missing";
            return ji.getIntervalMillis() == 15 * 60 * 1000L ? "ok" : "wrongInterval";
        } catch (Throwable t) {
            return "err";
        }
    }

    /** 通知监听权限是否已开。 */
    private static boolean notifyAccess(Context c) {
        try {
            String s = Settings.Secure.getString(c.getContentResolver(),
                    "enabled_notification_listeners");
            return s != null && s.contains(c.getPackageName());
        } catch (Throwable t) {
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
        INSTANCE = this;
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

    /** 心跳：每 60 秒告诉服务端「我还活着」。服务端据此判断是否要告警。 */
    private void startHeartbeat() {
        // 防重复：onStartCommand 可能被多次调用（看门狗/前台恢复都会进来），
        // 每来一次就新起一个线程的话，心跳会变成 2 份、3 份……白白多耗电。
        if (hbThread != null && hbThread.isAlive()) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stop) {
                    try {
                        String host = sp.getString("server", "192.168.1.204:3070").trim();
                        JSONObject b = new JSONObject();
                        b.put("status", STATUS);
                        b.put("kws_ok", KWS_OK);
                        b.put("name", Build.MANUFACTURER + " " + Build.MODEL);
                        b.put("android", Build.VERSION.RELEASE);
                        b.put("alive", alive());
                        // 正在看的节目与进度：服务端据此存断点，下次说「继续»接着播。
                        // 只上报「有标题 + 有进度」的状态，平时（没在播）不带这些字段。
                        try {
                            int fp = portCached();
                            if (fp > 0) {
                                String stRaw = tvState(fp);
                                if (!stRaw.isEmpty()) {
                                    JSONObject st = new JSONObject(java.net.URLDecoder.decode(stRaw, "UTF-8"));
                                    long pos = st.optLong("position", -1);
                                    String ttl = st.optString("title", "");
                                    if (pos > 5000 && !ttl.isEmpty()) {
                                        b.put("title", ttl);
                                        b.put("position", pos);
                                        b.put("duration", st.optLong("duration", 0));
                                    }
                                }
                            }
                        } catch (Throwable ignored2) {
                        }
                        post(host, "/hb", b.toString().getBytes("UTF-8"), "application/json");
                    } catch (Throwable ignored) {
                    }
                    try {
                        Thread.sleep(HB_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "voice-hb");
        t.setDaemon(true);
        hbThread = t;
        t.start();
    }

    /**
     * 内部看门狗：服务自己盯自己。
     *
     * 之前只有 AlarmManager 那条线，系统「一键清理」会连闹钟一起清掉，
     * 于是服务被杀后既不会自己回来、闹钟也不会再响 —— 表现为「清完后台喊什么都没反应」。
     * 现在服务活着的时候每 15 分钟自己校验一次「线程还在不在读音频」，
     * 卡死（read 阻塞、录音被系统抢走）就主动重启收音；进程真被杀则由
     * AlarmManager + 开机广播 + App 回到前台 三条路拉回来。
     */
    private void startSelfWatch() {
        if (selfWatchThread != null && selfWatchThread.isAlive()) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stop) {
                    try {
                        Thread.sleep(15000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (stop) return;
                    try {
                        long last = LAST_TICK;
                        // 启动 30 秒内不判：麦克风初始化 + 模型加载要时间，
                        // 这段时间本来就可能没有音频进来。
                        if (System.currentTimeMillis() - STARTED_AT < 30000) continue;
                        boolean stuck = last > 0 && System.currentTimeMillis() - last > 30000;
                        if (stuck) {
                            log("看门狗：30 秒没有音频进来，重启收音");
                            restartLoop();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "voice-selfwatch");
        t.setDaemon(true);
        selfWatchThread = t;
        t.start();
    }

    /** 重启收音线程（录音卡死时用）：让旧的 loop 退出，worker 的 while 会自己再起一轮。 */
    private void restartLoop() {
        STATUS = "正在恢复…";
        try {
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
        } catch (Throwable ignored) {
        }
        LAST_TICK = System.currentTimeMillis();
    }

    /** 被「一键清理」/从最近任务划掉时，立刻把服务拉回来（有前台服务权限时允许）。 */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        log("任务被移除，尝试重启服务");
        // 此时进程还活着（回调在主进程内），只是任务卡片被划掉；
        // 用统一的 kick()，Android 12+ 后台限制时还能退回 startService。
        if (sp == null || (sp.getBoolean("enabled", true) && sp.getBoolean("autostart", true))) {
            kick(getApplicationContext());
            WatchdogReceiver.schedule(this);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 每次 startForegroundService 进来都必须调一次 startForeground，
        // 否则系统 5 秒后按「没进前台」直接崩 —— 所以早退分支也先补上。
        // 不能只看 RUNNING：收音线程可能已经退出而标志没清干净（旧版本的僵尸态）。
        // 线程还活着、且最近还有音频进来才认为服务正常，否则重新拉起收音。
        if (RUNNING && worker != null && worker.isAlive() && alive()) {
            notifyForeground();
            return START_STICKY;
        }
        if (RUNNING && worker != null && worker.isAlive()) {
            // 线程在、但 20 秒没读到音频（read 卡死）：重启收音，不重复建服务
            log("服务在但没声音进来，重启收音");
            notifyForeground();
            restartLoop();
            return START_STICKY;
        }
        // 线程还活着但处在「崩溃重试的 sleep」里（RUNNING=false）：
        // 它自己会醒过来重建收音，这里绝不能再建一个线程 —— 两个线程抢同一个麦克风，
        // 会一个拿不到数据、一个反复失败，表现就是「时好时坏」。
        if (worker != null && worker.isAlive()) {
            notifyForeground();
            log("收音线程正在重试中，不重复启动");
            return START_STICKY;
        }
        // 线程死了但对象还在：置空，走下面的完整初始化（新建一个干净的）
        worker = null;
        notifyForeground();
        acquireCpuLock();
        RUNNING = true;
        STARTED_AT = System.currentTimeMillis();
        LAST_TICK = STARTED_AT;
        stop = false;
        try {
            CLIENT_ID = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {
        }
        if (CLIENT_ID == null || CLIENT_ID.isEmpty()) CLIENT_ID = "tv";
        STATUS = "启动中…";
        log("服务启动");
        // 卡片收起 = 本轮对话结束：清掉免唤醒窗口，下句话必须重新喊唤醒词。
        //
        // 加一道「刚唤醒保护」：hideNow 是异步 post 的，执行时老人可能刚好又喊了一声
        // （wakeAt 距现在 < 1.2 秒）。此时不能清窗口 —— 那是新一轮的唤醒，清了他就白喊了。
        // 这类竞态在日志上完全看不出来（服务一切正常），但老人感受就是「喊了没反应」。
        Overlay.onClosed = new Runnable() {
            @Override
            public void run() {
                long age = System.currentTimeMillis() - wakeAt;
                if (wakeAt > 0 && age < 1200) {
                    log("卡片收起时刚有新唤醒（" + age + "ms），保留新一轮窗口");
                    return;
                }
                wakeAt = 0;
                wakeWindow = WAKE_WINDOW_MS;
                needAck = false;
                ui.removeCallbacks(wakeTimeout);
                ui.removeCallbacks(ackTask);
                log("本轮结束（卡片已收起），等下次唤醒");
            }
        };
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                // loop() 有多条 return 路径（麦克风失败、录音启动失败、stop 置位）。
                // 除了主动停止，任何退出都要自己重试 —— 否则线程结束了但 RUNNING 还是 true，
                // 服务变成"进程在、但已经不收音"的僵尸态，喊什么都没反应。
                int fails = 0;
                while (!stop) {
                    try {
                        loop();
                    } catch (Throwable t) {
                        log("收音线程异常: " + t);
                    }
                    if (stop) break;
                    fails++;
                    RUNNING = false;          // 如实反映：现在不工作了
                    STATUS = "正在恢复…";
                    log("收音中断，2 秒后重启（第 " + fails + " 次）");
                    sleep(fails <= 5 ? 2000 : 15000);
                    if (stop) break;
                    RUNNING = true;
                    STATUS = "监听中（等唤醒词）";
                }
                if (stop) {
                    RUNNING = false;
                    STATUS = "已停止";
                }
            }
        }, "voice-loop");
        worker.start();
        startHeartbeat();
        startSelfWatch();
        // 服务起来就把两条定时路径排上（幂等）：
        // AlarmManager 看门狗、JobScheduler 周期任务；通知监听守护由系统自己绑定。
        WatchdogReceiver.schedule(this);
        KeepJobService.schedule(this);
        // START_REDELIVER_INTENT 而不是 STICKY：STICKY 重启时不给 Intent，
        // 早先启动失败的话没人再叫醒它；REDELIVER 会把最后一次 Intent 重新投递，
        // 服务就一定会走到 onStartCommand 完整初始化一遍。
        return START_REDELIVER_INTENT;
    }

    @Override
    public void onDestroy() {
        stop = true;
        RUNNING = false;
        STATUS = "已停止";
        INSTANCE = null;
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
        // 被系统清掉（不是用户主动关）时，立刻排一次 3 秒后的复活，
        // 别等 15 分钟的常态巡检 —— 老人喊一嗓子就要有反应。
        try {
            if (sp != null && sp.getBoolean("enabled", true) && sp.getBoolean("autostart", true)) {
                WatchdogReceiver.scheduleSoon(this, 3000);
            }
        } catch (Throwable ignored) {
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

    /** 给录音会话挂上系统 AEC 与降噪；设备不支持就静默跳过，不影响主流程。 */
    private void enableAudioEffects() {
        try {
            int session = recorder.getAudioSessionId();
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                aec = android.media.audiofx.AcousticEchoCanceler.create(session);
                if (aec != null) aec.setEnabled(true);
            }
            if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                ns = android.media.audiofx.NoiseSuppressor.create(session);
                if (ns != null) ns.setEnabled(true);
            }
            log("音频处理: AEC=" + (aec != null && aec.getEnabled())
                    + " 降噪=" + (ns != null && ns.getEnabled()));
        } catch (Throwable t) {
            log("音频处理不可用: " + t.getClass().getSimpleName());
        }
    }

    private void releaseRecorder() {
        try {
            if (aec != null) { aec.setEnabled(false); aec.release(); }
        } catch (Throwable ignored) {
        }
        aec = null;
        try {
            if (ns != null) { ns.setEnabled(false); ns.release(); }
        } catch (Throwable ignored) {
        }
        ns = null;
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
        // 进入新一轮收音前，先把「会话内标志」清干净。
        //
        // capturing / handling 是成员变量，用来让唤醒超时、本地应声知道
        // 「老人正在说 / 上一句还在处理」。如果 loop() 异常退出（录音被抢、
        // 看门狗重启收音），这两个标志可能停在 true —— 于是 wakeTimeout 每次
        // 都以为「老人在说话」一直顺延，卡片永远不消失。
        // 用户报的「弹窗不消失」，除了收起逻辑本身，这是第二条隐蔽路径。
        capturing = false;
        handling = false;
        handlingEpoch = -1;

        int min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(min, SR / 5 * 2);
        try {
            // VOICE_COMMUNICATION：系统会为它挂上回声消除（AEC）+ 降噪 + 自动增益，
            // 这是对付"电视外放被当成老人说话"唯一有效的办法 ——
            // 纯靠能量阈值分不开电视里的人声和老人自己的人声。
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SR,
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
        enableAudioEffects();
        kws = new Kws();
        boolean kwsReady = kws.init(this);
        KWS_OK = kwsReady;
        KWS_ERR = kwsReady ? "" : String.valueOf(kws.lastError());
        boolean kwsOn = kwsReady && kws != null && kws.isReady();
        STATUS = kwsOn ? "监听中（等唤醒词）" : "监听中";
        log(kwsOn ? "本地唤醒已启用" : "本地唤醒不可用，改由服务端按唤醒词判断");

        short[] buf = new short[bufSize];
        ByteArrayOutputStream cur = null;
        int prerollBytes = SR * 2 * PREROLL_MS / 1000;
        byte[] preroll = new byte[prerollBytes];
        int preLen = 0;
        int speechMs = 0;
        int silenceMs = 0;
        boolean active = false;
        boolean wokeThis = false;      // 本句是否由本地唤醒发起（决定要不要剥唤醒词）
        boolean wokeJust = false;      // 刚命中唤醒词，还没开始收指令
        // 环境噪声分布：保留最近 40 帧的 RMS，用「中位数 + 3×MAD」定门限。
        // 用中位数而不是平均值，是因为老人说话/电视对白都是短促的，
        // 不会把中位数拉高；MAD 则自动反映"这个环境有多吵、波动多大"。
        double[] noiseWin = new double[NOISE_WIN];
        int noiseCount = 0, noiseIdx = 0;
        double wakeFloor = FLOOR_MIN;

        try {
            recorder.startRecording();
        } catch (Exception e) {
            log("录音启动失败: " + e);
            STATUS = "录音失败";
            return;
        }

        while (!stop) {
            AudioRecord rec = recorder;
            if (rec == null) {
                // 被看门狗重置过：退出本轮，worker 的 while 会重新建录音器
                log("收音被重置，退出本轮");
                return;
            }
            int n = rec.read(buf, 0, buf.length);
            if (n <= 0) {
                sleep(20);
                continue;
            }
            LAST_TICK = System.currentTimeMillis();
            // 正在播报：这段音频是我们自己的声音，不能当指令收。
            // 但唤醒检测绝不能停 —— 之前这里直接 continue，导致播报回应的那 2~4 秒里
            // 喊「小团小团」完全没有反应，这是「经常喊了没反应」的主因。
            boolean quiet = System.currentTimeMillis() < quietUntil;
            if (quiet && active) {
                active = false;
                capturing = false;
                cur = null;
                speechMs = 0;
                silenceMs = 0;
                preLen = 0;
            }
            double rms = rms(buf, n);
            int chunkMs = (int) (n * 1000L / SR);
            byte[] pcm = toBytes(buf, n);

            boolean inWindow = kwsOn && System.currentTimeMillis() - wakeAt < wakeWindow;
            // 开录时长：普通唤醒只有前 4.2 秒（再往后电视已经起播，继续开着会捡到电视对白）；
            // 但「反问选哪一个」这种多轮场景要整段窗口都能收音 ——
            // 之前 listenNow 硬用 WAKE_LISTEN_MS，窗口再大也没用，
            // 老人 5 秒后回答「随便放一个」就完全收不到。
            long listenFor = wakeWindow > WAKE_LISTEN_MS ? wakeWindow : WAKE_LISTEN_MS;
            boolean listenNow = inWindow && System.currentTimeMillis() - wakeAt < listenFor;
            // 只把「没在收句子」的帧算进噪声分布：老人自己的声音不能污染基线。
            // 电视外放会被算进来——这正是我们要的，它本来就该算作"环境声"。
            if (!active && !handling) {
                noiseWin[noiseIdx] = rms;
                noiseIdx = (noiseIdx + 1) % NOISE_WIN;
                if (noiseCount < NOISE_WIN) noiseCount++;
            }

            // 流式唤醒：每块音频都喂 KWS，不等「一句话说完」。
            // 电视一直在响时能量端点永远切不出句子，老逻辑在播放界面等于聋了。
            if (kwsOn && !inWindow && !active) {
                if (kws.feed(toFloats(pcm))) {
                    wakeAt = System.currentTimeMillis();
                    wakeWindow = WAKE_WINDOW_MS;
                    // 门限完全由当前环境的噪声中位数决定，乘 1.5 作为"比背景明显更响"的判据。
                    // 用中位数而不是均值：老人说话、电视对白都是短促的，拉不高中位数。
                    // 用乘数而不是加 MAD：电视音量的起伏远大于人声间隙，加 MAD 会把门限顶到天上。
                    // 上限只保留物理上的 0.12（再高老人就得喊破嗓子），不做 0.055 那种硬截断。
                    double med = medianOf(noiseWin, noiseCount);
                    double mad = medianOfAbsDev(noiseWin, noiseCount, med) * 1.4826;
                    wakeFloor = Math.min(FLOOR_MAX, Math.max(FLOOR_MIN, med * 1.5));
                    armWakeTimeout();
                    ackNow();
                    log(String.format(java.util.Locale.US,
                            "听到唤醒词（噪声中位 %.3f 波动 %.3f 门限 %.3f 样本 %d）",
                            med, mad, wakeFloor, noiseCount));
                    // 唤醒词本身常常是"连着指令一起说的"（小团小团看中央一台），
                    // 但更常见的是只喊一声就等回应。这两种都得支持：
                    // 这里先不开始录音，把这个「刚唤醒」标志立起来，
                    // 后面的循环用 latency 判断——一旦听到明显高于噪声的人声才开始收集。
                    wokeJust = true;
                    wokeThis = true;
                    needAck = true;
                    armAck();
                    preLen = 0;
                    // 新唤醒 = 新指令：把上一条还没做完的操作全部丢弃
                    EPOCH++;
                    // 关键：新一轮不能被上一轮的 handling 挡住收音。
                    // 上一轮的结果回来时会发现 reqEpoch != EPOCH 自己丢掉；
                    // 这里的 handling 如果不放开，老人喊完唤醒词说的那句话会被整段吞掉。
                    handling = false;
                    handlingEpoch = -1;
                    dropPendingOps();
                    continue;
                }
                // 没命中：这段只是电视声/环境声，丢掉不攒
                preLen = 0;
                continue;
            }

            // 正在等服务端 / 正在执行：只停「收句子」，唤醒检测照常跑，
            // 否则驱动影视那几秒里喊「小团小团」又变成没反应。
            if (handling) {
                active = false;
                capturing = false;
                cur = null;
                speechMs = 0;
                silenceMs = 0;
                preLen = 0;
                continue;
            }
            if (!active) {
                if (kwsOn) {
                    // 窗口内听到明显高于噪声的声音：老人开始说指令了。
                    // wokeJust（刚喊完唤醒词）时不再往缓冲里塞唤醒词本身——
                    // 那一段已被 KWS 确认，留着只会让 ASR 多识别一遍"小团小团"。
                    if (!quiet && listenNow && rms >= wakeFloor) {
                        active = true;
                        capturing = true;
                        needAck = false;   // 老人说了话，一会由服务端给结果，不需要本地应声
                        ui.removeCallbacks(ackTask);
                        wokeThis = true;
                        wokeJust = false;
                        speechMs = chunkMs;
                        silenceMs = 0;
                        cur = new ByteArrayOutputStream();
                        cur.write(pcm, 0, pcm.length);
                    }
                    // 窗口内但没有说话声：继续保持监听，不攒静音
                    continue;
                }
                // KWS 不可用：退回能量端点，交服务端按唤醒词判断
                preLen = pushRing(preroll, preLen, pcm);
                if (rms >= ENERGY_ON) {
                    active = true;
                    wokeThis = false;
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
            // 续录门限比起录低一点，避免句中轻声被切断
            double keep = Math.max(FLOOR_MIN, wakeFloor * 0.55);
            if (rms >= keep) {
                speechMs += chunkMs;
                silenceMs = 0;
            } else {
                silenceMs += chunkMs;
            }

            int totalMs = speechMs + silenceMs;
            // 唤醒后的第一句放宽静音判定：老人常说「小团小团……看中央一台」，
            // 中间有个停顿，620ms 就切断的话只能拿到唤醒词本身。
            int needSil = wokeThis ? SILENCE_AFTER_WAKE_MS : SILENCE_END_MS;
            int maxMs = wokeThis ? WAKE_MAX_RECORD_MS : MAX_RECORD_MS;
            int minSpe = wokeThis ? MIN_SPEECH_AFTER_WAKE_MS : MIN_SPEECH_MS;
            boolean done = (silenceMs >= needSil && speechMs >= minSpe) || totalMs >= maxMs;
            if (!done) continue;

            byte[] audioData = cur.toByteArray();
            cur = null;
            // 只喊了唤醒词、没说话：这段音频里没有指令，上传只会得到幻听。
            // 直接丢掉，让服务端那条「只喊唤醒词」的路径永远收不到噪声。
            boolean usable = speechMs >= minSpe;
            boolean woke = wokeThis;
            active = false;
            capturing = false;
            wokeThis = false;
            wokeJust = false;
            speechMs = 0;
            silenceMs = 0;
            preLen = 0;
            STATUS = kwsOn ? "监听中（等唤醒词）" : "监听中";

            if (!usable) {
                // 没说出有效语音：如果刚刚才被唤醒，现在就该回一声「我在」
                if (woke) needAck = true;
                continue;
            }
            if (System.currentTimeMillis() - lastFire < COOLDOWN_MS) continue;
            lastFire = System.currentTimeMillis();

            STATUS = "识别中…";
            final int myEpoch = EPOCH;
            handling = true;
            handlingEpoch = myEpoch;
            // 立刻关掉免唤醒窗口：从这一刻到结果返回之间收到的都是电视声，
            // 不能再收进来当下一句；窗口由 handle 按结果决定是否重开。
            wakeAt = 0;
            wakeWindow = WAKE_WINDOW_MS;
            ui.removeCallbacks(wakeTimeout);
            final byte[] data = audioData;
            final boolean woken = woke;
            // 网络识别 + 驱动影视可能耗 1~3 秒，绝不能占着录音线程，
            // 否则这几秒里再喊「小团小团」完全没反应（电视在播时尤其明显）
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handle(data, woken, myEpoch);
                    } catch (Exception e) {
                        log("处理失败: " + e);
                    } finally {
                        // 只清自己这一轮的标志：如果老人已经重新唤醒、新一轮接手了，
                        // 绝不能把新一轮的 handling 清掉（那会让旧结果重新干扰收音）。
                        if (handlingEpoch == myEpoch) {
                            handling = false;
                            handlingEpoch = -1;
                        }
                    }
                }
            }, "voice-handle").start();
            STATUS = kwsOn ? "监听中（等唤醒词）" : "监听中";
        }
        releaseRecorder();
    }

    private void handle(byte[] pcm, boolean woke, int reqEpoch) throws Exception {
        String host = sp.getString("server", "192.168.1.204:3070").trim();
        // 只读缓存，不扫端口：全扫最坏 2.5 秒，这段只是为了上报电视状态，
        // 不该让老人多等 —— 真正的端口探测留给真正要驱动影视的 exec()。
        int fp = portCached();
        // 把电视当前状态一并上报：模型据此判断"继续播放"等有歧义的说法
        String state = fp > 0 ? tvState(fp) : "";
        long t0 = System.currentTimeMillis();
        STATUS = "识别中…";
        // 已经弹着「我在」时，把副文案换成「正在理解」，让老人知道在办了。
        // 只有确实被唤醒过才更新，否则 KWS 不可用的机器会留一个卡住的弹层。
        if (woke) Overlay.thinking(this, "正在理解…");

        String resp;
        try {
            resp = post(host, "/voice", pcm, "application/octet-stream", state, woke);
        } catch (java.net.SocketTimeoutException te) {
            log("服务端超时");
            if (woke && reqEpoch == EPOCH) speakFail("网络有点慢，再说一遍", "响应超时", host);
            return;
        } catch (Exception e) {
            log("连不上服务端: " + e);
            if (woke && reqEpoch == EPOCH) speakFail("网络好像断了，等一下再喊", "连不上服务器", host);
            return;
        }

        JSONObject j;
        try {
            j = new JSONObject(resp);
        } catch (Exception e) {
            log("返回格式异常: " + resp);
            if (woke && reqEpoch == EPOCH) speakFail("服务出了点问题，等一下再喊", "返回格式异常", host);
            return;
        }

        String text = j.optString("text", "");
        String action = j.optString("action", "none");
        String reply = j.optString("reply", "");
        String via = j.optString("via", "");
        // 这一轮之后该继续听多久，由服务端下发（改 rules.json 即可，不用重装 APK）
        long srvListen = j.optLong("listen_ms", 0);
        long cost = System.currentTimeMillis() - t0;
        log("听: " + text + " -> " + action + "（" + cost + "ms）");

        // 这是上一轮的旧结果：老人已经重新唤醒了，别再拿它弹窗/播报去盖掉新一轮
        if (reqEpoch != EPOCH) {
            log("上一条结果已过期（期间有新唤醒），丢弃：" + action);
            return;
        }

        // 没唤醒就不出声：电视里的说话、厨房的动静都不该换来一句「没听清」
        if ("no-wake".equals(via)) {
            // 这条不是给我们的（多数是 KWS 不可用时的兜底路径），卡片保持原样，
            // 由唤醒超时 / 兜底计时器负责收 —— 这里不能 hide，否则会掐掉正在等多轮回答的卡片。
            return;
        }

        if (text.isEmpty()) {
            speakFail(reply.isEmpty() ? "没听清，再说一遍" : reply, "没识别到内容", "");
            return;
        }

        // 多轮澄清：反问一句，并把免喊窗口拉长，老人直接回答“第二个”就行
        if ("clarify".equals(action)) {
            // 反问之后老人会直接回答“第二个”，免喊窗口从现在重新计时。
            // 窗口统一 5.5 秒（不再用服务端 30 秒的 clarify_listen_ms）：
            // 之前卡片要挂 30 秒才收，老人以为「怎么还不走」。
            wakeAt = System.currentTimeMillis();
            wakeWindow = WAKE_WINDOW_MS;
            armWakeTimeout();
            // 反问期间屏幕可能已经超时熄了，重新点亮，否则老人看不到「你说的是哪一个」
            try {
                if (!isScreenOn(this) || isLocked(this)) wakeScreen(this, false);
            } catch (Throwable ignored) {
            }
            // 统一时长：到点由 wakeTimeout 收（不再长挂等老人回答）
            Overlay.show(this, reply.isEmpty() ? "你是想看哪一个？" : reply, text);
            speak(reply);
            return;
        }

        // 纯播报类：只出声 + 弹层，不动画面（也不需要 FongMi 在跑）
        if ("wake_only".equals(action)) {
            // 只喊了唤醒词：像小度一样应一声「我在」，然后把窗口重新拉满，
            // 老人听完这句再慢慢说要干什么（播报期间收音被屏蔽的那段会由超时任务顺延）
            Overlay.show(this, reply.isEmpty() ? "我在" : reply, "请说指令");
            speak(reply.isEmpty() ? "我在" : reply);
            wakeAt = System.currentTimeMillis();
            wakeWindow = WAKE_WINDOW_MS;
            armWakeTimeout();
            return;
        }
        if ("dismiss".equals(action)) {
            // 老人明确说「没事了」：这是本轮真正结束 —— 立刻清窗口、收卡片。
            // 说完「好」就不再听了：下一句必须重新喊唤醒词。
            wakeAt = 0;
            wakeWindow = WAKE_WINDOW_MS;
            ui.removeCallbacks(wakeTimeout);
            ui.removeCallbacks(ackTask);
            Overlay.show(this, reply.isEmpty() ? "好" : reply, text);
            speak(reply.isEmpty() ? "好" : reply);
            // wakeAt 已清零（不再听），卡片由 closeAfterSpeech 在播完后收
            Overlay.closeAfterSpeech();
            return;
        }
        if ("none".equals(action)) {
            if (!reply.isEmpty()) {
                // 「没找到XXX」之后老人十有八九会立刻换个说法再说一遍。
                // 这里不能按「本轮结束」处理：卡片要保持住、窗口也要重开，
                // 否则他补的那句话根本收不到（以前的表现就是「说没找到，再说就没反应」）。
                Overlay.show(this, reply, text);
                speak(reply);
                if (!"no-wake".equals(via)) {
                    wakeAt = System.currentTimeMillis();
                    wakeWindow = WAKE_WINDOW_MS;
                    armWakeTimeout();
                }
            } else {
                Overlay.hideNow();
            }
            return;
        }

        // 执行前就关掉免唤醒窗口：影视一起来就会出声，之后任何窗口内收到的
        // 都只是电视对白，会被当成新指令（"乱回复"的主要来源）。
        // 服务端说还要继续听（例如它又追问了一句）也只在统一窗口内听，不放大到 30 秒。
        if (srvListen > 0) {
            // 服务端说还要继续听：但窗口统一封顶在 WAKE_WINDOW_MS（5.5 秒），
            // 不能让 30 秒那种长窗口再溜进来 —— 卡片挂太久就是用户说的「很久才消失」。
            wakeAt = System.currentTimeMillis();
            wakeWindow = Math.min(srvListen, WAKE_WINDOW_MS);
            armWakeTimeout();
        } else {
            wakeAt = 0;
            wakeWindow = WAKE_WINDOW_MS;
            ui.removeCallbacks(wakeTimeout);
        }
        // 执行类：文字等语音起播再出（字声同步）；播完由 closeAfterSpeech 收
        Overlay.show(this, reply.isEmpty() ? text : reply, text);
        // 「先回应，再执行」：立刻播报，别等端口探测/拉起影视那几秒才出声。
        // 老人听到「换到CCTV-1」就知道听到了，而不是盯着没反应的屏幕等。
        speak(reply.isEmpty() ? text : reply);
        // 执行阶段不再屏蔽收音：免唤醒窗口已经关掉了（wakeAt=0），
        // 这段时间只有重新喊「小团小团」才会再收话，不会再捡到电视声。
        // 只清自己这一轮的 handling：期间若已重新唤醒，新一轮的标志不能动。
        if (handlingEpoch == reqEpoch) {
            handling = false;
            handlingEpoch = -1;
        }
        final Context ctx0 = this;
        final JSONObject jobj = j;
        final SharedPreferences sp0 = sp;
        final int myEpoch = EPOCH;
        EXEC_QUEUE.submit(new Runnable() {
            @Override
            public void run() {
                if (myEpoch != EPOCH) {
                    log("新唤醒打断了上一条操作，跳过执行");
                    return;
                }
                try {
                    exec(ctx0, jobj, sp0, myEpoch, false);
                } catch (Exception e) {
                    log("执行失败: " + e);
                } finally {
                    // 本轮操作已执行完 → 收起卡片，本轮结束。
                    // 但回复语可能还在播，等它说完再收（否则卡片先没了、声音还在响，
                    // 老人会以为还有下一轮）。最多等 8 秒，避免长句把卡片挂太久。
                    // 被新唤醒打断（EPOCH 变了）时不收：那张卡片是新的一轮，收了就把新对话掐了。
                    if (myEpoch == EPOCH) Overlay.closeAfterSpeech();
                }
            }
        });
    }

    /**
     * 异常时既出声又弹层，让老人知道发生了什么。
     *
     * 用统一的 show + wakeTimeout：说「再说一遍」之后老人会马上重复一遍，
     * 5.5 秒的窗口够他开口；超时卡片自动收，不会长挂。
     */
    private void speakFail(String say, String sub, String detail) {
        STATUS = "监听中（等唤醒词）";
        Overlay.show(this, say, detail == null || detail.isEmpty() ? sub : detail);
        speak(say);
        // 报错后重新给一个窗口：老人通常会立刻再说一遍，不该逼他重新喊唤醒词
        wakeAt = System.currentTimeMillis();
        wakeWindow = WAKE_WINDOW_MS;
        armWakeTimeout();
    }

    /**
     * 通用步骤执行器。
     * APK 只认 6 种原语，所有业务逻辑（频道、片名解析、纠错词、播报语）都在服务端。
     * 以后加台、换源、改说法，只改服务端 rules.json，APK 不用重装。
     */
    static void exec(Context ctx, JSONObject j, SharedPreferences p) throws Exception {
        exec(ctx, j, p, EPOCH, true);   // 测试按钮：没在 handle 里先播过，结尾补播
    }

    /**
     * @param myEpoch 发起时的代次；执行途中若 EPOCH 变了（老人又喊了一声），
     *                立刻放弃剩下的步骤 —— 老人的新话优先。
     */
    static void exec(Context ctx, JSONObject j, SharedPreferences p, int myEpoch,
                     boolean speakAtEnd) throws Exception {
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
                    || "cast".equals(op0) || "open".equals(op0) || "back".equals(op0)
                    || "tap".equals(op0)) {
                needTv = true;
                break;
            }
        }
        int port = needTv ? port(ctx, p) : 0;
        boolean launched = false;
        // 执行等待动画：端口探测最坏 2.5 秒、拉起影视再等 7 秒，这段时间屏幕上
        // 必须有个"在动"的东西，否则老人以为卡死了（用户反馈"像是卡了"）。
        // 只在真正会等的路径上播，毫秒级完成的步骤闪一下反而更糟。
        if (needTv && port <= 0 && ctx instanceof VoiceService) {
            Overlay.working(ctx, "正在打开", "稍等一下啊");
        }
        if (needTv && port <= 0) {
            // 影视被系统回收时不能把指令丢掉：拉起后等端口就绪，再把步骤重放一遍
            log("影视没就绪，拉起后等它");
            if (ctx instanceof VoiceService && speakAtEnd) {
                // 只有测试按钮会走到这里（handle 里已经先播过回复语了）。
                // 这里再 speak 会 FLUSH 掉上一句，老人听到"话说一半断了"。
                ((VoiceService) ctx).speak("播放软件没开，我先开一下");
            }
            if (ctx instanceof VoiceService) {
                // 等端口最多 7 秒：卡片切成带省略号的「正在打开」，别只留一行静态文字
                Overlay.working(ctx, "正在打开影视", "稍等一下啊");
            }
            bringFront(ctx);
            launched = true;
            for (int i = 0; i < 14 && port <= 0; i++) {
                if (myEpoch != EPOCH) {
                    log("等影视时被新唤醒打断");
                    return;
                }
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
            if (myEpoch != EPOCH) {
                log("步骤被新唤醒打断（第 " + (i + 1) + " 步）");
                return;
            }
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
                case "tap":
                    // 点一下视频画面：播放器还没起来时用它把播放器唤出来。
                    // 老人看到的是"详情页一张卡片"，点一下才会真正起播。
                    key(port, "ok");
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
        // handle() 里已经在执行前播过了（先回应再执行）；只有测试按钮走这里补播。
        if (speakAtEnd && ctx instanceof VoiceService) ((VoiceService) ctx).speak(reply);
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
                        // 走到这里说明网关音色没拿到（合成失败/网络问题），只能用系统 TTS。
                        // 记一条日志：用户反馈「有时声音不对」时能对上时间点。
                        log("网关音色不可用，回退系统TTS：" + text);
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
            // 10 秒：服务端合成失败会重试 2 次（每次可能 1.5 秒），6 秒会把重试截断，
            // 截断后只能退回系统 TTS（音色不对）。现在字声同步，等一会儿也只是转省略号。
            byte[] body = httpGetBytes(url, 10000);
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
        return play(f, true);
    }

    /**
     * @param hold true 时按播放时长屏蔽收音（防止自己的声音被当成指令）；
     *             false 用于「我在」这类极短应答，不能挡住老人接着说的指令。
     */
    private boolean play(File f, boolean hold) {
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
            if (hold) {
                quietUntil = System.currentTimeMillis() + Math.max(1400, ms + 450);
                Overlay.noteSpeech(quietUntil);
            }
            // 播完的那一刻告诉对话层：卡片从这时起才算「播报完毕」，再留尾巴才收起。
            final MediaPlayer cur = mp;
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    if (m == cur) Overlay.noteSpeechEnded();
                }
            });
            mp.start();
            Overlay.startSpeech();      // 字声同步：语音真的响了，文字才开始浮现
            return true;
        } catch (Exception e) {
            log("播报失败: " + e);
            return false;
        }
    }

    /** 网关不通时的兜底（系统 TTS，音色不如小度）。 */
    private void fallbackTts(String s) {
        fallbackTts(s, true);
    }

    private void fallbackTts(String s, boolean hold) {
        if (tts == null || s == null || s.isEmpty()) return;
        try {
            if (hold) {
                quietUntil = System.currentTimeMillis() + 700 + s.length() * 240L;
                Overlay.noteSpeech(quietUntil);
            }
            tts.speak(s, TextToSpeech.QUEUE_FLUSH, null, "vr");
            // 系统 TTS 播完也要告诉对话层（否则兜底路径卡片可能不等播完就收）
            try {
                tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                    @Override public void onStart(String id) { }
                    @Override public void onDone(String id) {
                        if ("vr".equals(id)) Overlay.noteSpeechEnded();
                    }
                    @Override public void onError(String id) { }
                });
            } catch (Throwable ignored) {
            }
            Overlay.startSpeech();      // 兜底音色也保持字声同步
        } catch (Exception ignored) {
        }
    }

    /** 读 FongMi 的 /media，压缩成 {state,title,position,duration} 并 URL 编码。 */
    private static String tvState(int port) {
        String body = httpGet("http://127.0.0.1:" + port + "/media", 900);
        if (body.isEmpty()) return "";
        try {
            JSONObject o = new JSONObject(body);
            // FongMi 在没有播放器时返回 {}：这时不能报 state=0（会被理解成"暂停中"），
            // 要明确告诉服务端"播放器还没起来"。老人在详情页看到一张卡片、
            // 说"开始播放"没反应，就是这里把情况报错了。
            boolean hasPlayer = o.has("state") || o.has("url") || o.has("title");
            JSONObject st = new JSONObject();
            st.put("player", hasPlayer);                    // 播放器是否存在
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
     * 只读缓存，坚决不扫端口。
     *
     * 上报电视状态只是为了给模型补上下文，全扫一次最坏 2.5 秒，
     * 不该让老人为这个多等。真正要驱动影视时由 exec() 走 port(...) 去探测。
     */
    static int portCached() {
        if (cachedPort > 0 && System.currentTimeMillis() - cachedAt < 60000) return cachedPort;
        return 0;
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

    /** 取前 n 个元素的中位数（不改原数组）。 */
    private static double medianOf(double[] a, int n) {
        if (n <= 0) return 0.012;
        double[] t = new double[n];
        System.arraycopy(a, 0, t, 0, n);
        java.util.Arrays.sort(t);
        return t[n / 2];
    }

    /** 取 |x - med| 的中位数，再乘 1.4826 作为标准差估计（MAD）。 */
    private static double medianOfAbsDev(double[] a, int n, double med) {
        if (n <= 0) return 0.004;
        double[] t = new double[n];
        for (int i = 0; i < n; i++) t[i] = Math.abs(a[i] - med);
        java.util.Arrays.sort(t);
        return t[n / 2];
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
