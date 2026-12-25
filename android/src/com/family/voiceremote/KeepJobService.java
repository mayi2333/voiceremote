package com.family.voiceremote;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 定时任务守护：JobScheduler 由系统托管，进程被杀后系统还会按周期把它叫起来。
 *
 * 复活路径之一（另外：AlarmManager 看门狗、通知监听守护、解锁广播）。
 * 国产 ROM 的「清理」通常只杀进程 + 清 AlarmManager 闹钟，JobScheduler 的作业
 * 因为记在系统里，往往还能按周期唤醒 —— 多一条路就多一分「清完还能喊醒」的把握。
 * 最小周期 15 分钟（系统对周期任务的硬限制）。
 */
public class KeepJobService extends JobService {

    private static final int JOB_ID = 7101;
    private static final long PERIOD_MS = 15 * 60 * 1000L;

    @Override
    public boolean onStartJob(JobParameters params) {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (sp.getBoolean("enabled", true) && sp.getBoolean("autostart", true)) {
                if (!VoiceService.alive()) {
                    VoiceService.log("定时任务守护：服务不在了，拉起来");
                    VoiceService.kick(getApplicationContext(), "定时任务");
                }
            }
        } catch (Throwable ignored) {
        }
        // 不需要后台线程，直接算完成；下次由系统按周期再叫
        jobFinished(params, false);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }

    /** 排周期任务（幂等：已经在排队就不要重复排）。 */
    static void schedule(Context ctx) {
        if (Build.VERSION.SDK_INT < 24) return;   // minSdk 24，这里只是保险
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            // 关键：JobScheduler 用同一个 jobId 再 schedule 一次会「重置」周期计时。
            // 看门狗每 60 秒会调到这里一次，如果无脑重排，15 分钟的周期永远走不完，
            // 这个守护任务就永远不会触发。所以先查一下是不是已经在队列里。
            if (Build.VERSION.SDK_INT >= 24) {
                JobInfo cur = js.getPendingJob(JOB_ID);
                if (cur != null) {
                    // 已经排上了。但如果周期不对（老版本排的 / 被系统改写），补一次。
                    if (cur.getIntervalMillis() == PERIOD_MS) return;
                    js.cancel(JOB_ID);
                }
            }
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx.getApplicationContext(), KeepJobService.class));
            b.setPeriodic(PERIOD_MS);
            b.setPersisted(true);
            b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE);
            js.schedule(b.build());
        } catch (Throwable ignored) {
        }
    }

    /** 取消（用户关掉语音控制时）。 */
    static void cancel(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
        } catch (Throwable ignored) {
        }
    }
}
