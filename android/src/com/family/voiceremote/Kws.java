package com.family.voiceremote;

import android.content.Context;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.QnnConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;

/**
 * 本地唤醒词识别（KWS）：只在设备上判断“有没有喊小团小团”，不上传音频。
 *
 * 模型：sherpa-onnx-kws-zipformer-wenetspeech-3.3M（3.3M 参数，约 4.6MB）
 * 关键词：x iǎo t uán x iǎo t uán @小团小团
 *
 * 初始化失败时 ready=false，上层自动退回“整段上传由服务端判断”的老路径，
 * 保证任何机型上都不会因为模型问题导致完全不响应。
 */
final class Kws {

    private KeywordSpotter spotter;
    private boolean ready;
    private String lastError = "";

    boolean isReady() {
        return ready;
    }

    String lastError() {
        return lastError;
    }

    /** 首次运行把 assets 里的模型复制到私有目录（KWS 需要真实文件路径）。 */
    boolean init(Context ctx) {
        if (ready) return true;
        try {
            File dir = new File(ctx.getFilesDir(), "kws");
            if (!dir.exists() && !dir.mkdirs()) {
                lastError = "无法创建模型目录";
                return false;
            }
            File enc = new File(dir, "encoder.int8.onnx");
            File dec = new File(dir, "decoder.onnx");
            File joi = new File(dir, "joiner.int8.onnx");
            File tok = new File(dir, "tokens.txt");
            File kws = new File(dir, "keywords.txt");
            copyAsset(ctx, "kws/encoder.int8.onnx", enc);
            copyAsset(ctx, "kws/decoder.onnx", dec);
            copyAsset(ctx, "kws/joiner.int8.onnx", joi);
            copyAsset(ctx, "kws/tokens.txt", tok);
            copyAsset(ctx, "kws/keywords.txt", kws);

            OnlineTransducerModelConfig tr = new OnlineTransducerModelConfig(
                    enc.getAbsolutePath(), dec.getAbsolutePath(), joi.getAbsolutePath(), new QnnConfig());
            OnlineModelConfig mc = new OnlineModelConfig();
            mc.setTransducer(tr);
            mc.setTokens(tok.getAbsolutePath());
            mc.setNumThreads(1);
            mc.setModelType("zipformer2");
            mc.setProvider("cpu");
            mc.setDebug(false);

            KeywordSpotterConfig cfg = new KeywordSpotterConfig();
            cfg.setFeatConfig(new FeatureConfig(16000, 80, 0.0f));
            cfg.setModelConfig(mc);
            cfg.setKeywordsFile(kws.getAbsolutePath());
            cfg.setKeywordsScore(1.0f);
            cfg.setKeywordsThreshold(0.15f);
            cfg.setNumTrailingBlanks(1);

            spotter = new KeywordSpotter(null, cfg);
            ready = true;
            VoiceService.log("唤醒词模型已加载");
        } catch (Throwable t) {
            ready = false;
            lastError = String.valueOf(t);
            VoiceService.log("唤醒词模型不可用，改用服务端判断: " + t);
        }
        return ready;
    }

    /** 对一段 16k 单声道音频做唤醒词检测；命中返回 true。 */
    boolean hit(float[] samples) {
        if (!ready || spotter == null || samples == null || samples.length < 4800) return false;
        OnlineStream st = null;
        try {
            st = spotter.createStream("");
            // Java API 是 acceptWaveform(样本, 采样率)，与 Python 相反
            // 按 100ms 分块喂，每块解完立即取结果 —— 这是实测能命中的方式
            int chunk = 1600;
            for (int i = 0; i < samples.length; i += chunk) {
                int end = Math.min(i + chunk, samples.length);
                float[] part = new float[end - i];
                System.arraycopy(samples, i, part, 0, end - i);
                st.acceptWaveform(part, 16000);
                while (spotter.isReady(st)) {
                    spotter.decode(st);
                }
                KeywordSpotterResult r = spotter.getResult(st);
                String k = r == null ? "" : r.getKeyword();
                if (k != null && !k.isEmpty()) {
                    return true;
                }
            }
            // 补 0.6 秒尾静音，让最后一个字收敛
            st.acceptWaveform(new float[9600], 16000);
            st.inputFinished();
            while (spotter.isReady(st)) {
                spotter.decode(st);
            }
            KeywordSpotterResult r = spotter.getResult(st);
            String k = r == null ? "" : r.getKeyword();
            return k != null && !k.isEmpty();
        } catch (Throwable t) {
            return false;
        } finally {
            if (st != null) {
                try {
                    st.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void copyAsset(Context ctx, String name, File dst) throws Exception {
        if (dst.exists() && dst.length() > 0) return;
        InputStream in = ctx.getAssets().open(name);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        in.close();
        FileOutputStream out = new FileOutputStream(dst);
        out.write(bo.toByteArray());
        out.flush();
        out.close();
    }
}
