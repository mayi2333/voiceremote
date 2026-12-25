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
    private OnlineStream stream;          // 常驻流：连续喂音频，不用等整句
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
            // 阈值从 0.15 降到 0.10：老人说方言时「小团」常发成「小谭/小端」，
            // 叠词还可能只喊一半。宁可稍微灵敏一点（后面还有 ASR 复核），
            // 也不要让老人喊十遍没反应 —— 误触发最多是回一句「我在」，代价很小。
            cfg.setKeywordsThreshold(0.10f);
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

    /**
     * 流式唤醒：常驻一个 OnlineStream，每来一小块音频就喂进去。
     *
     * 旧的 hit() 是「攒够一段再整体检测」，必须等端点分割出完整一句话，
     * 电视一直响时永远分割不出来，表现为「在播放界面喊小团没反应」。
     * 改成常驻流以后，喊完立刻命中，且不受电视声音影响。
     */
    boolean feed(float[] samples) {
        if (!ready || spotter == null || samples == null || samples.length == 0) return false;
        try {
            if (stream == null) stream = spotter.createStream("");
            int chunk = 1600;  // 100ms
            for (int i = 0; i < samples.length; i += chunk) {
                int end = Math.min(i + chunk, samples.length);
                float[] part = new float[end - i];
                System.arraycopy(samples, i, part, 0, end - i);
                stream.acceptWaveform(part, 16000);
                while (spotter.isReady(stream)) {
                    spotter.decode(stream);
                }
                KeywordSpotterResult r = spotter.getResult(stream);
                String k = r == null ? "" : r.getKeyword();
                if (k != null && !k.isEmpty()) {
                    reset();
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            reset();
            return false;
        }
    }

    /** 命中后丢掉旧流，避免同一个词反复触发。 */
    void reset() {
        if (stream != null) {
            try {
                stream.release();
            } catch (Throwable ignored) {
            }
            stream = null;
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
