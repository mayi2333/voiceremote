#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""本地 TTS 实验室 —— 所有音色实验都在 PC 上跑，不碰服务器。

服务器只是个 3GB 的 LXC，还要同时扛 ASR、大模型网关和路由；
以前我把 55 个音色扫描 + 4 个候选模型轮着加载放在服务器上，直接把内存吃满了。
从这以后：重计算在本地，服务器只收几十 KB 的成品 wav。

用法：
    python tools/local_tts_lab.py scan          # 扫全部中文女声，按与晓晓的相似度排序
    python tools/local_tts_lab.py sample 31 28  # 只合成指定 sid 的对比样本
    python tools/local_tts_lab.py bench 31      # 测单句合成耗时（本地 vs 服务器）

模型缓存：tools/local/models/{tts3,tts2}（已 gitignore）
输出目录：tools/local/out
"""
import argparse
import json
import os
import sys
import time
import wave

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODELS = os.path.join(ROOT, "tools", "local", "models")
OUT = os.path.join(ROOT, "tools", "local", "out")
KOKORO_DIR = os.path.join(MODELS, "tts3")
ZHLL_DIR = os.path.join(MODELS, "tts2")
REF_WAV = os.path.join(MODELS, "voice_samples", "xiaoxiao_ref.wav")

# 女声 sid 范围（Kokoro v1.1-zh 的 zf_ 系列），男声 58~102
FEMALE_SIDS = list(range(3, 58))
PROBE_TEXT = "没找到蜡笔小新，您再说一遍呗"


# ---------------------------------------------------------------- 音频基础
def read_wav(path):
    with wave.open(path, "rb") as w:
        sr, n, ch = w.getframerate(), w.getnframes(), w.getnchannels()
        d = np.frombuffer(w.readframes(n), dtype=np.int16).astype(np.float32) / 32768.0
    if ch == 2:
        d = d.reshape(-1, 2).mean(axis=1)
    return sr, d


def write_wav(path, sr, d):
    pcm = np.clip(d, -1.0, 1.0)
    pcm = (pcm * 32767).astype(np.int16)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())


def spec_env(sr, d, nb=40):
    """40 段对数频带包络（dB，去均值）。和 server/asr_server.py 里的实现保持一致。"""
    d = d / (np.abs(d).max() + 1e-9) * 0.9
    seg = d[int(sr * 0.08):]
    n, hop = 2048, 512
    if len(seg) < n:
        seg = np.pad(seg, (0, n - len(seg)))
    acc = np.zeros(n // 2 + 1)
    cnt = 0
    for i in range(0, max(1, len(seg) - n), hop):
        acc += np.abs(np.fft.rfft(seg[i:i + n] * np.hanning(n)))
        cnt += 1
    spec = acc / max(1, cnt)
    fr = np.fft.rfftfreq(n, 1 / sr)
    edges = np.geomspace(80, min(7600, sr / 2 * 0.95), nb + 1)
    v = []
    for i in range(nb):
        m = (fr >= edges[i]) & (fr < edges[i + 1])
        v.append(spec[m].mean() if m.any() else 1e-9)
    v = np.array(v) + 1e-9
    lg = 20 * np.log10(v)
    return lg - lg.mean()


def f0_hz(sr, d):
    """自相关估计基频：晓晓 253Hz，这是挑音色的第一道筛子。"""
    d = d - d.mean()
    if len(d) > sr * 2:
        d = d[: sr * 2]
    ac = np.correlate(d, d, mode="full")[len(d) - 1:]
    lo, hi = int(sr / 500), int(sr / 60)
    if hi >= len(ac):
        hi = len(ac) - 1
    peak = lo + int(np.argmax(ac[lo:hi]))
    return sr / peak if peak else 0.0


def eq_apply(sr, d, tgt):
    """把 d 的频谱包络向参考音色对齐（增益匹配），返回新波形。"""
    if tgt is None or len(d) < 2048:
        return d
    src = spec_env(sr, d)
    n = len(d)
    D = np.fft.rfft(d)
    fr = np.fft.rfftfreq(n, 1 / sr)
    edges = np.geomspace(80, min(7600, sr / 2 * 0.95), len(tgt) + 1)
    gain = np.zeros(len(fr))
    for i in range(len(tgt)):
        m = (fr >= edges[i]) & (fr < edges[i + 1])
        if m.any():
            gain[m] = tgt[i] - src[i]
    out = np.fft.irfft(D * (10 ** (gain / 20.0)), n=n)
    peak = float(np.abs(out).max()) + 1e-9
    if peak > 0.99:
        out = out / peak * 0.95
    return out.astype(np.float32)


def dist_db(a, b):
    return float(np.sqrt(((a - b) ** 2).mean()))


# ---------------------------------------------------------------- 引擎
_eng = {}


def kokoro():
    if "k" in _eng:
        return _eng["k"]
    import sherpa_onnx as so

    def need(p):
        if not os.path.isfile(p) or os.path.getsize(p) < 100:
            raise SystemExit("缺少模型文件：%s\n先跑 python tools/local_tts_lab.py pull" % p)

    for f in ("model.onnx", "voices.bin", "tokens.txt", "lexicon-zh.txt"):
        need(os.path.join(KOKORO_DIR, f))
    t0 = time.time()
    cfg = so.OfflineTtsConfig(
        model=so.OfflineTtsModelConfig(
            kokoro=so.OfflineTtsKokoroModelConfig(
                model=os.path.join(KOKORO_DIR, "model.onnx"),
                voices=os.path.join(KOKORO_DIR, "voices.bin"),
                tokens=os.path.join(KOKORO_DIR, "tokens.txt"),
                lexicon=os.path.join(KOKORO_DIR, "lexicon-zh.txt"),
                lang="zh"),
            num_threads=4, debug=False),
        max_num_sentences=1)
    _eng["k"] = so.OfflineTts(cfg)
    print("[kokoro] ready %.2fs (num_threads=4)" % (time.time() - t0), flush=True)
    return _eng["k"]


def zhll():
    if "z" in _eng:
        return _eng["z"]
    import sherpa_onnx as so

    cfg = so.OfflineTtsConfig(
        model=so.OfflineTtsModelConfig(
            vits=so.OfflineTtsVitsModelConfig(
                model=os.path.join(ZHLL_DIR, "model.onnx"),
                lexicon=os.path.join(ZHLL_DIR, "lexicon.txt"),
                tokens=os.path.join(ZHLL_DIR, "tokens.txt")),
            num_threads=4),
        max_num_sentences=1)
    _eng["z"] = so.OfflineTts(cfg)
    print("[zh-ll] ready", flush=True)
    return _eng["z"]


def synth(text, sid=25, speed=1.15, eq=True):
    t0 = time.time()
    a = kokoro().generate(text, sid=sid, speed=speed)
    gen = time.time() - t0
    sr, d = a.sample_rate, np.array(a.samples, dtype=np.float32)
    raw_d = d
    if eq:
        t1 = time.time()
        d = eq_apply(sr, d, ref_env())
        eq_ms = (time.time() - t1) * 1000
    else:
        eq_ms = 0
    return sr, d, gen, eq_ms, raw_d


_ref = {"env": None}


def ref_env():
    if _ref["env"] is None:
        if not os.path.isfile(REF_WAV):
            print("[warn] 参考音色缺失：%s" % REF_WAV, flush=True)
            return None
        sr, d = read_wav(REF_WAV)
        _ref["env"] = spec_env(sr, d)
        print("[ref] %s sr=%d dur=%.2fs f0=%.0fHz" % (
            os.path.basename(REF_WAV), sr, len(d) / sr, f0_hz(sr, d)), flush=True)
    return _ref["env"]


# ---------------------------------------------------------------- 命令
def cmd_scan(args):
    """扫女声，按「基频接近 + 频谱接近」排序。纯本地，几十分钟也只在 PC 上耗。"""
    tgt = ref_env()
    rows = []
    for sid in FEMALE_SIDS:
        try:
            sr, d, gen, _, raw = synth(PROBE_TEXT, sid, args.speed, eq=False)
        except Exception as e:  # noqa: BLE001
            print("sid=%d 失败 %r" % (sid, e), flush=True)
            continue
        f = f0_hz(sr, d)
        dd = dist_db(spec_env(sr, raw), tgt) if tgt is not None else 0
        rows.append({"sid": sid, "f0": round(f, 1), "dist_db": round(dd, 2),
                     "gen_s": round(gen, 2)})
        print("sid=%2d f0=%6.1fHz dist=%.2fdB gen=%.2fs" % (sid, f, dd, gen), flush=True)
    rows.sort(key=lambda r: (abs(r["f0"] - 253) / 253 * 1.0 + r["dist_db"] / 4.0))
    os.makedirs(OUT, exist_ok=True)
    p = os.path.join(OUT, "scan.json")
    json.dump(rows, open(p, "w"), ensure_ascii=False, indent=1)
    print("\n==== 综合排序（基频权重 1.0 / 频谱权重 0.25）====")
    for r in rows[:12]:
        print("  sid=%2d  f0=%6.1f  频谱差=%.2fdB" % (r["sid"], r["f0"], r["dist_db"]))
    print("明细：%s" % p)


def cmd_sample(args):
    """给指定 sid 生成 raw / eq 两版样本，直接给人听。"""
    tgt = ref_env()
    for sid in args.sids:
        sr, d, gen, eq_ms, raw = synth(PROBE_TEXT, sid, args.speed, eq=not args.no_eq)
        base = os.path.join(OUT, "kokoro%d" % sid)
        write_wav(base + "_raw.wav", sr, raw)
        print("sid=%d 原始  gen=%.2fs  频谱差=%.2fdB" % (
            sid, gen, dist_db(spec_env(sr, raw), tgt) if tgt is not None else 0), flush=True)
        if not args.no_eq:
            write_wav(base + "_eq.wav", sr, d)
            print("sid=%d 校准  eq=%.0fms    频谱差=%.2fdB  -> %s_eq.wav" % (
                sid, eq_ms, dist_db(spec_env(sr, d), tgt) if tgt is not None else 0, base),
                flush=True)
        else:
            print("sid=%d -> %s_raw.wav" % (sid, base), flush=True)


def cmd_bench(args):
    """同一句话，本地 vs 服务器 的耗时对比（服务器数字请人工抄一遍）。"""
    texts = ["没找到蜡笔小新，您再说一遍呗", "好嘞，我这就给您放", "声音大点"]
    print("本机 num_threads=4：")
    for t in texts:
        sr, d, gen, eq_ms, _ = synth(t, args.sid, args.speed, eq=True)
        print("  %-22s 合成 %.2fs  EQ %.0fms  音频 %.2fs" % (t, gen, eq_ms, len(d) / sr),
              flush=True)
    t0 = time.time()
    a = zhll().generate(texts[0], sid=0, speed=1.0)
    print("  zh-ll 备胎 %.2fs" % (time.time() - t0), flush=True)


def cmd_pull(args):
    """从服务器拉模型（只有首次需要，或者服务器上换了模型）。"""
    sys.path.insert(0, ROOT)
    from deploy.gw import conn

    c = conn()
    s = c.open_sftp()
    jobs = [
        ("/opt/voiceremote/data/tts3", ["model.onnx", "voices.bin", "tokens.txt",
                                        "lexicon-zh.txt"]),
        ("/opt/voiceremote/data/tts2", ["model.onnx", "tokens.txt", "lexicon.txt"]),
    ]
    for rd, files in jobs:
        dn = os.path.join(MODELS, os.path.basename(rd))
        os.makedirs(dn, exist_ok=True)
        for f in files:
            lp = os.path.join(dn, f)
            rs = s.stat(rd + "/" + f).st_size
            if os.path.isfile(lp) and os.path.getsize(lp) == rs:
                continue
            t0 = time.time()
            s.get(rd + "/" + f, lp)
            print("%s/%s %.0fMB %.1fs" % (os.path.basename(rd), f, rs / 1e6,
                                          time.time() - t0), flush=True)
    os.makedirs(os.path.join(MODELS, "voice_samples"), exist_ok=True)
    for a in s.listdir_attr("/opt/voiceremote/data/voice_samples"):
        lp = os.path.join(MODELS, "voice_samples", a.filename)
        if os.path.isfile(lp) and os.path.getsize(lp) == a.st_size:
            continue
        s.get("/opt/voiceremote/data/voice_samples/" + a.filename, lp)
    s.close()
    c.close()
    print("拉取完成")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["scan", "sample", "bench", "pull"])
    ap.add_argument("sids", nargs="*", type=int, default=[])
    ap.add_argument("--speed", type=float, default=1.15)
    ap.add_argument("--sid", type=int, default=25)
    ap.add_argument("--no-eq", action="store_true")
    args = ap.parse_args()
    if args.cmd == "scan":
        cmd_scan(args)
    elif args.cmd == "sample":
        args.sids = args.sids or [31, 28, 25]
        cmd_sample(args)
    elif args.cmd == "bench":
        cmd_bench(args)
    else:
        cmd_pull(args)


if __name__ == "__main__":
    main()
