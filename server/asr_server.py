#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
老人电视语音遥控 - 服务端（网关 192.168.1.204:3070）

链路：音频 -> ASR(sherpa-onnx/SenseVoice) -> 意图(拼音规则优先/大模型兜底)
      -> 解析成可直接播放的 m3u8（直播查频道表，点播查采集接口）
闺蜜机拿到 url 后直接 /action?do=push&url= 播放，无需点搜索结果。
"""
import collections
import difflib
import hashlib
import io
import json
import os
import random
import re
import socket
import struct
import threading
import time
import urllib.parse
import urllib.request
import wave
from concurrent.futures import ThreadPoolExecutor, as_completed
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import numpy as np
from pypinyin import lazy_pinyin

import rules

MODEL_DIR = os.environ.get("ASR_MODEL_DIR", "/model")
LLM_BASE = os.environ.get("LLM_BASE", "http://127.0.0.1:3065/v1").rstrip("/")
LLM_KEY = os.environ.get("LLM_KEY", "")
# 走网关上的模型映射 voiceremote-llm（独立通道，真实模型名不对服务层暴露）
LLM_MODEL = os.environ.get("LLM_MODEL", "voiceremote-llm")
# 备用通道：主通道配额用尽（429）时自动切换，配额按上游账号算，换一家就能用
LLM_FALLBACK = [m.strip() for m in
                os.environ.get("LLM_FALLBACK", "deepseek-v4.1-flash").split(",") if m.strip()]
ASR_THREADS = int(os.environ.get("ASR_THREADS", "2"))
PORT = int(os.environ.get("PORT", "3070"))
DATA_DIR = os.environ.get("DATA_DIR", "/data")
SR = 16000
UA = {"User-Agent": "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36"}

# ---------------------------------------------------------------- ASR
_recognizer = None
_asr_lock = threading.Lock()
_asr_ready = False


def build_asr():
    global _recognizer, _asr_ready
    try:
        import sherpa_onnx
    except Exception as e:  # noqa: BLE001
        print("[asr] import failed: %r" % (e,), flush=True)
        return
    model = os.path.join(MODEL_DIR, "model.int8.onnx")
    tokens = os.path.join(MODEL_DIR, "tokens.txt")
    if not (os.path.exists(model) and os.path.exists(tokens)):
        print("[asr] model missing in %s" % MODEL_DIR, flush=True)
        return
    t0 = time.time()
    try:
        _recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=model, tokens=tokens, num_threads=ASR_THREADS,
            language="zh", use_itn=True, debug=False)
        _asr_ready = True
        print("[asr] ready %.1fs threads=%d" % (time.time() - t0, ASR_THREADS), flush=True)
    except Exception as e:  # noqa: BLE001
        print("[asr] init failed: %r" % (e,), flush=True)


def resample(a, sr_from, sr_to):
    if sr_from == sr_to or a.size == 0:
        return a
    n = int(round(a.size * sr_to / float(sr_from)))
    if n <= 0:
        return a
    xp = np.arange(a.size, dtype=np.float64) / float(sr_from)
    x = np.arange(n, dtype=np.float64) / float(sr_to)
    return np.interp(x, xp, a).astype(np.float32)


def decode_audio(body):
    """WAV 或裸 PCM16(16k 单声道) -> float32 16k 单声道。"""
    if body[:4] == b"RIFF":
        w = wave.open(io.BytesIO(body))
        sr, ch, sw = w.getframerate(), w.getnchannels(), w.getsampwidth()
        raw = w.readframes(w.getnframes())
        if sw == 2:
            a = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
        elif sw == 4:
            a = np.frombuffer(raw, dtype="<i4").astype(np.float32) / 2147483648.0
        elif sw == 1:
            a = (np.frombuffer(raw, dtype="u1").astype(np.float32) - 128.0) / 128.0
        else:
            raise ValueError("bad sample width %d" % sw)
        if ch == 2:
            a = a.reshape(-1, 2).mean(axis=1)
    else:
        sr = SR
        a = np.frombuffer(body, dtype="<i2").astype(np.float32) / 32768.0
    return resample(a, sr, SR)


def asr(audio):
    if not _asr_ready or _recognizer is None:
        return ""
    with _asr_lock:
        s = _recognizer.create_stream()
        s.accept_waveform(SR, audio)
        _recognizer.decode_stream(s)
        return (s.result.text or "").strip()


# ---------------------------------------------------------------- 拼音归一
_PUNC = re.compile(r"[\s，。、？！,.?!~…\-—_:：;；\"'“”‘’()（）\[\]【】]+")


def clean_text(t):
    return _PUNC.sub("", t or "")


def fuzzy_syl(s):
    s = s.lower()
    s = s.replace("zh", "z").replace("ch", "c").replace("sh", "s")
    if s.endswith("ng"):
        s = s[:-2] + "n"
    return s.replace("f", "h").replace("l", "n")


def fuzzy_py(t):
    out = []
    for ch in clean_text(t):
        if "\u4e00" <= ch <= "\u9fff":
            py = lazy_pinyin(ch, errors="ignore")
            if py:
                out.append(fuzzy_syl(py[0]))
    return "".join(out)


def sim(a, b):
    if not a or not b:
        return 0.0
    r = difflib.SequenceMatcher(None, a, b).ratio()
    if a in b or b in a:
        r = max(r, 0.55 + 0.45 * min(len(a), len(b)) / float(max(len(a), len(b))))
    return r


# ---------------------------------------------------------------- 意图

_CN_NUM = {"一": "1", "二": "2", "三": "3", "四": "4", "五": "5", "六": "6", "七": "7",
           "八": "8", "九": "9", "十": "10", "十一": "11", "十二": "12", "十三": "13",
           "十四": "14", "十五": "15", "十六": "16", "十七": "17", "十八": "18",
           "十九": "19", "二十": "20"}

_SATELLITE = ["湖南", "浙江", "江苏", "东方", "上海", "北京", "安徽", "山东", "广东", "深圳",
              "湖北", "河南", "河北", "四川", "重庆", "辽宁", "吉林", "黑龙江", "陕西", "甘肃",
              "宁夏", "青海", "新疆", "西藏", "云南", "贵州", "广西", "江西", "福建", "山西",
              "内蒙古", "天津", "东南", "海峡", "兵团", "延边", "厦门", "南方", "大湾区"]

_CCTV_RE = re.compile(r"(?:中央|央视|cctv)[\s\-]*([一二三四五六七八九十0-9]{1,3})[\s]*(?:台|套|频道)?")
_EP_RE = re.compile(r"第?([一二三四五六七八九十0-9]{1,3})[集话期]")


_LIVE_WORDS = ("电视", "直播", "电视台", "央视", "中央台", "卫视", "频道")


def looks_live(tgt):
    """判断“看XX”里的 XX 是不是在说直播，而不是片名。"""
    return any(w in tgt for w in _LIVE_WORDS) or tgt.endswith("台")


def parse_channel(text):
    t = clean_text(text).lower()
    m = _CCTV_RE.search(t)
    if m:
        n = _CN_NUM.get(m.group(1)) or m.group(1)
        return "CCTV-%s" % n
    for s in _SATELLITE:
        if s in t:
            return s + "卫视" if not s.endswith("卫视") else s
    return None


_LEAD = re.compile(
    r"^(?:我)?(?:想|要|想看|想听|帮我|给我)?"
    r"(?:播放|收看|看看|放放|找找|搜搜|换到|打开|看|放|播|搜|找|来)?"
    r"(?:一下|一个|一部|个|部|点|点儿|下)?(?:那个|这个)?")


def strip_lead(text):
    t = re.sub(r"^(?:小度小度|小度|你好|喂|哎)", "", clean_text(text))
    # 复合动词（"播放哆啦A梦"）要连着剥两轮："播"剥完还剩"放哆啦A梦"，
    # 那样会拿"放哆啦A梦"去搜片名，回一句「没找到放哆啦A梦」。
    for _ in range(3):
        new = _LEAD.sub("", t, count=1)
        if new == t:
            break
        t = new
    # 去掉集数后缀："父母爱情第5集" -> "父母爱情"
    t = _EP_RE.sub("", t)
    t = re.sub(r"(?:吧|嘛|噻|啊|呀|哦|咯|哈|咧|呢|得了|的)$", "", t)
    return t.strip()


def parse_episode(text):
    m = _EP_RE.search(clean_text(text))
    if not m:
        return 0
    v = _CN_NUM.get(m.group(1)) or m.group(1)
    try:
        n = int(v)
        return n if 1 <= n <= 200 else 0
    except ValueError:
        return 0


LLM_SYS = (
    "你是电视语音遥控的意图解析器。用户是老人，说方言，语音识别可能有错别字、方言词、口头语。"
    "你会同时看到「电视当前状态」和「用户原话」，必须结合状态判断真实意图。"
    "听不出明确意图时（例如「那个东西」「整一下子」「嗯嗯啊啊」这类含糊话），必须返回 none，绝对不要猜。"
    "只输出一个JSON对象，不要解释，不要代码块。"
    "action 只能是: play,pause,next,prev,volume_up,volume_down,mute,open_live,next_channel,"
    "live_channel,search_vod,resume_last,recommend,dismiss,back,home,none。"
    "recommend 用于老人说想看某一类（打仗的/农村的/搞笑的/年代剧/破案的…）而不是具体片名时，"
    "此时 target 填类型关键词（如 战争、农村、喜剧、年代、古装、谍战），不要编一个具体片名。"
    '例：老人说「我想看打仗的电视剧」→ {"action":"recommend","target":"战争"}；'
    '老人说「有没有讲农村的」→ {"action":"recommend","target":"农村"}；'
    '老人说「放个搞笑的」→ {"action":"recommend","target":"喜剧"}。'
    '绝不能把「打仗的电视剧」「农村的」当成片名放进 search_vod 的 target。' 
    "关键区分（必须按状态判断，不要猜）："
    "- play：继续播当前这个节目。当状态里 now_playing 非空（有在播或暂停中的内容）时用它。"
    "- resume_last：当前没有任何在播内容，用户想接着上次看的节目往下看。"
    "  仅当 now_playing 为空且 last_watch 非空时用它。"
    "- 若 now_playing 和 last_watch 都为空，而用户说继续播放，返回 none。"
    "live_channel 的 target 给频道名(如 CCTV-1、湖北卫视)；search_vod 的 target 给片名或关键词；其余 target 为空。"
    # reply：自己写一句口语回复，像小度那样自然。不许套模板、不许报「好的收到」这种机器腔。
    "再给一个 reply 字段：用老人听得懂的大白话，把「你理解到了什么、接下来干什么」说一句，"
    "不超过 18 个字，不要标点符号堆砌，不要「正在为您」这类书面语。"
    "举例：老人说「播放哆啦A梦」→ reply 可以是「放哆啦A梦，稍等啊」；"
    "说「太吵了」→「声音关小点」；说「我不想看这个」→「那我换一个」；"
    "说「这个打仗的电视剧」→「找个打仗的，看看这个行不行」。"
    "action 为 none 时 reply 留空。"
    '示例: {"action":"play","target":"","reply":"接着放"}'
)
_ACTIONS = {"play", "pause", "next", "prev", "volume_up", "volume_down", "mute", "open_live",
            "next_channel", "live_channel", "search_vod", "resume_last", "recommend",
            "dismiss", "back", "home", "none"}

# 这些动作天生有歧义（取决于电视当前状态），必须交给模型结合上下文判断
AMBIGUOUS = {"play"}


# 大模型路由状态：按模型记失败次数与冷却时间。
# 主通道配额用尽（429）或持续超时后，进入指数退避冷却（30s→60s→…→600s），
# 期间直接走备用通道，不让每句话都先白等主通道 6 秒。
_llm_route = {"last_good": "", "fails": {}, "cool_until": {},
              "primary_probe_at": 0.0, "lock": threading.Lock()}


def _llm_order():
    """挑模型顺序。

    核心目标是「快」：老人说完话最多能忍 1~2 秒。
      - 上次成功的通道优先（通常就是能用的那条）；
      - 主通道如果最近一直失败，就每 5 分钟才探一次（半开），别让每一句都先白等它超时；
      - 冷却中的排到最后；全在冷却也还是按最早结束的试，别直接放弃。
    """
    models = [LLM_MODEL] + [m for m in LLM_FALLBACK if m != LLM_MODEL]
    now = time.time()
    with _llm_route["lock"]:
        lg = _llm_route.get("last_good")
        probe = _llm_route.get("primary_probe_at", 0)
        order = list(models)
        # 上次成功的是备用，且还没到探活时间：让备用先上，主通道排后面
        if lg and lg != LLM_MODEL and now < probe:
            order.remove(lg)
            order.insert(0, lg)
        healthy = [m for m in order if _llm_route["cool_until"].get(m, 0) <= now]
        cooling = [m for m in order if _llm_route["cool_until"].get(m, 0) > now]
        cooling.sort(key=lambda m: _llm_route["cool_until"].get(m, 0))
        return healthy + cooling


def _llm_mark_fail(model, err):
    now = time.time()
    with _llm_route["lock"]:
        n = _llm_route["fails"].get(model, 0) + 1
        _llm_route["fails"][model] = n
        is_quota = getattr(err, "code", None) == 429
        # 429 是配额用尽，冷却长一点；其它错（超时/连接）先短冷却，避免每句都白等
        base = 120 if is_quota else 20
        cool = min(600, base * (2 ** (n - 1)))
        _llm_route["cool_until"][model] = now + cool
        if model == LLM_MODEL:
            # 主通道刚失败：5 分钟内别再让它排在前面，直接用上次能用的备用
            _llm_route["primary_probe_at"] = now + 300
        if _llm_route.get("last_good") == model:
            _llm_route["last_good"] = ""


def _llm_mark_ok(model):
    with _llm_route["lock"]:
        _llm_route["last_good"] = model
        _llm_route["fails"][model] = 0
        _llm_route["cool_until"][model] = 0.0


def _llm_chat(payload, timeout=6, count_fail=True):
    """统一的大模型调用：健康通道优先，失败自动切备用，按模型退避冷却 + 故障计数。

    之前每个调用点各写一遍 urlopen + 各自的 except：配额用尽（429）时所有请求都打在
    同一个死通道上，每次都白等失败，而且只有 llm_intent 会计数告警。
    现在统一走这里：单次总耗时受 timeout 约束（切换后剩余预算不够就不再试），
    成功清零计数；全部失败才计数并告警。

    count_fail=False 用于开机预热：那种失败不该触发「大模型不可用」的运维告警
    （那时候还没有任何老人真实请求）。
    """
    if not LLM_KEY:
        return None
    deadline = time.time() + timeout + 3.5     # 给备用通道留够一次完整请求的预算
    last_err = None
    for model in _llm_order():
        left = deadline - time.time()
        if left < 0.6:
            break
        # 刚失败过的通道（还在退避里）给更短的超时：它大概率还是不通，
        # 别让老人每句话都先白等 6 秒。
        with _llm_route["lock"]:
            failed_before = _llm_route["fails"].get(model, 0) > 0
        per = min(timeout, left)
        if failed_before:
            per = min(per, 2.5)
        body = json.dumps(dict(payload, model=model)).encode()
        req = urllib.request.Request(
            LLM_BASE + "/chat/completions", data=body,
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + LLM_KEY})
        try:
            with urllib.request.urlopen(req, timeout=per) as r:
                data = json.loads(r.read().decode("utf-8", "replace"))
            if model != _llm_route.get("last_good") and model != LLM_MODEL:
                print("[llm] fallback -> %s" % model, flush=True)
            _llm_mark_ok(model)
            if count_fail:
                _note_llm_ok()
            return data
        except Exception as e:  # noqa: BLE001
            last_err = e
            print("[llm] %s err %r" % (model, e), flush=True)
            _llm_mark_fail(model, e)
            continue
    if count_fail:
        _note_llm_fail(last_err)
    return None


def llm_intent(text, ctx=None):
    if not LLM_KEY:
        return None
    user = text
    if ctx:
        user = "电视当前状态：%s\n用户原话：%s" % (
            json.dumps(ctx, ensure_ascii=False), text)
    # 注意：deepseek-v4.1-flash 是推理模型，会先输出 reasoning_content。
    # 之前 max_tokens=80 全被推理吃光，content 永远是空串 —— 大模型连上了却从不产出结果，
    # 这就是"感觉没用上大模型"的真正原因。给足 800 并优先读 content、空了再从 reasoning 里捞。
    payload = {"temperature": 0, "max_tokens": 800,
               "messages": [{"role": "system", "content": LLM_SYS},
                            {"role": "user", "content": user}]}
    try:
        data = _llm_chat(payload, 6)
        if not data:
            return None
        msg = data["choices"][0]["message"]
        c = (msg.get("content") or "").strip()
        if not c:
            # 兜底：推理模型的 JSON 可能只出现在 reasoning_content 里
            c = (msg.get("reasoning_content") or "").strip()
        c = c.replace("```json", "").replace("```", "").strip()
        m = re.search(r"\{.*\}", c, re.S)
        if not m:
            return None
        j = json.loads(m.group(0))
        act = (j.get("action") or "").strip()
        if act not in _ACTIONS:
            # 模型偶尔直接回中文动作名（"播放"）：能映射就映射，别整句丢掉。
            # 以前这里直接 return None，等于把模型结果全扔了 —— 用户反馈
            # 「完全不能和原生小度比、像是用代码写死的」就是这个原因。
            act = _ACTION_ALIAS.get(act, "")
            if act not in _ACTIONS:
                print("[llm] bad action %r" % (j.get("action"),), flush=True)
                return None
        reply = (j.get("reply") or "").strip()
        # 回复语只做长度与字符收敛，不改写内容（改写会重新变成"机器腔"）
        reply = re.sub(r"[「」\"“”]", "", reply)[:24]
        return {"action": act, "target": (j.get("target") or "").strip(),
                "reply": reply, "conf": 0.75}
    except Exception as e:  # noqa: BLE001
        print("[llm] err %r" % (e,), flush=True)
        return None


# 模型偶尔输出中文动作名，映射回枚举
_ACTION_ALIAS = {
    "播放": "play", "暂停": "pause", "下一集": "next", "上一集": "prev",
    "声音大": "volume_up", "声音小": "volume_down", "音量加大": "volume_up",
    "音量减小": "volume_down", "静音": "mute", "关闭声音": "mute",
    "看直播": "open_live", "换台": "next_channel", "搜索": "search_vod",
    "找片": "search_vod", "点播": "search_vod", "推荐": "recommend",
    "继续上次": "resume_last", "返回": "back", "主页": "home", "取消": "dismiss",
}


# ---------------------------------------------------------------- 多轮澄清
# 意图不明确时（片名像好几部、或只知道大概），先反问一句，再按老人的回答落定。
# 记忆按设备保存，90 秒内有效（比端上 30 秒的收音窗口长，避免老人慢半拍回答时上下文已过期）；
# 回答可以是“第二个”“后面那个”“就是它”，
# 拿不准时交给大模型在候选项里挑。
_pending = {}
# 必须比 clarify_listen_ms（默认 30 秒）长：端上会一直收音到 30 秒，
# 如果这里 25 秒就过期，老人在第 26~30 秒回答时上下文没了，只能被回「没听清」。
PENDING_TTL = 90.0
_ORD_NUM = {"一": 0, "1": 0, "二": 1, "2": 1, "两": 1, "三": 2, "3": 2}

# 纯粹的语气/应答声，语义上什么也没说。它们绝不能：
#   ① 当成"选了某一项"（"哦"曾被打到 0.55+，直接开播《白鹿原》）
#   ② 当成片名去搜（"嗯"→"没找到嗯"）
#   ③ 打断正在进行的澄清（老人只是应了一声，还没回答）
_ACK_NOISE = {
    "嗯", "嗯嗯", "嗯哼", "哦", "哦哦", "噢", "啊", "啊啊", "呀", "哎", "唉", "诶",
    "吧", "呢", "哈", "嘿", "呃", "额", "嗷", "喔", "哦豁", "哎哟", "哎呀", "啧啧",
    "嗯啊", "啊哦", "哦耶", "嘿哈", "嗯呢", "嗯哪", "哎哎", "啊啊啊",
}
# 只认“整句就是在挑第几个”，避免“看中央一台”里的“一”被当成选项序号
_SHORT_ORD = re.compile(
    r"^(?:就|选|看|要|是|就要|就选|就要第|就看)?第?([一二三两123])(?:个|部|台|集|条)?(?:吧|呢|啊)?$")
_DENY_RE = re.compile(r"^(不是|不对|不要|不看|错了|都不|算了|不用|取消|换一个|换一部|不要这个|没对)")
# 反问之后老人说「随便/都行/你看着办」——这是"你替我挑一个"，不是新指令
_ANY_RE = re.compile(r"随便|都行|都可以|你看着办|你定|你挑|哪个都|无所谓|你说了算")
_YES_RE = re.compile(r"^(对|是|是的|好啊|好|行|嗯|可以|要得|就这个|就是这个|没错|中)")


def _pending_set(client, options, kind, ep=0, movie=None):
    """记一次「待老人回答」的上下文。

    kind:
      - "vod"    : 候选是具体片子，等他选第几个
      - "genre"  : 候选是类型（战争/农村/…），等他挑一类
    movie 只在 kind="genre" 时用：他到底要电影还是电视剧。
    """
    if not client:
        return
    _pending[client] = {
        "options": [{"title": o["item"]["title"], "item": o["item"]} for o in options],
        "kind": kind, "ep": ep, "movie": movie, "ts": time.time(),
        "round": 1}


def _pending_get(client):
    p = _pending.get(client) if client else None
    if not p:
        return None
    if time.time() - p["ts"] > PENDING_TTL:
        _pending.pop(client, None)
        return None
    return p


# 老人说想看某类但没说清哪一部时，用这些类型去问第二轮
GENRE_TITLES = ["战争", "农村", "家庭", "年代", "古装", "谍战", "喜剧"]
_GENRE_WORD = {
    "战争": "打仗的", "农村": "农村的", "家庭": "家长里短的", "年代": "年代戏",
    "古装": "古装的", "谍战": "破案的", "喜剧": "搞笑的",
}


def _ask_genre(client, movie=None, ep=0):
    """不知道他想看什么时，先问类型（第二轮再问哪一部）。"""
    opts = [{"title": g, "item": {"title": g, "genre": g}} for g in GENRE_TITLES]
    _pending_set(client, opts, "genre", ep, movie=movie)
    return {"action": "clarify", "target": "", "options": GENRE_TITLES,
            "reply": "您想看哪一类？打仗的、农村的、还是搞笑的？",
            "via": "guide", "conf": 0.0, "woke": True}


def _pick_option(text, titles):
    """判断老人这句话是“选第几个 / 是 / 不是 / 直接说片名”。返回 (kind, index)。"""
    if not titles:
        return "none", -1
    t = clean_text(text)
    if not t:
        return "none", -1
    # 单字语气词（哦/啊/吧/嗯/哎/呀/呃/嗯哼…）永远不是"选择"。
    # 之前它会被 sim() 打到 0.55 以上，于是「哦」被当成"选了农村"，
    # 直接开始放《白鹿原》—— 老人根本没说要什么，这就是典型的"乱回复"。
    if t in _ACK_NOISE:
        return "none", -1
    # 候选项是「类型」时，老人说的是"搞笑的/破案的/家长里短的"这类口语，
    # 拼音对不上"喜剧/谍战/家庭"，得先按别名归一再比。
    if titles and titles[0] in GENRE_TITLES:
        g = _genre_of(t)
        if g and g in titles:
            return "pick", titles.index(g)
    if _DENY_RE.match(t):
        return "deny", -1
    if _ANY_RE.search(t):
        # 「随便放一个」：反问已经把候选收窄到这两部，替老人挑第一部即可
        return "any", 0
    m = _SHORT_ORD.match(t)
    if m:
        i = _ORD_NUM.get(m.group(1), -1)
        return ("pick", i) if 0 <= i < len(titles) else ("none", -1)
    if len(t) <= 6 and _YES_RE.match(t):
        return "yes", 0
    best, bi, bs = "pick", -1, 0.0
    for i, title in enumerate(titles):
        ct = clean_text(title)
        c = max(sim(t, ct), sim(fuzzy_py(t), fuzzy_py(ct)))
        if ct and (ct in t or t in ct):
            c = max(c, 0.92)
        if c > bs:
            best, bi, bs = "pick", i, c
    if bs >= 0.55:
        return best, bi
    # 不是回答，而是新指令（“看中央一台”）时不能硬选一项
    if parse_channel(t) or len(t) > 12:
        return "none", -1
    # 回答太口语（“那个讲农村的”）：让模型在候选项里挑
    li = llm_choose(t, titles)
    if li >= 0:
        return "pick", li
    return "none", -1


def llm_choose(text, titles):
    """回答太口语（“那个讲农村的”）时，让模型在候选项里指一个。"""
    if not LLM_KEY or not titles:
        return -1
    opts = "；".join("%d.%s" % (i + 1, t) for i, t in enumerate(titles))
    sys_p = ("用户在回答电视遥控的追问。候选节目：" + opts +
             "。只输出JSON：{\"pick\":序号}，序号从1开始；完全对不上就输出{\"pick\":0}。不要解释。")
    try:
        data = _llm_chat({"temperature": 0, "max_tokens": 400,
                          "messages": [{"role": "system", "content": sys_p},
                                       {"role": "user", "content": text}]}, 8)
        if not data:
            return -1
        msg2 = data["choices"][0]["message"]
        c = (msg2.get("content") or "").strip()
        if not c:
            c = (msg2.get("reasoning_content") or "").strip()
        m = re.search(r"\{\s*\"pick\"\s*:\s*(\d+)\s*\}", c)
        if not m:
            m = re.search(r"\d+", c)
            return (int(m.group(0)) - 1) if m else -1
        i = int(m.group(1)) - 1
        return i if 0 <= i < len(titles) else -1
    except Exception as e:  # noqa: BLE001
        print("[llm] choose err %r" % (e,), flush=True)
        return -1


def llm_guide(text, ctx=None):
    """没听懂时，让模型自己组织一句追问。

    固定模板（"你是想换台，还是想看哪个节目"）听着像机器，
    让模型结合「电视在放什么」说一句人话，老人更容易接话。
    失败时返回空串，调用方退回固定文案。
    """
    if not LLM_KEY:
        return ""
    now = ((ctx or {}).get("now_playing") or {}).get("title") or ""
    last = ((ctx or {}).get("last_watch") or {}).get("title") or ""
    sys_p = ("你在帮老人的电视做语音遥控。老人刚才说的话你没听懂。"
             "请用不超过16个字的口语追问一句，帮他往下说。"
             "不要用书面语，不要列选项编号，不要出现「抱歉」「无法理解」。"
             "绝对不要提到任何具体节目名或频道名 —— 你并不知道他想看什么，猜错会更糟。"
             + ("现在电视在放：%s。" % now if now else "现在电视没在放。")
             + "只输出这一句话，不要解释。")
    try:
        # 实测同一句话模型要 1.5~3.0s，2s 会把大部分追问打回模板腔
        data = _llm_chat({"temperature": 0.4, "max_tokens": 400,
                          "messages": [{"role": "system", "content": sys_p},
                                       {"role": "user", "content": text}]}, 3.6)
        if not data:
            return ""
        s = (data["choices"][0]["message"]["content"] or "").strip()
        s = s.replace("\n", "").strip("\"「」'")
        if not s or len(s) > 24:
            return ""
        return s
    except Exception as e:  # noqa: BLE001
        print("[llm] guide err %r" % (e,), flush=True)
        return ""


# ---------------------------------------------------------------- 追问语池
# 现场调模型追问要 3 秒以上，老人等不起；改成开机预生成一批，命中时直接取。
_guide_pool = []
_guide_lock = threading.Lock()
_GUIDE_FALLBACK = [
    "您想看啥呀？慢慢说",
    "您是要看电视吧？想看哪个",
    "您再说一遍，我没听明白",
    "您想看什么节目呀？",
    "您是想调声音还是找节目？",
    "您慢慢说，我听着呢",
]


def warm_guides():
    """开机让模型生成一批口语追问，现场零延迟取用。失败就用内置的几句。

    顺带起一个副作用：它是开机后第一个真实的大模型请求，主通道能不能用
    在这里就知道了 —— 不能用就把 primary_probe_at 推到 5 分钟后，
    老人第一句话直接走备用，不用先白等 6 秒超时。
    """
    global _guide_pool
    items = []
    if LLM_KEY:
        sys_p = ("你在帮老人做电视语音遥控。请写8句不同的口语追问，每句不超过14个字，"
                 "用于没听清老人说话时请他再说一遍。要求：像家里人说话，不要书面语，"
                 "不要出现「抱歉」「无法理解」，不要提任何节目名或频道名。"
                 "每行一句，不要编号，不要解释。")
        try:
            data = _llm_chat({"temperature": 0.8, "max_tokens": 800,
                              "messages": [{"role": "system", "content": sys_p},
                                           {"role": "user", "content": "生成8句"}]}, 12,
                             count_fail=False)
            if not data:
                raise RuntimeError("no data")
            m0 = data["choices"][0]["message"]
            txt = (m0.get("content") or "") or (m0.get("reasoning_content") or "")
            for line in txt.splitlines():
                line = line.strip().strip('-·*0123456789.、 )）"\'「」')
                if 4 <= len(line) <= 20 and not re.search(r"节目名|频道名|抱歉|无法理解", line):
                    items.append(line)
        except Exception as e:  # noqa: BLE001
            print("[guide] warm err %r" % (e,), flush=True)
    if len(items) < 4:
        items = list(_GUIDE_FALLBACK)
    with _guide_lock:
        _guide_pool = items
    print("[guide] pool ready %d: %s" % (len(items), " | ".join(items[:3])), flush=True)


_guide_idx = 0


def next_guide():
    """取一句预生成的追问；轮换使用，避免每次都同一句。"""
    global _guide_idx
    with _guide_lock:
        pool = _guide_pool or _GUIDE_FALLBACK
        s = pool[_guide_idx % len(pool)]
        _guide_idx += 1
    return s


def _play_result(got):
    return {"action": "search_vod", "resolved": True, "url": got["url"], "title": got["title"],
            "word": got["title"], "site": got["api"], "vod_id": got.get("vod_id", ""),
            "flag": got.get("flag", ""), "ep_label": got["ep_label"],
            "ep_index": got["ep_index"], "ep_total": got["ep_total"],
            "position": got.get("position", -1),
            "direct": got["direct"], "reply": "放" + got["title"] + got["ep_label"]}


_wake_py_cache = {"ts": 0, "list": []}


def _wake_variant_py():
    """唤醒词变体的拼音，缓存 60 秒（rules.json 可能热改）。"""
    now = time.time()
    if now - _wake_py_cache["ts"] > 60:
        _wake_py_cache["list"] = [fuzzy_py(v) for v in rules.wake_variants()]
        _wake_py_cache["list"] = [p for p in _wake_py_cache["list"] if p]
        _wake_py_cache["ts"] = now
    return _wake_py_cache["list"]


def _wake_residue(t, thr=0.7):
    """整句仍然是「唤醒词写成别的字」。

    ASR 对生造叠词很不稳定：「小团小团」常被写成「小小小藤小团」「小小小陈小屯」。
    KWS 已经确认老人喊了唤醒词，所以这类短句只应答，绝不能当片名去搜。
    """
    if not t or len(t) > 6:
        return False
    upy = fuzzy_py(t)
    if not upy:
        return False
    # 明确的指令（"小点声""换台"）绝不能被误判成唤醒词走形
    for _, phrase in rules.command_phrases():
        if sim(upy, fuzzy_py(phrase)) >= 0.8:
            return False
    if parse_channel(t):
        return False
    return max((sim(upy, w) for w in _wake_variant_py()), default=0.0) >= thr


def intent(text, ctx=None, client=None, skip_wake=False):
    r = _intent(text, ctx, client, skip_wake)
    # 把「播放器在不在」带给 resolve：它据此决定发 control 还是点一下画面
    if isinstance(r, dict) and isinstance(ctx, dict):
        r["_player"] = ctx.get("player")
    return r


def _intent(text, ctx=None, client=None, skip_wake=False):
    if skip_wake:
        # 端上 KWS 已确认唤醒，音频里本来就听不到唤醒词，不能再要求前缀
        raw = clean_text(text)
        if rules.is_wake_only(raw):
            # 只喊了唤醒词：应一声，不做任何动作
            return {"action": "wake_only", "target": "",
                    "reply": rules.wake_ack() or rules.reply("wake_only"),
                    "via": "wake", "conf": 1.0, "woke": True}
        woke, just = True, False
        # 连喊两遍（"小团小团小团"）要全剥掉，只剥一次会剩个"小团"被当成"暂停"
        stripped, peeled = rules.strip_all_prefix(raw)
        if peeled > 0:
            raw = stripped
        # 端上播的「我在」可能被麦克风收进这一段，不剥掉会被当成片名
        had_ack = bool(raw)
        raw = rules.strip_ack(raw)
        if had_ack and not raw:
            # 整段只有唤醒词和自己应答的回声：老人还没开口，保持安静等下一句
            return {"action": "none", "target": "", "reply": "",
                    "via": "ack-only", "conf": 0.0, "woke": True}
        # 整句还是唤醒词的走形（"小小小藤小团"）：只应答，别去搜片名
        if not raw or _wake_residue(raw):
            return {"action": "wake_only", "target": "",
                    "reply": rules.wake_ack() or rules.reply("wake_only"),
                    "via": "wake", "conf": 1.0, "woke": True}
    else:
        raw, woke, just = rules.strip_wake(clean_text(text), client)
    if not woke:
        # 没喊唤醒词：不出声、不动画面，只记一条低频日志
        return {"action": "none", "target": "", "reply": "", "via": "no-wake",
                "conf": 0.0, "woke": False}
    if just and not raw:
        # 只喊了唤醒词：像小度一样应一声，不做任何动作
        return {"action": "wake_only", "target": "",
                "reply": rules.wake_ack() or rules.reply("wake_only"),
                "via": "wake", "conf": 1.0, "woke": True}
    raw = rules.apply_corrections(raw)
    if not raw:
        return {"action": "none", "target": "", "reply": rules.reply("asr_empty"),
                "via": "empty", "conf": 0.0, "woke": True}

    # 语气词/应答声（"嗯""哦""啊""吧"）：什么也没说。
    #   不设 pending、不当片名、不进澄清选择 —— 直接闭嘴。
    #   以前"哦"会命中「选类型」把《白鹿原》放出来，老人一脸懵。
    if clean_text(raw) in _ACK_NOISE:
        return {"action": "none", "target": "", "reply": "",
                "via": "noise", "conf": 0.0, "woke": True}

    # 多轮澄清：上一轮刚问过“是哪一个”，这句话就是回答
    p = _pending_get(client)
    if p and raw:
        # 老人重新喊了唤醒词时，回答里会带着“小团小团”，先剥掉
        ans = rules.strip_wake(raw, None)[0] or raw
        # “声音大点”“换台”这类明确指令是新指令，不能当成选项回答
        upy2 = fuzzy_py(ans)
        cmd_conf = 0.0
        for _, phrase in rules.command_phrases():
            cmd_conf = max(cmd_conf, sim(upy2, fuzzy_py(phrase)))
        is_new_cmd = cmd_conf >= 0.7 or bool(parse_channel(ans))
        # 「第一个」对「下一个」有 0.77 的拼音相似度，会被误判成换集指令，
        # 结果跳过了澄清选择。有 pending 时，"选第几个/随便/是/不是"这类回答
        # 必须先按回答处理，不能被模糊的指令相似度抢走。
        if is_new_cmd and _SHORT_ORD.match(clean_text(ans)):
            is_new_cmd = False
        kind, idx = ("none", -1) if is_new_cmd else _pick_option(
            ans, [o["title"] for o in p["options"]])
        if kind in ("pick", "yes", "any"):
            if kind == "any":
                idx = 0
            elif kind == "yes":
                idx = 0
            # 上一轮问的是「想看哪一类」：这一轮挑中的是类型，去推荐池取一部
            if p.get("kind") == "genre":
                gname = p["options"][idx]["title"]
                _pending.pop(client, None)
                got = recommend_pick(bool(p.get("movie")), gname, p.get("ep") or 0)
                if got:
                    save_last_watch(got)
                    out = _play_result(got)
                    out.update({"via": "clarify-genre", "conf": 1.0, "woke": True,
                                "reply": "给你放" + got["title"]})
                    return out
                return {"action": "none", "target": "", "reply": rules.reply("recommend_none"),
                        "via": "clarify-genre", "conf": 0.0, "woke": True}
            _pending.pop(client, None)
            item = p["options"][idx]["item"]
            got = _materialize(item, p.get("ep") or 0)
            if got:
                save_last_watch(got)
                out = _play_result(got)
                out.update({"via": "clarify", "conf": 1.0, "woke": True})
                return out
            # 选中了但片源临时取不到：必须在这里收尾，不能掉下去把「第二个」当片名搜
            return {"action": "none", "target": "",
                    "reply": "这个暂时放不了，您换一个说",
                    "via": "clarify-fail", "conf": 0.0, "woke": True}
        elif kind == "deny":
            # 「不是这个」：别把会话直接掐断，继续问 —— 换成问类型，第二轮再定
            return _ask_genre(client, p.get("movie"), p.get("ep") or 0)
        else:
            # 回答既不是选项也不是明确指令：保留上下文继续追问，
            # 不要一断了之（之前这里直接 pop 掉，会话就没了）
            np_ = (ctx or {}).get("now_playing") or {}
            playing = bool(np_.get("title")) and not np_.get("paused")
            if not playing:
                return {"action": "clarify", "target": "",
                        "options": [o["title"] for o in p["options"]],
                        "reply": next_guide(), "via": "guide", "conf": 0.0, "woke": True}
            # 电视正在播、老人这句又不像回答：多半是电视里的对白被收进来了。
            # 绝不能把这句话当片名去搜（那是「乱回复」），安静收掉并对齐到本轮结束。
            _pending.pop(client, None)
            return {"action": "none", "target": "", "reply": "",
                    "via": "clarify-ignore", "conf": 0.0, "woke": True}

    raw = rules.channel_alias(raw)

    # ============================================================ 分流策略
    # 改造前：规则一层层拦截（频道→推荐→指令→片名→…），大模型排在最后，
    # 几乎永远轮不到。日志里 via=llm 是 0 条、via=rule 17 条、notfound 41 条、
    # guide 55 条 —— 表现就是「听不懂就反问」「不理解上下文」「不如原生小度」。
    #
    # 改造后：
    #   ① 快速通道（0 毫秒）：只走「确定性 100%」的两类 ——
    #      a) 明确说了频道名（"CCTV-1"/"湖北卫视"），这是查表不是理解；
    #      b) 整句就是短语表里的原词（"暂停"/"下一集"/"声音大点"），字符串完全相等。
    #      这两类完全不需要理解力，走规则既快又准，还能断网兜底。
    #   ② 其余全部交给大模型：片名、方言、含糊话、多轮指代、上下文判断。
    #      模型 1.2~2.5 秒出结果，比"规则猜错再反问"快得多，也聪明得多。
    #   ③ 模型不可用（没配 key / 全通道挂掉）时，才回落到原来的规则链路。
    fast = _fast_lane(raw, ctx, client)
    if fast is not None:
        return fast

    m = llm_intent(raw, ctx)
    if m and m["action"] != "none":
        return _from_llm(m, raw, ctx)

    # 模型说 none（或不可用）：走规则兜底。下面这段是原来的规则链路，
    # 保留它是为了「大模型挂了也能用」，不是主路径。
    return _rule_fallback(raw, ctx, client)


def _fast_lane(raw, ctx, client):
    """0 毫秒的确定性通道：精确频道名 + 整句命中短语表。"""
    # 频道名是查表，不是理解。但要先排除「看新闻」这类要靠模型的含糊说法。
    ch = parse_channel(raw)
    if ch and len(raw) <= 12:
        return {"action": "live_channel", "target": ch,
                "reply": "换到" + ch.replace("CCTV-", "中央").replace("卫视", ""),
                "via": "fast-lane", "conf": 1.0}

    # 整句完全等于短语表里的词（去掉标点后逐字相等），不存在理解歧义
    t = clean_text(raw).strip("。！？，、.!?,")
    for action, phrase in rules.command_phrases():
        if t == phrase:
            if action in ("next", "prev") and ctx is not None and ctx.get("state_known"):
                np_ = ctx.get("now_playing") or {}
                if not np_.get("title"):
                    return {"action": "none", "target": "",
                            "reply": rules.reply("nothing_playing"),
                            "via": "fast-lane", "conf": 1.0}
            return {"action": action, "target": "",
                    "reply": _fast_reply(action), "via": "fast-lane", "conf": 1.0}
    return None


_FAST_REPLY = {
    "pause": "停了", "play": "接着放", "next": "下一集", "prev": "上一集",
    "volume_up": "声音大点", "volume_down": "声音小点", "mute": "静音了",
    "open_live": "看直播", "next_channel": "换台", "prev_channel": "上一个台",
    "home": "回主页", "back": "退出去", "dismiss": "好",
}


def _fast_reply(action):
    return _FAST_REPLY.get(action) or rules.reply(action)


def _from_llm(m, raw, ctx):
    """把模型结果转成内部结构；片名/类型/频道做最后一遍校验与归一。"""
    action = m["action"]
    target = (m.get("target") or "").strip()
    reply = (m.get("reply") or "").strip()

    # 模型把类型描述塞进 search_vod（"打仗的电视剧"）：改成 recommend，别拿去搜片名
    if action == "search_vod":
        g0 = _genre_of(target + " " + raw)
        if g0 and not re.search(r"第\s*\d+\s*集", raw):
            action, target = "recommend", g0

    # 频道名归一（模型可能回"中央一台"/"cctv1"）
    if action == "live_channel":
        ch = parse_channel(target or raw)
        if ch:
            target = ch
        elif not target:
            action = "open_live"

    if not reply:
        reply = rules.reply(action) if action not in ("search_vod", "recommend", "live_channel") else ""

    out = {"action": action, "target": target, "ep": parse_episode(raw),
           "reply": reply, "via": "llm", "conf": m.get("conf", 0.75), "woke": True}
    if action == "recommend":
        out["movie"] = bool(re.search(r"电影|片子|影片", raw))
        out["genre"] = _genre_of(target or raw)
        if not out["reply"]:
            out["reply"] = "找个好看的"
    if action == "search_vod" and not out["reply"]:
        out["reply"] = "找" + target if target else ""
    if action == "live_channel" and not out["reply"]:
        out["reply"] = "换到" + target
    if action == "resume_last" and not out["reply"]:
        out["reply"] = "接着上次的看"
    return out


def _rule_fallback(raw, ctx, client):
    """模型不可用时的规则兜底（保留原链路的核心分支，去掉会"猜错"的模糊匹配）。"""

    # 「推荐个电视剧」「随便放个电影」：老人不会挑片，由服务端选一部能播的
    rec = parse_recommend(raw)
    if rec:
        return {"action": "recommend", "target": "", "movie": rec["movie"],
                "genre": rec["genre"], "ep": parse_episode(raw),
                "reply": "找个好看的", "via": "rule", "conf": 0.9}

    ch = parse_channel(raw)
    if ch:
        return {"action": "live_channel", "target": ch, "reply": "换到" + ch, "via": "rule", "conf": 0.95}

    upy = fuzzy_py(raw)
    best, best_conf = None, 0.0
    for action, phrase in rules.command_phrases():
        c = sim(upy, fuzzy_py(phrase))
        if c > best_conf:
            best, best_conf = action, c

    # 「看下新闻」「看个新闻」→ 新闻联播（CCTV-1），别当片名去搜
    if re.search(r"新闻", raw) and len(raw) <= 8:
        return {"action": "live_channel", "target": "CCTV-1", "reply": "换到CCTV-1",
                "via": "rule", "conf": 0.9}

    # “看/放/播 + 片名”要先于模糊指令匹配：
    # “看亮剑”对“看电视”有 0.70，会被误判成开直播；“看父母爱情”对“回去”也有 0.56。
    # 只有指令本身几乎完全命中（“继续播放”“换台”=1.00）时才让指令优先。
    tgt = strip_lead(raw)
    wants = re.search(r"看|放|播|搜|找|来", raw)

    # 「把那个打仗的片子放一下」「有没有讲农村的电视剧」这类话里有描述词，
    # 根本不是片名。以前被下面的「动词+片名」分支直接当片名去搜，
    # 搜不到就回「没找到把那个打仗的片子放一下」—— 大模型一次都没被用上。
    # 判据：句子里出现"描述性"的虚词/类别词时，先让模型理解。
    # 描述性口语（不是片名）：先看能不能直接归到某个类型，能就零延迟走推荐；
    # 归不到再交给模型理解。规则已经很有把握（best_conf 高）时不动它。
    if _descriptive(raw) and best_conf < 0.85:
        g = _genre_of(raw)
        is_movie = bool(re.search(r"电影|片子|影片", raw))
        # 只说了「放个老电影」：类型不明但明确是电影，按电影推荐
        if g or is_movie:
            return {"action": "recommend", "target": "", "movie": is_movie,
                    "genre": g, "ep": parse_episode(raw), "reply": "找个好看的",
                    "via": "rule", "conf": 0.85}
        r = llm_intent(raw, ctx)
        if r and r["action"] != "none":
            out = {"action": r["action"], "target": r["target"], "ep": parse_episode(raw),
                   "reply": rules.reply(r["action"]), "via": "llm", "conf": r["conf"]}
            if r["action"] == "recommend":
                out["movie"] = bool(re.search(r"电影|片子|影片", raw))
                out["genre"] = _genre_of((r.get("target") or "") + raw)
                out["reply"] = "找个好看的"
            return out
        # 模型也没给出结论：这些词句不可能是片名，别去搜片，直接追问一句
        npd = (ctx or {}).get("now_playing") or {}
        if not (npd.get("title") and not npd.get("paused")):
            return _ask_genre(client, None, parse_episode(raw))
        return {"action": "none", "target": "", "reply": "", "via": "none", "conf": 0.0}

    if tgt and len(tgt) >= 2 and wants and best_conf < 0.95 and not looks_live(tgt):
        return {"action": "search_vod", "target": tgt, "ep": parse_episode(raw),
                "reply": "找" + tgt, "via": "rule", "conf": 0.7}

    # 「整一下子」「嗯一下」这类方言口头语会被模糊匹配成「小声点」，
    # 音量指令必须真提到声/音/大/小/静，否则直接作废。
    if best in ("volume_up", "volume_down", "mute") and not re.search(r"声|音|大|小|静", raw):
        best, best_conf = None, 0.0
    # 「嗯一下」对「暂停」也有 0.6+：暂停/继续必须真提到停/放/播/继续，否则作废
    if best in ("pause", "play") and not re.search(r"停|暂|放|播|继续|接着|开始|看吧|续|别", raw):
        best, best_conf = None, 0.0

    # 整句都是口头语：先追问，绝不能当片名去搜（"整一下子"）
    if _vague(raw):
        np0 = (ctx or {}).get("now_playing") or {}
        if not (np0.get("title") and not np0.get("paused")):
            return _ask_genre(client, None, parse_episode(raw))

    # 裸片名兜底：只在「整句看起来就是个片名」时搜，否则宁可反问。
    # 原来这里只排除了几个词，方言口头语（"整一下子""那个玩意"）照样会被当片名，
    # 于是天天回「没找到整一下子」（日志里 notfound 41 条多是这么来的）。
    # 模型可用时这句根本走不到这里；这里是断网/模型挂掉时的保守兜底：
    # 只接受 2~8 个汉字、且不含任何虚词/动词/方言口头语、且在片名库里出现过。
    if tgt and len(tgt) >= 2 and not wants and best_conf < 0.85 \
            and not looks_live(tgt) \
            and re.fullmatch(r"[\u4e00-\u9fa5A-Za-z0-9·：:]{2,12}", tgt or "") \
            and not re.search(r"声音|大点|小点|停|继续|换|台|主页|桌面|退出|没事|算了|"
                              r"那个|这个|东西|玩意|什么|咋|怎么|啥|整|弄|搞|嗯|哦|啊|呀|吧|"
                              r"看|放|播|搜|找|来|想|要|给|帮|我", raw):
        return {"action": "search_vod", "target": tgt, "ep": parse_episode(raw),
                "reply": "找" + tgt, "via": "title", "conf": 0.65}

    if best and best_conf >= 0.66:
        # 没在播任何东西时说「下一集/上一集」：别往空播放器发指令，
        # 否则影视会被拉起来停在一片黑，老人以为坏了。直接告诉他现在没在放。
        # state_known=False 表示 App 没能连上影视（端口没探到），此时不知道在放什么，
        # 不能当成「没在播」，否则刚启动时说「下一集」会被误回「现在没在放」。
        if best in ("next", "prev") and ctx is not None and ctx.get("state_known"):
            np_ = ctx.get("now_playing") or {}
            if not np_.get("title"):
                return {"action": "none", "target": "",
                        "reply": rules.reply("nothing_playing"),
                        "via": "rule", "conf": round(best_conf, 2)}
        if best in AMBIGUOUS and ctx is not None:
            # 有歧义：交给模型看"电视当前状态"再判（play 还是 resume_last）
            m = llm_intent(raw, ctx)
            if m and m["action"] in ("play", "resume_last", "none"):
                return {"action": m["action"], "target": "", "reply": rules.reply(m["action"]),
                        "via": "llm+ctx", "conf": 0.9}
        return {"action": best, "target": "", "reply": rules.reply(best),
                "via": "rule", "conf": round(best_conf, 2)}

    tgt = strip_lead(raw)
    if tgt and len(tgt) >= 2 and re.search(r"看|放|播|搜|找|来", raw):
        return {"action": "search_vod", "target": tgt, "ep": parse_episode(raw),
                "reply": "找" + tgt, "via": "rule", "conf": 0.7}

    # 只报了个片名（没有“看/放/播”），也不像任何指令：直接当搜索词。
    # 这类短句容易模糊命中“返回/暂停”（如“父母爱情”对“回去”有 0.57），
    # 也会被模型误当成“继续上次看的”，所以要在模型之前拦下来。
    # 方言口头语（整/弄/搞/嗯/哦/啊/吧/玩意）不能进片名兜底，否则会被当成片名去搜
    if 2 <= len(raw) <= 8 and best_conf < 0.85 \
            and re.fullmatch(r"[\u4e00-\u9fa5A-Za-z0-9·：:]{2,12}", raw or "") \
            and not re.search(r"那个|这个|东西|玩意|什么|咋|怎么|啥|声音|大点|小点|停|继续|换|台|主页|桌面|退出|没事|算了|整|弄|搞|嗯|哦|啊|呀|吧|看|放|播|搜|找|来|想|要|给|帮|我", raw):
        return {"action": "search_vod", "target": raw, "ep": parse_episode(raw),
                "reply": "找" + raw, "via": "title", "conf": 0.6}

    # 这里不再调大模型：_rule_fallback 就是「模型不可用」时的兜底，
    # 再调一次只会白等超时。所以直接按规则置信度决定。
    if best and best_conf >= 0.62:
        return {"action": best, "target": "", "reply": rules.reply(best),
                "via": "rule-low", "conf": round(best_conf, 2)}
    if len(raw) >= 3:
        # 完全没听懂：正在放电视时保持安静（多半是电视里的声音），
        # 没在放或暂停着才反问一句，引导老人说清楚
        np_ = (ctx or {}).get("now_playing") or {}
        playing = bool(np_.get("title")) and not np_.get("paused")
        if not playing:
            # 完全没听懂：不要只说一句「没听清」就完事，直接进第二轮问类型，
            # 老人只要挑一个「打仗的/农村的」就能落地 —— 这才是多轮对话。
            return _ask_genre(client, None, parse_episode(raw))
    return {"action": "none", "target": "", "reply": "", "via": "none", "conf": round(best_conf, 2)}


# ---------------------------------------------------------------- 直播频道表
LIVE_SOURCES = [
    "https://raw.githubusercontent.com/YueChan/Live/main/IPTV.m3u",
    "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u",
    "https://raw.githubusercontent.com/hujingguang/ChinaIPTV/main/cnTV_AutoUpdate.m3u8",
]
_channels = {"ts": 0, "list": [], "by_name": {}}
_ch_lock = threading.Lock()


def _norm_channel_name(name):
    n = clean_text(name)
    n = re.sub(r"(?i)\(?\d{3,4}p\)?", "", n)
    n = re.sub(r"\[.*?\]", "", n)
    n = n.replace("高清", "").replace("标清", "").replace("超清", "").replace("HD", "").replace("hd", "")
    m = re.search(r"(?i)cctv-?(\d{1,2})", n)
    if m:
        return "CCTV-%s" % m.group(1)
    m = re.search(r"(\d{1,2})", n)
    if "CCTV" in n.upper() and m:
        return "CCTV-%s" % m.group(1)
    return n


def _parse_m3u(txt):
    out = []
    cur = None
    for line in txt.splitlines():
        line = line.strip()
        if line.startswith("#EXTINF"):
            m = re.search(r",(.+)$", line)
            cur = m.group(1).strip() if m else None
        elif line and not line.startswith("#") and cur:
            if line.startswith("http"):
                out.append((cur, line))
            cur = None
    return out


def load_channels(force=False):
    with _ch_lock:
        if not force and _channels["list"] and time.time() - _channels["ts"] < 6 * 3600:
            return _channels["list"]
        by_name = {}
        for p in (os.path.join(DATA_DIR, "channels_local.txt"), os.path.join(DATA_DIR, "channels.txt")):
            if not os.path.exists(p):
                continue
            try:
                for line in open(p, encoding="utf-8", errors="replace"):
                    line = line.strip()
                    if not line or line.startswith("#"):
                        continue
                    parts = re.split(r"[,\t|]", line)
                    if len(parts) >= 2 and parts[1].startswith("http"):
                        by_name.setdefault(_norm_channel_name(parts[0]), parts[1].strip())
            except Exception as e:  # noqa: BLE001
                print("[live] local err %r" % (e,), flush=True)

        # 本地验证过的频道表已存在时，不再混入远端杂项（英文台名会让“换台”跳到不认识的地方）
        for url in ([] if len(by_name) >= 10 else LIVE_SOURCES):
            try:
                with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=8) as r:
                    txt = r.read().decode("utf-8", "replace")
                for name, u in _parse_m3u(txt):
                    k = _norm_channel_name(name)
                    if k and k not in by_name:
                        by_name[k] = u
            except Exception as e:  # noqa: BLE001
                print("[live] src err %s %r" % (url[:48], repr(e)[:80]), flush=True)

        lst = [{"name": k, "url": v} for k, v in by_name.items()]
        lst.sort(key=lambda x: (0 if x["name"].startswith("CCTV") else 1, x["name"]))
        _channels.update({"ts": time.time(), "list": lst, "by_name": by_name})
        print("[live] channels=%d" % len(lst), flush=True)
        return lst


_CCTV_KEY = re.compile(r"^CCTV-(\d{1,2})$")


def find_channel(q):
    """严格匹配：CCTV 按台号，卫视按省份名。宁可说找不到，也不能放错台。"""
    if not q:
        return None
    load_channels()
    by_name = _channels["by_name"]
    qn = _norm_channel_name(q)
    if qn in by_name:
        return {"name": qn, "url": by_name[qn]}
    m = _CCTV_KEY.match(qn)
    if m:
        k = "CCTV-%d" % int(m.group(1))
        if k in by_name:
            return {"name": k, "url": by_name[k]}
        return None
    base = qn.replace("卫视", "")
    if base:
        for name, url in by_name.items():
            if name.endswith("卫视") and name.replace("卫视", "") == base:
                return {"name": name, "url": url}
    return None


_live_state = {"name": "", "ts": 0}


def next_channel():
    lst = load_channels()
    if not lst:
        return None
    cur = _live_state.get("name")
    idx = 0
    for i, it in enumerate(lst):
        if it["name"] == cur:
            idx = (i + 1) % len(lst)
            break
    it = lst[idx]
    _live_state.update({"name": it["name"], "ts": time.time()})
    return it


# ---------------------------------------------------------------- 点播搜索
VOD_APIS = [
    ("modu", "https://caiji.moduapi.cc/api.php/provide/vod/"),
    ("apibdzy", "https://api.apibdzy.com/api.php/provide/vod/"),
    ("guangsu", "https://api.guangsuapi.com/api.php/provide/vod/"),
    ("ffzy", "https://api.ffzyapi.com/api.php/provide/vod/"),
]


def _api_search(name, base, kw, timeout=1.3):
    try:
        sep = "&" if "?" in base else "?"
        url = base + sep + "ac=videolist&wd=" + urllib.parse.quote(kw)
        with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=timeout) as r:
            data = json.loads(r.read().decode("utf-8", "replace"))
        out = []
        for it in (data.get("list") or [])[:12]:
            out.append({"api": name, "title": (it.get("vod_name") or "").strip(),
                        "vod_id": str(it.get("vod_id") or "").strip(),
                        "play": it.get("vod_play_url") or "",
                        "play_from": it.get("vod_play_from") or "",
                        "remarks": it.get("vod_remarks") or ""})
        return out
    except Exception:  # noqa: BLE001
        return []


def _episodes(play):
    """解析 vod_play_url；多线路用 $$$ 分隔，取第一条非空线路。"""
    ep_list = []
    play = (play or "").strip()
    if not play:
        return ep_list
    first_line = play.split("$$$")[0]
    for seg in first_line.split("#"):
        if not seg.strip():
            continue
        if "$" in seg:
            label, url = seg.split("$", 1)
        else:
            label, url = "", seg
        ep_list.append((label.strip(), url.strip()))
    return ep_list


def search_vod_candidates(kw, limit=4):
    """返回若干候选（按相似度降序），供"到底是哪一部"的多轮澄清使用。"""
    kw = (kw or "").strip()
    if not kw:
        return []
    kwpy = fuzzy_py(kw)
    scored = []
    ex = ThreadPoolExecutor(max_workers=len(VOD_APIS))
    futs = [ex.submit(_api_search, n, b, kw) for n, b in VOD_APIS]
    try:
        # 谁先回谁先算：拿到 0.93 以上的匹配就不再等最慢的那家，
        # 否则一个采集站卡住会把整句话拖到 6 秒。
        for fut in as_completed(futs, timeout=2.2):
            try:
                items = fut.result()
            except Exception:  # noqa: BLE001
                continue
            for it in items:
                t = clean_text(it["title"])
                if not t:
                    continue
                c = sim(kw, t)
                if c < 0.9:
                    c = max(c, sim(kwpy, fuzzy_py(t)))
                if kw in t:
                    c = max(c, 0.86)
                scored.append((c, it))
            if scored and max(x[0] for x in scored) >= 0.93:
                break
    except Exception:  # noqa: BLE001
        pass
    finally:
        ex.shutdown(wait=False)
    if not scored:
        return []
    scored.sort(key=lambda x: -x[0])
    seen, out = set(), []
    for c, it in scored:
        if c < 0.55:
            break
        key = clean_text(it["title"])
        if key in seen:
            continue
        seen.add(key)
        out.append({"score": round(c, 2), "item": it})
        if len(out) >= limit:
            break
    return out


def _materialize(best, ep=0):
    """候选 -> 可起播记录（选定第几集、播放线路）。"""
    eps = _episodes(best.get("play"))
    if not eps:
        return None
    idx = 0
    if ep > 0 and ep <= len(eps):
        idx = ep - 1
    label, url = eps[idx]
    return {"title": best["title"], "url": url, "ep_label": label or ("第%d集" % (idx + 1)),
            "ep_index": idx + 1, "ep_total": len(eps), "api": best["api"],
            "vod_id": best.get("vod_id") or "",
            "flag": (best.get("play_from") or "").split("$$$")[0],
            "direct": ".m3u8" in url or ".mp4" in url}


def search_vod(kw, ep=0):
    cands = search_vod_candidates(kw)
    if not cands or cands[0]["score"] < 0.6:
        return None
    got = _materialize(cands[0]["item"], ep)
    if not got:
        return None
    got["score"] = cands[0]["score"]
    return got


# ---------------------------------------------------------------- 推荐
# 老人不会挑片：说「推荐个电视剧」「随便放个电影」时，从耳熟能详的片子里挑一部直接放。
# 片池偏年代/家庭/战争，符合老人常看的类型；避开最近推过的，避免老放同一部。
REC_TV = [
    "父母爱情", "闯关东", "亮剑", "金婚", "老农民", "大江大河", "山海情", "人世间",
    "平凡的世界", "白鹿原", "情满四合院", "正阳门下", "芝麻胡同", "大宅门", "乔家大院",
    "甄嬛传", "康熙王朝", "雍正王朝", "三国演义", "水浒传", "西游记", "红楼梦",
    "我的团长我的团", "士兵突击", "战长沙", "潜伏", "悬崖", "暗算", "黎明之前",
    "我爱我家", "编辑部的故事", "武林外传", "家有儿女", "乡村爱情", "漫长的季节",
]
REC_MOVIE = [
    "地道战", "地雷战", "南征北战", "上甘岭", "英雄儿女", "小兵张嘎",
    "建国大业", "建党伟业", "我和我的祖国", "芳华", "活着", "霸王别姬",
    "红高粱", "秋菊打官司", "一个都不能少", "我的父亲母亲", "唐山大地震",
    "让子弹飞", "甲方乙方", "不见不散", "天下无贼", "疯狂的石头", "人在囧途",
]
REC_GENRE = {
    "农村": ["父母爱情", "老农民", "乡村爱情", "山海情", "平凡的世界", "白鹿原"],
    "家庭": ["父母爱情", "金婚", "人世间", "情满四合院", "家有儿女"],
    "年代": ["闯关东", "大江大河", "正阳门下", "芝麻胡同", "乔家大院", "大宅门"],
    "战争": ["亮剑", "我的团长我的团", "战长沙", "士兵突击", "地道战", "上甘岭"],
    "谍战": ["潜伏", "悬崖", "暗算", "黎明之前"],
    "古装": ["康熙王朝", "雍正王朝", "三国演义", "水浒传", "红楼梦", "甄嬛传"],
    "喜剧": ["我爱我家", "编辑部的故事", "武林外传", "家有儿女", "人在囧途", "甲方乙方"],
}
_rec_done = collections.deque(maxlen=10)

_REC_RE = re.compile(r"推荐|随便|有什么好看|有没有好看|有么事好看|啥好看|好看的|看点什么|看点啥|"
                     r"放个电影|看个电影|放部电影|看部电影|放个剧|看个剧|放点啥|"
                     r"放个.+的|看个.+的|来个.+的")


def parse_recommend(text):
    """识别「推荐/随便放」类请求，返回 {movie, genre}；不是这类请求返回 None。"""
    t = clean_text(text)
    if not t or not _REC_RE.search(t):
        return None
    movie = bool(re.search(r"电影|片子|影片", t))
    genre = ""
    alias = {"打仗": "战争", "战争片": "战争", "打鬼子": "战争",
             "家长里短": "家庭", "老辈子": "年代", "古时候": "古装", "搞笑": "喜剧"}
    for k, v in alias.items():
        if k in t:
            genre = v
            break
    if not genre:
        for g in REC_GENRE:
            if g in t:
                genre = g
                break
    return {"movie": movie, "genre": genre}


def _genre_of(text):
    """把老人/模型说的类型词归一到 REC_GENRE 的键；认不出就返回空。"""
    t = clean_text(text or "")
    if not t:
        return ""
    for g in REC_GENRE:
        if g in t:
            return g
    alias = {
        "打仗": "战争", "战争": "战争", "打仗的": "战争", "打鬼子": "战争", "军旅": "战争",
        "农村": "农村", "乡下": "农村", "农民": "农村",
        "家长里短": "家庭", "家庭": "家庭", "一家人": "家庭",
        "年代": "年代", "老辈子": "年代", "六七十年代": "年代",
        "古装": "古装", "古代": "古装", "古时候": "古装", "皇宫": "古装",
        "破案": "谍战", "谍战": "谍战", "特务": "谍战", "悬疑": "谍战",
        "搞笑": "喜剧", "喜剧": "喜剧", "逗乐": "喜剧", "笑": "喜剧",
    }
    for k, v in alias.items():
        if k in t:
            return v
    return ""


def recommend_pick(movie=False, genre="", ep=0, tries=2):
    """从片池里挑一部能搜到的；最多试 4 部，全搜不到返回 None。"""
    pool = list(REC_GENRE.get(genre) or (REC_MOVIE if movie else REC_TV))
    if not pool:
        pool = list(REC_TV)
    fresh = [x for x in pool if x not in _rec_done] or pool
    random.shuffle(fresh)
    for title in fresh[:tries]:
        got = search_vod(title, ep)
        if got:
            _rec_done.append(got["title"])
            return got
    return None


# ---------------------------------------------------------------- 执行解析
EXEC_ACTIONS = {"live_channel", "open_live", "next_channel", "search_vod", "resume_last",
                "recommend", "play", "pause", "next", "prev"}


def _no_player(r):
    """播放器还没起来吗？None=不知道（别乱判），False=确实没有。"""
    return r.get("_player") is False


def resolve(r, client=None):
    """把意图补成可执行指令：给出 url 或 control 类型。

    片名有歧义（几部片子分数咬得很近）时不下发播放，先反问一句，
    由下一轮回答锁定 —— 这就是多轮澄清的入口。
    """
    a = r.get("action")
    if r.get("resolved"):
        # 多轮澄清已经锁定具体片源，不能再搜一次（会选到别的）
        return r
    if a not in EXEC_ACTIONS:
        return r

    # 播放器还没起来（老人在详情页看到卡片、或刚点进去还没起播）时说「播放」：
    # 这时发 control 是空操作 —— 播放器不存在，FongMi 那边直接 return，
    # 表现就是「小团说开始播放，但什么都没发生」。改成点一下画面把播放器唤起来。
    if a in ("play", "pause", "next", "prev") and _no_player(r):
        r.update({"action": "tap_play", "reply": "好，我点一下",
                  "via": "no-player", "conf": 0.8})
        return r
    if a == "live_channel":
        ch = find_channel(r.get("target") or "")
        if ch:
            _live_state.update({"name": ch["name"], "ts": time.time()})
            keep = r.get("reply") or ""
            r.update({"url": ch["url"], "title": ch["name"],
                      "reply": keep or ("换到" + ch["name"])})
        else:
            want = r.get("target") or "这个台"
            r.update({"action": "none", "reply": "暂时看不了" + want})
        return r
    if a == "open_live":
        ch = find_channel("CCTV-1") or (load_channels() or [None])[0]
        if ch:
            _live_state.update({"name": ch["name"], "ts": time.time()})
            r.update({"action": "live_channel", "url": ch["url"], "title": ch["name"],
                      "reply": "打开" + ch["name"]})
        else:
            r.update({"action": "none", "reply": rules.reply("notfound")})
        return r
    if a == "next_channel":
        ch = next_channel()
        if ch:
            r.update({"action": "live_channel", "url": ch["url"], "title": ch["name"],
                      "reply": "换到" + ch["name"]})
        else:
            r.update({"action": "none", "reply": "现在没有可换的台"})
        return r
    if a == "resume_last":
        lw = last_watch()
        if lw and lw.get("vod_id") and lw.get("site"):
            r.update({"action": "search_vod", "site": lw["site"], "vod_id": lw["vod_id"],
                      "title": lw.get("title", ""), "flag": lw.get("flag", ""),
                      "ep_label": lw.get("ep_label", ""), "url": "",
                      "position": lw.get("position", -1),
                      "ep_index": lw.get("ep_index", 1),
                      "reply": rules.reply("resume_last")})
        else:
            r.update({"action": "none", "reply": rules.reply("resume_empty")})
        return r
    if a == "recommend":
        got = recommend_pick(bool(r.get("movie")), r.get("genre") or "", r.get("ep") or 0)
        if got:
            save_last_watch(got)
            keep = r.get("reply") or ""
            r.update(_play_result(got))
            r.update({"action": "search_vod", "resolved": True,
                      "via": r.get("via") or "recommend",
                      "reply": keep or ("给你放" + got["title"])})
            return r
        r.update({"action": "none", "reply": rules.reply("recommend_none")})
        return r
    # 播放控制类（play/pause/next/prev）不需要片名，已经在上面处理过，
    # 绝不能落到这里被「空 target → 没找到」拦掉（之前把它们加进 EXEC_ACTIONS
    # 之后，播放中/暂停中再说「播放」「暂停」全被回成「没找到这个节目」）。
    if a in ("play", "pause", "next", "prev"):
        return r
    # 老人已经在本机看到播放画面、说「下一集」时，target 是空的，
    # 绝不能拿空 target 去满网搜（会白等 3 秒还可能搜到别的剧）。
    if not (r.get("target") or "").strip():
        r.update({"action": "none", "reply": rules.reply("notfound")})
        return r
    # search_vod：候选分咬得很近时也叫要选。但老人说的是一类（哆啦A梦这种系列，
    # 有剧场版也有TV版）时反问「你说的是A，还是B？」对老人是负担，直接放最像的那部。
    # 只有当两部片名互不包含、且老人说的词是它们在差的部位，才需要问一句。
    # 实测「哆啦A梦」返回「哆啦A梦：新·大雄的海底鬼岩城」「哆啦A梦：大雄的宇宙小战争」
    # 两部 score 都 0.86，--原来会反问，用户反馈「打开了搜索界面/弹卡片」。
    cands = search_vod_candidates(r.get("target"), limit=3)
    if cands and cands[0]["score"] >= 0.6:
        top = cands[0]["score"]
        near = [c for c in cands if c["score"] >= 0.6 and top - c["score"] <= 0.06][:2]
        ask = len(near) >= 2 and top < 0.92
        if ask:
            kw = clean_text(r.get("target") or "")
            t0 = clean_text(near[0]["item"]["title"])
            t1 = clean_text(near[1]["item"]["title"])
            # 片名都以老人说的词开头（都是「哆啦A梦」的衍生）→ 不再追问，取第一部
            if kw and (t0.startswith(kw) or t1.startswith(kw) or kw in t0 or kw in t1):
                ask = False
        if ask:
            titles = [c["item"]["title"] for c in near]
            _pending_set(client, near, "vod", r.get("ep") or 0)
            r.update({"action": "clarify", "options": titles,
                      "reply": "你说的是" + "，还是".join(titles) + "？"})
            return r
        got = _materialize(cands[0]["item"], r.get("ep") or 0)
        if got:
            save_last_watch(got)
            keep = r.get("reply") or ""
            r.update(_play_result(got))
            # 模型自己写的话（"放哆啦A梦，稍等啊"）比模板"放XXX"自然得多，优先保留
            if keep and r.get("via") == "llm":
                r["reply"] = keep
            return r
    # 采集站都搜不到：直接告诉老人，别让模型再猜一次片名。
    # 那条路径要多花 3 秒、常常猜错，是我们最慢也最容易「乱回复」的一环。
    r.update({"action": "none",
              "reply": ("没找到" + r["target"]) if r.get("target") else rules.reply("notfound"),
              "via": "notfound"})
    return r


SITE_NAMES = {
    "modu": "魔都资源",
    "apibdzy": "百度资源",
    "guangsu": "光速资源",
    "ffzy": "非凡资源",
}

# FongMi / TVBox 配置：type=3 为 CMS 采集站，搜索、剧集列表、自动下一集、历史续播全部由 FongMi 原生负责
# ---------------------------------------------------------------- 运维告警（Bark）
# 只在「服务不正常且自己恢复不了」时推送，避免变噪音墙。
# 每条告警都有冷却时间；同类告警冷却期内不重复推。
BARK_KEY = os.environ.get("BARK_KEY", "")
BARK_BASE = os.environ.get("BARK_BASE", "https://api.day.app").rstrip("/")
BARK_GROUP = os.environ.get("BARK_GROUP", "小团语音遥控")
BARK_ON = bool(BARK_KEY)

_state = {"llm_fail": 0, "llm_ok_at": 0.0, "last_push": {}, "boot": time.time()}
_heartbeat = {}          # client_id -> {ts, kws_ok, status}
_alert_lock = threading.Lock()
ALERT_COOLDOWN = 1800    # 同类告警 30 分钟最多推一次


def bark(title, body, group=None, level="timeSensitive", sound="bell"):
    """发一条 Bark 通知；失败只打日志，绝不影响主流程。"""
    if not BARK_ON:
        return False
    try:
        payload = json.dumps({
            "title": title, "body": body,
            "group": group or BARK_GROUP,
            "level": level, "sound": sound,
        }).encode("utf-8")
        req = urllib.request.Request(BARK_BASE + "/" + BARK_KEY, data=payload,
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=8) as r:
            r.read()
        print("[bark] sent %s | %s" % (title, body[:60]), flush=True)
        return True
    except Exception as e:  # noqa: BLE001
        print("[bark] err %r" % (e,), flush=True)
        return False


def alert(key, title, body, cooldown=ALERT_COOLDOWN):
    """同类告警冷却期内只推一次。key 用短标识（llm / client / asr）。"""
    now = time.time()
    with _alert_lock:
        last = _state["last_push"].get(key, 0)
        if now - last < cooldown:
            return False
        _state["last_push"][key] = now
    return bark(title, body)


def alert_clear(key):
    """故障恢复了：清掉冷却记录，下次真出问题能立刻再通知。"""
    with _alert_lock:
        _state["last_push"].pop(key, None)


LLM_FAIL_ALERT = 3      # 连续失败这么多次才告警，避免偶发抖动就推


def _note_llm_fail(err):
    """大模型请求失败计数；连续失败到阈值才通知（单次超时不值得吵人）。"""
    _state["llm_fail"] = _state.get("llm_fail", 0) + 1
    n = _state["llm_fail"]
    print("[llm] fail count=%d" % n, flush=True)
    if n == LLM_FAIL_ALERT:
        alert("llm", "小团：大模型不可用",
              "连续 %d 次请求失败（%s）。语音会退回规则匹配，理解能力下降。"
              % (n, str(err)[:120]))


def _note_llm_ok():
    """一次成功就把失败计数清零，并把告警冷却也清掉。"""
    if _state.get("llm_fail"):
        print("[llm] recovered after %d fails" % _state["llm_fail"], flush=True)
        _state["llm_fail"] = 0
        alert_clear("llm")


# ---------------------------------------------------------------- 对话日志（供后续调优）
LOG_PATH = os.path.join(DATA_DIR, "voice_log.jsonl")
STAT_PATH = os.path.join(DATA_DIR, "stats.json")
LOG_MAX = 512 * 1024   # 512KB 上限，超出滚动
LOG_KEEP = 800         # 滚动后最多保留条数
_log_lock = threading.Lock()

# 只有这些情况值得留档：没听懂、没找到、没唤醒。成功的不落盘，只计数
BAD_ACTIONS = {"none", None}
BAD_VIA = {"none", "empty", "error", "guide"}   # no-wake 只计数不落盘，否则电视声会把日志刷满


def _bump_stats(r):
    """极小的计数器，替代保留全部日志。"""
    try:
        st = {}
        if os.path.exists(STAT_PATH):
            with open(STAT_PATH, encoding="utf-8") as f:
                st = json.load(f) or {}
        st["total"] = int(st.get("total", 0)) + 1
        a = r.get("action") or "none"
        by = st.setdefault("by_action", {})
        by[a] = int(by.get(a, 0)) + 1
        if a == "none":
            st["bad"] = int(st.get("bad", 0)) + 1
        st["ts"] = int(time.time())
        with open(STAT_PATH, "w", encoding="utf-8") as f:
            json.dump(st, f, ensure_ascii=False)
    except Exception:  # noqa: BLE001
        pass


def _trim(path):
    """超限时只保留最后 LOG_KEEP 行，避免无限增长。"""
    try:
        with open(path, encoding="utf-8") as f:
            lines = [ln for ln in f if ln.strip()]
        if len(lines) > LOG_KEEP:
            with open(path, "w", encoding="utf-8") as f:
                f.writelines(lines[-LOG_KEEP:])
    except Exception:  # noqa: BLE001
        pass


# ---------------------------------------------------------------- 诊断日志
# 只在端上按「上传运行日志」时才会有文件进来：最近 20 份、单份 256KB，
# 平稳运行期不会自己产生，所以不会占盘。
DIAG_DIR = os.path.join(DATA_DIR, "diag")
DIAG_KEEP = 20
DIAG_MAX = 256 * 1024


def save_diag(client, payload):
    os.makedirs(DIAG_DIR, exist_ok=True)
    body = json.dumps(payload, ensure_ascii=False)
    if len(body.encode("utf-8")) > DIAG_MAX:
        payload["log"] = (payload.get("log") or "")[-6000:]
        payload["truncated"] = True
        body = json.dumps(payload, ensure_ascii=False)
    ts = time.strftime("%Y%m%d-%H%M%S")
    safe = re.sub(r"[^\w.-]", "", client or "dev")[:32]
    name = "%s_%s.json" % (ts, safe)
    with open(os.path.join(DIAG_DIR, name), "w", encoding="utf-8") as f:
        f.write(body)
    try:
        files = sorted(os.listdir(DIAG_DIR))
        for old in files[:-DIAG_KEEP]:
            os.remove(os.path.join(DIAG_DIR, old))
    except Exception:  # noqa: BLE001
        pass
    return name


def read_diag(n=10):
    out = []
    try:
        for fn in sorted(os.listdir(DIAG_DIR))[-n:][::-1]:
            p = os.path.join(DIAG_DIR, fn)
            try:
                with open(p, encoding="utf-8") as f:
                    out.append({"file": fn, "data": json.load(f)})
            except Exception:  # noqa: BLE001
                continue
    except FileNotFoundError:
        return []
    return out


def warm_tts():
    """开机把最常说的几句合成好，避免老人第一次喊话时等 2 秒才出声。

    微软合成接口偶发超时，单句失败不能中断整轮 —— 否则后面的常用语全都没预热。
    每句最多试两次，全失败就跳过，等真正用到时再合成。
    """
    keys = ("wake_ack", "wake_only", "next", "prev", "pause", "play",
            "volume_up", "volume_down", "nothing_playing", "notfound",
            "clarify", "clarify_lost", "clarify_name", "guide",
            "cast", "recommend", "recommend_none", "dismiss",
            "resume_live", "resume_last", "resume_empty",
            "asr_empty", "net_slow", "net_down", "server_err",
            "fongmi_missing", "back", "home", "mute",
            "open_live", "next_channel", "prev_channel")
    done = fail = 0
    for k in keys:
        t = rules.reply(k)
        if not t or len(t) > 20:
            continue
        ok = False
        for attempt in range(2):
            try:
                tts_mp3(t, fallback=False)
                ok = True
                break
            except Exception as e:  # noqa: BLE001
                if attempt == 1:
                    print("[tts] warm %s skip %r" % (k, e), flush=True)
                else:
                    time.sleep(1.5)
        done += 1 if ok else 0
        fail += 0 if ok else 1
    print("[tts] warm done ok=%d fail=%d" % (done, fail), flush=True)


_FILLER = "整弄搞嗯哦啊呀吧呢嘛哈呃诶么些个这点儿下一子玩意那这嘛啦嘞咯喽"


def _vague(text):
    """整句都是口头语虚词、没有任何实词（"整一下子""嗯嗯啊啊那个"）。

    这类话不管交给谁判都判不出意图，应该立刻追问，不要浪费一次模型调用。
    """
    t = clean_text(text)
    if not t or len(t) > 10:
        return False
    core = "".join(ch for ch in t if ch not in _FILLER)
    return core == ""


# 这些词说明老人在"描述想看什么"，不是报片名
_DESC_RE = re.compile(
    r"那个|这个|那种|这种|打仗|战争|农村|家长里短|年代|古装|破案|悬疑|搞笑|喜剧|"
    r"老电影|老片子|好看的|电视剧|电影|片子|节目|频道|打仗的|讲.+的|有没有|"
    r"刚才|刚刚|上一个|前面那个|再放一遍|再看一遍|换一个|别的")


def _descriptive(text):
    """句子里有描述词/类别词 —— 那是在说"想看什么样的"，不是片名。"""
    t = clean_text(text)
    return bool(_DESC_RE.search(t))


# ---------------------------------------------------------------- 客户端心跳
# 客户端每 60 秒打一次 /hb。服务端据此判断「服务还活着」。
# 关键：关机 vs 被杀 要区分开 ——
#   关机：整机断电，心跳在「关机时间窗」里断掉（通常夜里，且之后长时间不回来）
#   被杀：心跳断掉但设备还开着（其他网络活动仍在，或短时间内又自己起来）
# 我们没法直接问「你关机了吗」，所以用两条软判据：
#   1) 静默时长：< 90 秒算抖动，不通知
#   2) 静默前最后一条心跳的「设备亮屏/在充电/时间」标记 + 当前时段
#      —— 简单可靠的做法：静默超过阈值就推一条，但把「上次心跳时间」写清楚，
#         并设较长冷却（默认 6 小时），关机一次最多被提醒一次。
HB_STALE_S = 900          # 15 分钟没心跳才算掉线（够容忍睡眠/网络抖动）
HB_ALERT_COOLDOWN = 21600 # 同类告警 6 小时冷却：关机一次只提醒一次


def _icmp_alive(host, timeout=2.0):
    """设备还开着吗？用原始 ICMP 探一下。

    容器里没有 ping 命令，但 root 下 SOCK_RAW 可用。
    这条判据把「关机」和「服务被杀」区分开：
      - ping 得通但心跳断了 → 设备开着、App 被清理了 → 该通知人
      - ping 不通 → 整机关了 → 不用打扰（关机是正常操作）
    """
    if not host:
        return None
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_RAW, socket.IPPROTO_ICMP)
    except Exception:  # noqa: BLE001
        return None            # 没有权限就放弃判定，宁可漏报也不误报
    try:
        s.settimeout(timeout)
        pkt = struct.pack("!BBHHH", 8, 0, 0, 0, 0)
        csum = 0
        for i in range(0, len(pkt), 2):
            w = (pkt[i] << 8) + (pkt[i + 1] if i + 1 < len(pkt) else 0)
            csum += w
        while csum >> 16:
            csum = (csum & 0xffff) + (csum >> 16)
        csum = ~csum & 0xffff
        s.sendto(struct.pack("!BBHHH", 8, 0, csum, 0, 0), (host, 0))
        t0 = time.time()
        while time.time() - t0 < timeout:
            data, addr = s.recvfrom(1024)
            if addr[0] == host:
                return True
        return False
    except Exception:  # noqa: BLE001
        return False
    finally:
        s.close()


def _hb_note_progress(info):
    """心跳里带了播放进度就记到 last_watch（断点续播用）。

    只更新「同一个片名」的 position，避免刚换了片子时被旧进度污染。
    """
    try:
        pos = info.get("position")
        title = (info.get("title") or "").strip()
        dur = info.get("duration")
        if pos is None:
            return
        pos = int(pos)
        if pos < 5000:
            return
        if dur is not None and int(dur) > 0 and pos >= int(dur) - 2000:
            return
        lw = last_watch()
        if not lw or not lw.get("title"):
            return
        if title and title != lw.get("title"):
            return
        if lw.get("position") == pos:
            return
        lw["position"] = pos
        lw["ts"] = int(time.time())
        with open(LW_PATH, "w", encoding="utf-8") as f:
            json.dump(lw, f, ensure_ascii=False)
        _lw.update({"data": lw, "mtime": os.path.getmtime(LW_PATH)})
    except Exception:  # noqa: BLE001
        pass


def _hb_put(cli, info, ip=None):
    if not cli:
        return
    info = dict(info or {})
    info["ts"] = time.time()
    if ip:
        info["ip"] = ip
    _heartbeat[cli] = info


def _hb_check_loop():
    """后台巡检：客户端心跳断了就通知（带 6 小时冷却，避免关机被反复提醒）。"""
    while True:
        try:
            time.sleep(60)
            _hb_scan()
        except Exception as e:  # noqa: BLE001
            print("[hb] err %r" % (e,), flush=True)


def _hb_scan():
    """跑一轮巡检（抽出来便于测试和手动触发）。"""
    if True:
        try:
            now = time.time()
            for cli, info in list(_heartbeat.items()):
                gap = now - info.get("ts", 0)
                if gap < HB_STALE_S:
                    continue
                # 已经告过警的不要每轮重算（否则 ICMP 探测会一直打）
                with _alert_lock:
                    if now - _state["last_push"].get("client-" + cli, 0) < HB_ALERT_COOLDOWN:
                        continue

                last_seen = time.strftime("%m-%d %H:%M", time.localtime(info.get("ts", now)))
                name = info.get("name") or cli[:8]
                ip = info.get("ip") or ""

                # 关键判定：设备还开着吗？
                #  - ping 不通   → 关机/断网，属正常，不打扰
                #  - ping 得通   → 设备开着但服务没了，这才是要人处理的
                alive = _icmp_alive(ip) if ip else None
                if alive is False:
                    # 关机了：不推通知，只记一笔冷却，避免反复探测
                    with _alert_lock:
                        _state["last_push"]["client-" + cli] = now
                    print("[hb] %s offline by ping (powered off?) gap=%dmin" % (name, gap // 60),
                          flush=True)
                    continue
                if alive is None:
                    # 判不了（无权限/无 IP）：按掉线通知，但措辞说明可能是关机
                    alert("client-" + cli, "小团：语音服务可能掉线了",
                          "设备（%s）已 %d 分钟没有心跳，最后在线 %s。"
                          "若设备是关机状态可忽略。" % (name, int(gap // 60), last_seen),
                          cooldown=HB_ALERT_COOLDOWN)
                    continue
                # 设备在线、服务没心跳 —— 需要人处理
                alert("client-" + cli, "小团：语音服务被杀掉了",
                      "设备（%s，%s）还在线，但语音服务已 %d 分钟没心跳（最后心跳 %s）。"
                      "多半是被系统清掉了后台，重新点一下App「开启语音控制」即可。"
                      % (name, ip, int(gap // 60), last_seen),
                      cooldown=HB_ALERT_COOLDOWN)
        except Exception as e:  # noqa: BLE001
            print("[hb] scan err %r" % (e,), flush=True)


def _near_command(text, threshold=0.78):
    """文本很像某条指令但没有唤醒词时返回 no-wake-maybe，否则返回空。"""
    try:
        raw = clean_text(text)
        if len(raw) < 2 or len(raw) > 16:
            return ""
        upy = fuzzy_py(raw)
        if not upy:
            return ""
        best = 0.0
        for _, phrase in rules.command_phrases():
            c = sim(upy, fuzzy_py(phrase))
            if c > best:
                best = c
                if best >= threshold:
                    return "no-wake-maybe"
        return ""
    except Exception:  # noqa: BLE001
        return ""


def log_turn(text, r, ctx=None, extra=None):
    """只记录需要调优的样本；成功的靠 stats.json 计数。"""
    _bump_stats(r)
    a = r.get("action")
    via = r.get("via") or ""
    if via == "no-wake":
        # 没唤醒也分两种：电视里的闲话 vs 老人说了指令却忘喊唤醒词。
        # 只有后者值得留档 —— 它的特征是"文句高度接近某条指令"。
        via = _near_command(text)
        if not via:
            return
    if a not in BAD_ACTIONS and via not in BAD_VIA and a != "wake_only":
        return
    try:
        rec = {
            "ts": int(time.time()),
            "text": text or "",
            "action": a,
            "via": via,
            "conf": r.get("conf", 0),
            "ms": r.get("ms", 0),
        }
        if r.get("target"):
            rec["target"] = r.get("target")
        if ctx:
            np = ctx.get("now_playing") or {}
            lw = ctx.get("last_watch") or {}
            if np.get("title"):
                rec["now"] = np["title"]
            if lw.get("title"):
                rec["last"] = lw["title"]
        if extra:
            rec.update(extra)
        with _log_lock:
            os.makedirs(DATA_DIR, exist_ok=True)
            if os.path.exists(LOG_PATH) and os.path.getsize(LOG_PATH) > LOG_MAX:
                _trim(LOG_PATH)
            with open(LOG_PATH, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    except Exception as e:  # noqa: BLE001
        print("[log] err %r" % (e,), flush=True)


def _read_stats():
    try:
        with open(STAT_PATH, encoding="utf-8") as f:
            st = json.load(f) or {}
        return {"total": st.get("total", 0), "bad": st.get("bad", 0),
                "by_action": st.get("by_action", {})}
    except Exception:  # noqa: BLE001
        return {"total": 0, "bad": 0, "by_action": {}}


def read_log(n=50, bad_only=False):
    """倒序返回最近 n 条；bad_only 只给需要调优的（没听懂/没找到）。"""
    out = []
    try:
        with open(LOG_PATH, encoding="utf-8") as f:
            for ln in f:
                ln = ln.strip()
                if not ln:
                    continue
                try:
                    rec = json.loads(ln)
                except Exception:  # noqa: BLE001
                    continue
                if bad_only and rec.get("action") not in ("none", None):
                    continue
                out.append(rec)
    except FileNotFoundError:
        return []
    return out[-n:][::-1]


# ---------------------------------------------------------------- 电视状态上下文
def build_ctx(state_obj=None, header=None):
    """
    汇总"电视现在怎么样"，交给模型判断有歧义的说法。
    来源：App 上报的 /media（now_playing）+ 服务端记住的 last_watch。
    """
    now = state_obj
    if now is None and header:
        try:
            now = json.loads(urllib.parse.unquote(header))
        except Exception:  # noqa: BLE001
            now = None
    ctx = {"now_playing": None, "last_watch": None, "state_known": False,
           "player": None}
    if isinstance(now, dict):
        # App 只在自己能连上影视时才上报 /media；没上报就是「不知道」，
        # 不能当成「没在播」——端口还没探到时说「下一集」会被误回「现在没在放」。
        ctx["state_known"] = "state" in now
        # player=False 表示影视开着但播放器还没起（例如刚点进详情、底下弹出一张卡片）。
        # 这时说"播放"不能发 control（没播放器可控制，等于没反应），要改发"点一下画面"。
        pv = now.get("player")
        ctx["player"] = None if pv is None else bool(pv)
        title = (now.get("title") or "").strip()
        try:
            st = int(now.get("state") or 0)
        except Exception:  # noqa: BLE001
            st = 0
        if title and st >= 2:
            ctx["now_playing"] = {"title": title, "position_ms": now.get("position"),
                                  "duration_ms": now.get("duration"),
                                  "paused": st == 3}
    lw = last_watch()
    if lw and lw.get("title"):
        ctx["last_watch"] = {"title": lw.get("title"), "ep_label": lw.get("ep_label"),
                             "ago_min": max(0, int((time.time() - lw.get("ts", 0)) / 60))}
        # 播放进度（毫秒）。APK 的 X-TV-State 里带 position，但那是「正在播的这一刻」；
        # 老人关了电视过会儿再说「继续」时，用上次存档的 position 接着播。
        if lw.get("position") and lw.get("position") > 0:
            ctx["last_watch"]["position_ms"] = int(lw["position"])
    return ctx


# ---------------------------------------------------------------- 上次观看 & 续播
LW_PATH = os.path.join(DATA_DIR, "last_watch.json")
_lw = {"data": None, "mtime": 0}


def last_watch():
    try:
        mt = os.path.getmtime(LW_PATH)
    except OSError:
        return _lw["data"]
    if _lw["data"] is not None and mt == _lw["mtime"]:
        return _lw["data"]
    try:
        with open(LW_PATH, encoding="utf-8") as f:
            _lw["data"] = json.load(f)
        _lw["mtime"] = mt
    except Exception:  # noqa: BLE001
        pass
    return _lw["data"]


def save_last_watch(got):
    data = {"site": got.get("api"), "vod_id": got.get("vod_id", ""),
            "title": got.get("title", ""), "flag": got.get("flag", ""),
            "ep_label": got.get("ep_label", ""), "ep_index": got.get("ep_index", 1),
            "position": got.get("position", -1),
            "ts": int(time.time())}
    if not data["site"] or not data["vod_id"]:
        return
    try:
        os.makedirs(DATA_DIR, exist_ok=True)
        with open(LW_PATH, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        _lw.update({"data": data, "mtime": os.path.getmtime(LW_PATH)})
        print("[lw] %s %s %s" % (data["title"], data["ep_label"], data["vod_id"]), flush=True)
    except Exception as e:  # noqa: BLE001
        print("[lw] save err %r" % (e,), flush=True)


def cast_step(lw, cfg):
    return {"op": "cast", "config": cfg, "site": lw.get("site", ""),
            "vod_id": lw.get("vod_id", ""), "title": lw.get("title", ""),
            "flag": lw.get("flag", ""), "ep_label": lw.get("ep_label", ""),
            "position": lw.get("position", -1)}


def _listen_ms(r):
    """这一轮回复之后，端上应该继续收音多久（毫秒）。

    以前这个时长写死在 APK 里（CLARIFY_MS 等），改一次对话体验就得重新打包安装。
    现在由服务端下发，改 rules.json 就能调。

    返回 0 = 本轮到此结束，必须重新喊唤醒词才进下一轮。
    执行类动作（换台、点播、下一集…）必须返回 0：影视一开声，
    再开着免唤醒窗口就会把电视对白当成下一句指令（「乱回复」的根因）。
    """
    a = r.get("action")
    cfg = rules.load()
    # 统一时长：端上所有卡片都是 5.5 秒收（WAKE_WINDOW_MS）。
    # 以前 clarify 给 30 秒，端上就真挂 30 秒 —— 用户反馈「很久才消失」。
    if a == "clarify":
        return int(cfg.get("clarify_listen_ms") or 5500)
    if a == "wake_only":
        return int(cfg.get("wake_listen_ms") or 5500)
    if a in ("dismiss", "none"):
        return 0
    # 其余都是「执行类」：做完就收窗，等下次唤醒
    return 0


def steps(r):
    """给 APK 的步骤；歧义已在 intent 阶段由模型结合状态判定。"""
    if not r.get("config_url"):
        r["config_url"] = "http://127.0.0.1:%d/tvbox.json" % PORT
    return rules.steps_for(r)


TVBOX_JSON = {
    "sites": [
        {"key": n, "name": SITE_NAMES.get(n, n), "type": 3, "api": b,
         "searchable": 1, "quickSearch": 1, "filterable": 1}
        for n, b in VOD_APIS
    ],
    "lives": [{"name": "央视卫视", "url": "__LIVE__", "ua": ""}],
    "wallpaper": "",
    "spider": "",
    "flags": ["youku", "qq", "iqiyi", "qiyi", "letv", "sohu", "pptv", "mgtv", "bilibili"],
}


# ---------------------------------------------------------------- 语音合成（小度音色）
# 主路 edge-tts 晓晓 +8%（最自然，1.2~1.6 秒）；超时/断网时用本地 ZipVoice 克隆晓晓兜底。
# 同一句话只合成一次，缓存在 DATA_DIR/tts。
TTS_DIR = os.path.join(DATA_DIR, "tts")

# ---- 本地合成通道（sherpa-onnx + 中文 VITS 模型）----
# 为什么要这条通道：edge-tts 是走微软云的长连接，实测单句 2~7 秒、偶发 20 秒超时。
# 老人说完话到听见回应等 2 秒以上就会以为没反应；超时那次还会退回系统 TTS
# （音色不对）。本地合成是纯 CPU 推理，几十毫秒出结果，且音色永远一致。
TTS_LOCAL_DIR = os.environ.get("TTS_LOCAL_DIR", os.path.join(DATA_DIR, "tts2"))
_tts_local = {"obj": None, "tried": False, "ok": False}


def _tts_local_engine():
    """惰性加载本地 TTS 引擎；不可用返回 None（不影响 edge-tts 通道）。"""
    if _tts_local["tried"]:
        return _tts_local["obj"]
    _tts_local["tried"] = True
    try:
        import sherpa_onnx as so

        model = os.path.join(TTS_LOCAL_DIR, "model.onnx")
        lexicon = os.path.join(TTS_LOCAL_DIR, "lexicon.txt")
        tokens = os.path.join(TTS_LOCAL_DIR, "tokens.txt")
        for p in (model, tokens):
            # tokens.txt 只有几百字节，别用 1KB 门槛把正常文件判成缺失
            if not os.path.isfile(p) or os.path.getsize(p) < 100:
                print("[tts] local model missing: %s" % p, flush=True)
                return None
        t0 = time.time()
        cfg = so.OfflineTtsConfig(
            model=so.OfflineTtsModelConfig(
                vits=so.OfflineTtsVitsModelConfig(
                    model=model, tokens=tokens, lexicon=lexicon, dict_dir=""),
                num_threads=2, debug=False),
            rule_fsts="", max_num_sentences=1)
        obj = so.OfflineTts(cfg)
        _tts_local["obj"] = obj
        _tts_local["ok"] = True
        print("[tts] local engine ready %.2fs" % (time.time() - t0,), flush=True)
        return obj
    except Exception as e:  # noqa: BLE001
        print("[tts] local engine unavailable %r" % (e,), flush=True)
        return None


def _tts_local_wav(text, path):
    """本地合成到 wav；成功返回 True。"""
    eng = _tts_local_engine()
    if eng is None:
        return False
    try:
        import wave

        audio = eng.generate(text, sid=0, speed=1.0)
        n = len(audio.samples)
        sr = audio.sample_rate
        if n <= 0 or sr <= 0:
            return False
        with wave.open(path + ".part", "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(sr)
            buf = bytearray(n * 2)
            for i, v in enumerate(audio.samples):
                s = int(max(-1.0, min(1.0, v)) * 32767)
                buf[i * 2] = s & 0xFF
                buf[i * 2 + 1] = (s >> 8) & 0xFF
            w.writeframes(bytes(buf))
        os.replace(path + ".part", path)
        return True
    except Exception as e:  # noqa: BLE001
        print("[tts] local synth err %r" % (e,), flush=True)
        try:
            if os.path.isfile(path + ".part"):
                os.remove(path + ".part")
        except Exception:  # noqa: BLE001
            pass
        return False


# ---------------------------------------------------------------- ZipVoice 通道（晓晓音色克隆，兜底）
# ZipVoice-Distill int8（小米，Apache-2.0，约 180MB）+ vocos 24kHz 声码器。
# 参考音是晓晓 +8% 重新念的「您再说一遍呗」（1.15 秒，DATA_DIR/tts4/ref_short.wav），合成出来就是晓晓那个嗓音。
# 代价是慢：2 核网关上一句约 4~5 秒（2 步）/ 6~8 秒（4 步）。
# 所以它只做 edge-tts 的兜底：edge 正常时 1.3 秒出结果，根本走不到这里；
# 只有 edge 超时/断网时才用。默认 4 步（用户选定的 A 档音质，网关实测 1.5~3.4 秒/句）；
# 想更快可把 ZV_STEPS 调成 2（约 0.8~2 秒，音质略降）。
ZV_DIR = os.environ.get("ZV_DIR", os.path.join(DATA_DIR, "tts4"))
ZV_STEPS = int(os.environ.get("ZV_STEPS", "4"))
ZV_SPEED = float(os.environ.get("ZV_SPEED", "1.0"))
ZV_PAUSE = float(os.environ.get("ZV_PAUSE", "0.18"))  # 逗号/句末处插入的静音秒数
ZV_PROMPT = os.environ.get("ZV_PROMPT", "您再说一遍呗")
ZV_REF = os.environ.get("ZV_REF", os.path.join(ZV_DIR, "ref_short.wav"))
_zv = {"obj": None, "tried": False, "ref": None, "sr": 0}
_zv_lock = threading.Lock()


def _zv_engine():
    """惰性加载 ZipVoice 引擎；不可用返回 None。"""
    if _zv["tried"]:
        return _zv["obj"]
    _zv["tried"] = True
    try:
        import wave

        import numpy as np
        import sherpa_onnx as so

        need = {
            "tokens": os.path.join(ZV_DIR, "tokens.txt"),
            "encoder": os.path.join(ZV_DIR, "encoder.int8.onnx"),
            "decoder": os.path.join(ZV_DIR, "decoder.int8.onnx"),
            "vocoder": os.path.join(ZV_DIR, "vocos_24khz.onnx"),
            "lexicon": os.path.join(ZV_DIR, "lexicon.txt"),
            "data_dir": os.path.join(ZV_DIR, "espeak-ng-data"),
            "ref": ZV_REF,
        }
        for k, p in need.items():
            if not os.path.exists(p):
                print("[tts] zv missing %s: %s" % (k, p), flush=True)
                return None
        with wave.open(need["ref"], "rb") as w:
            sr = w.getframerate()
            d = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0
            if w.getnchannels() > 1:
                d = d.reshape(-1, w.getnchannels())[:, 0]
        t0 = time.time()
        cfg = so.OfflineTtsConfig(
            model=so.OfflineTtsModelConfig(
                zipvoice=so.OfflineTtsZipvoiceModelConfig(
                    tokens=need["tokens"], encoder=need["encoder"],
                    decoder=need["decoder"], vocoder=need["vocoder"],
                    data_dir=need["data_dir"], lexicon=need["lexicon"]),
                num_threads=2, provider="cpu", debug=False),
            max_num_sentences=1)
        obj = so.OfflineTts(cfg)
        _zv["ref"] = d
        _zv["sr"] = sr
        _zv["obj"] = obj
        print("[tts] zipvoice ready %.2fs steps=%d ref=%.2fs" % (
            time.time() - t0, ZV_STEPS, len(d) / sr), flush=True)
        return obj
    except Exception as e:  # noqa: BLE001
        print("[tts] zipvoice unavailable %r" % (e,), flush=True)
        return None


_ZV_PUNCT = "，。！？；：、,.!?;:"


def _zv_split(text):
    """按标点切成短句（标点只用于切分/分段停顿，念的时候去掉）。"""
    import re

    parts = re.split(r"(?<=[，。！？；：,.!?;:])", text)
    out = []
    for p in parts:
        p = p.strip().strip(_ZV_PUNCT)
        if p:
            out.append(p)
    return out or [text.strip(_ZV_PUNCT) or text]


def _zv_synth(text):
    """ZipVoice 合成一句话 → (sr, numpy float32 一维数组)。

    这个模型（Distill 版）文本前端不读标点：整句合成时逗号处只有 40~70ms 缝隙。
    所以按标点切开、逐段合成、段间插入 ZV_PAUSE 秒静音，首尾再做 12ms 淡入淡出。
    """
    import numpy as np

    eng = _zv_engine()
    parts = _zv_split(text)
    segs = []
    sr = 0
    with _zv_lock:
        for p in parts:
            audio = eng.generate(p, ZV_PROMPT, _zv["ref"], _zv["sr"],
                                 speed=ZV_SPEED, num_steps=ZV_STEPS)
            a = np.asarray(audio.samples, dtype=np.float32)
            if a.size == 0:
                continue
            sr = audio.sample_rate
            segs.append(a)
    if not segs or sr <= 0:
        return 0, np.zeros(0, dtype=np.float32)
    gap = np.zeros(int(sr * ZV_PAUSE), dtype=np.float32) if ZV_PAUSE > 0 else None
    chunks = []
    for i, a in enumerate(segs):
        if i and gap is not None:
            chunks.append(gap)
        chunks.append(a)
    d = np.concatenate(chunks) if len(chunks) > 1 else chunks[0].copy()
    f = int(sr * 0.012)
    if d.size > 2 * f:
        ramp = np.linspace(0.0, 1.0, f, dtype=np.float32)
        d[:f] *= ramp
        d[-f:] *= ramp[::-1]
    return sr, d


def _zv_wav(text, path):
    """ZipVoice 合成到 wav（晓晓音色，按标点分句加停顿）；成功返回 True。"""
    if _zv_engine() is None:
        return False
    try:
        import wave

        import numpy as np

        sr, d = _zv_synth(text)
        if d.size == 0 or sr <= 0:
            return False
        pcm = (np.clip(d, -1.0, 1.0) * 32767).astype("<i2")
        with wave.open(path + ".part", "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(sr)
            w.writeframes(pcm.tobytes())
        os.replace(path + ".part", path)
        return True
    except Exception as e:  # noqa: BLE001
        print("[tts] zipvoice synth err %r" % (e,), flush=True)
        try:
            if os.path.isfile(path + ".part"):
                os.remove(path + ".part")
        except Exception:  # noqa: BLE001
            pass
        return False


def _zv_preload():
    """开机后台加载 ZipVoice 并预热一句，兜底触发时不用再等引擎加载。"""
    eng = _zv_engine()
    if eng is None:
        return
    try:
        with _zv_lock:
            eng.generate("好嘞。", ZV_PROMPT, _zv["ref"], _zv["sr"],
                         speed=ZV_SPEED, num_steps=ZV_STEPS)
        print("[tts] zipvoice warm ok", flush=True)
    except Exception as e:  # noqa: BLE001
        print("[tts] zipvoice warm err %r" % (e,), flush=True)


def _edge_save(text, voice, rate, path, timeout=3.5):
    """edge-tts 合成到 path；超时/失败返回 False。每次用独立 .part 文件，可并发。"""
    import asyncio

    import edge_tts

    part = "%s.%d.part" % (path, threading.get_ident())
    try:
        async def _run():
            await edge_tts.Communicate(text, voice, rate=rate).save(part)

        asyncio.run(asyncio.wait_for(_run(), timeout))
        if os.path.isfile(part) and os.path.getsize(part) > 512:
            os.replace(part, path)
            return True
        return False
    except (asyncio.TimeoutError, TimeoutError):
        return False
    except Exception as e:  # noqa: BLE001
        print("[tts] edge err %r" % (e,), flush=True)
        return False
    finally:
        try:
            if os.path.isfile(part):
                os.remove(part)
        except Exception:  # noqa: BLE001
            pass


def _first_ok(producers, hedge=0.0, timeout=20.0):
    """并行跑多个合成函数，返回第一个成功的路径。

    hedge>0 时后面的通道延后 hedge 秒启动：edge 正常 1.3 秒就回来，
    根本不会启动本地兜底；edge 提前失败则立刻启动兜底，谁先成功用谁。
    """
    import queue

    q = queue.Queue()
    lock = threading.Lock()
    pending = list(producers[1:])
    timers = []

    def _wrap(fn):
        try:
            q.put(fn())
        except Exception as e:  # noqa: BLE001
            print("[tts] channel err %r" % (e,), flush=True)
            q.put(None)

    def _start(fn):
        threading.Thread(target=_wrap, args=(fn,), daemon=True).start()

    def _start_pending():
        with lock:
            while pending:
                _start(pending.pop(0))

    _start(producers[0])
    if hedge > 0:
        t = threading.Timer(hedge, _start_pending)
        t.daemon = True
        t.start()
        timers.append(t)
    else:
        _start_pending()
    try:
        for _ in range(len(producers)):
            try:
                r = q.get(timeout=timeout)
            except queue.Empty:
                return None
            if r:
                return r
            _start_pending()   # 有通道提前失败 → 剩下的不用等 hedge
        return None
    finally:
        for t in timers:
            t.cancel()


def tts_mp3(text, fallback=True):
    """合成一句话成音频文件，返回路径。

    通道顺序（用户选定）：
      1) edge-tts 晓晓 +8%（微软云，正常 1.2~1.6 秒，最自然）；
      2) ZipVoice 晓晓克隆（本地，同音色兜底）：edge 1.8 秒还没回来就同时启动，
         谁先出结果用谁 —— edge 只是慢一点时仍用 edge，断网/超时才落到 ZipVoice；
      3) zh-ll VITS（本地，0.2~0.8 秒，音色不同，只在上面两条全挂时救急）。
    端上的 MediaPlayer 能直接播 wav，所以本地通道输出 .wav，edge 输出 .mp3。
    """
    os.makedirs(TTS_DIR, exist_ok=True)
    voice = (rules.load().get("tts_voice") or "zh-CN-XiaoxiaoNeural").strip()
    rate = (rules.load().get("tts_rate") or "+0%").strip()

    # ---- 通道 1：edge-tts（缓存命中 0 毫秒）----
    epath = os.path.join(TTS_DIR, hashlib.md5(
        ("%s|%s|%s" % (voice, rate, text)).encode("utf-8")).hexdigest() + ".mp3")
    if os.path.isfile(epath) and os.path.getsize(epath) > 512:
        return epath

    # ---- 通道 2：ZipVoice 兜底（缓存键带步数/语速）----
    zpath = os.path.join(TTS_DIR, hashlib.md5(
        ("zv|%d|%.2f|%s|%s" % (ZV_STEPS, ZV_SPEED, ZV_PROMPT, text)).encode("utf-8")).hexdigest() + ".wav")
    if os.path.isfile(zpath) and os.path.getsize(zpath) > 512:
        return zpath

    if fallback:
        r = _first_ok([
            lambda: epath if _edge_save(text, voice, rate, epath, 3.5) else None,
            lambda: zpath if _zv_wav(text, zpath) else None,
        ], hedge=1.8)
        if r:
            _tts_trim()
            return r
    else:
        if _edge_save(text, voice, rate, epath, 3.5):
            _tts_trim()
            return epath

    # ---- 通道 3：zh-ll 救急（音色不同，总比系统 TTS 强）----
    h = hashlib.md5(("local|%s" % text).encode("utf-8")).hexdigest()
    lpath = os.path.join(TTS_DIR, h + ".wav")
    if os.path.isfile(lpath) and os.path.getsize(lpath) > 512:
        return lpath
    if _tts_local_engine() is not None and _tts_local_wav(text, lpath):
        _tts_trim()
        return lpath
    raise RuntimeError("tts all channels failed")


def _tts_trim(keep=300):
    try:
        files = sorted((os.path.join(TTS_DIR, f) for f in os.listdir(TTS_DIR)),
                       key=os.path.getmtime)
        for f in files[:-keep]:
            os.remove(f)
    except Exception:  # noqa: BLE001
        pass


# ---------------------------------------------------------------- 下载页
# 安装包放在 DATA_DIR/apps/，浏览器打开 http://<服务端IP>:3070/ 就能点着下载。
APK_DIR = os.path.join(DATA_DIR, "apps")
APK_MIME = "application/vnd.android.package-archive"

APP_META = [
    ("voiceremote.apk", "语音遥控", "装好点开，按提示完成授权"),
    ("fongmi-hometv.apk", "影视", "已换包名，不会和机器上原有的影视冲突"),
]
# 备用版本：目前不放官方原版（会和机器上已有影视撞包名）
APP_EXTRA = []

# 音色试听样本目录（由 tools/gen_voice_samples.py 生成，一次性小文件）
VOICE_SAMPLE_DIR = os.path.join(DATA_DIR, "voice_samples")

# 音色试听：按「之前用过的 / 现在候选 / 其他可选」分组
_VOICE_GROUPS = [
    ("之前用过的声音", "这两个就是设备上真实用过的，按使用时间从早到晚", [
        ("xiaoxiao_8.mp3", "① 晓晓 +8%（最早一直在用）",
         "微软 edge-tts 云端 · 女声 · 单句 2~7 秒 · 偶尔超时会掉成系统声音"),
        ("current_zhll.wav", "② 本地 zh-ll（上一版临时用的）",
         "开源 VITS · 女声 · 0.2~0.8 秒 · 快但比较机械"),
    ]),
    ("现在试的（Kokoro 中文）", "开源模型，103 个中文音色，这几个是我按基频挑的女声", [
        ("kokoro25.wav", "Kokoro #25（当前默认）", "偏温柔，基频 229Hz"),
        ("kokoro47.wav", "Kokoro #47", "更亮一点，基频 250Hz"),
        ("kokoro57.wav", "Kokoro #57", "偏低沉稳，基频 192Hz"),
        ("kokoro16.wav", "Kokoro #16", "更年轻，基频 240Hz"),
    ]),
    ("★ 对晓晓做频谱校准后", "本地合成后再按晓晓的频谱包络做一次校准（EQ），基频本来就一样，"
     "校准的是“明亮度”。每对都是同一句：上面原始、下面校准", [
        ("kokoro31_raw.wav", "Kokoro #31 原始", "基频 253Hz，和晓晓一模一样；但声音偏暗"),
        ("kokoro31_eq.wav", "★ Kokoro #31 + 校准", "频谱距离 3.32→0.74 dB，明亮度贴近晓晓"),
        ("kokoro28_raw.wav", "Kokoro #28 原始", "基频 235Hz，原始偏闷"),
        ("kokoro28_eq.wav", "★ Kokoro #28 + 校准", "频谱距离 3.22→0.48 dB"),
        ("kokoro24_raw.wav", "Kokoro #24 原始", ""),
        ("kokoro24_eq.wav", "Kokoro #24 + 校准", "3.72→0.59 dB"),
        ("kokoro14_raw.wav", "Kokoro #14 原始", ""),
        ("kokoro14_eq.wav", "Kokoro #14 + 校准", "3.90→0.42 dB（数值最接近）"),
        ("kokoro27_raw.wav", "Kokoro #27 原始", ""),
        ("kokoro27_eq.wav", "Kokoro #27 + 校准", "4.02→0.64 dB"),
    ]),
    ("其他可选（晓晓的兄弟姐妹）", "同样是微软云端，音色不同；延迟和晓晓一样 2~7 秒", [
        ("xiaoxiao_0.mp3", "晓晓 +0%（原速）", "比 +8% 慢一点，更沉稳"),
        ("xiaoxiao_15.mp3", "晓晓 +15%（更快）", "语速快一些，适合老人听不清时"),
        ("xiaoyi.mp3", "晓伊（女声）", "比晓晓更年轻活泼"),
        ("xiaobei.mp3", "晓北（东北女声）", "东北口音，亲切"),
        ("xiaoni.mp3", "晓妮（陕西女声）", "陕西口音"),
        ("yunxi.mp3", "云希（男声）", "年轻男声"),
        ("yunjian.mp3", "云健（男声）", "浑厚男声，适合新闻播报"),
        ("yunxia.mp3", "云夏（男声）", "少年音"),
        ("yunyang.mp3", "云扬（男声）", "专业播音男声"),
    ]),
]


def voice_test_html():
    """手机上点一下就能试听各候选音色，挑一个最像小度的。"""
    blocks = []
    hint = "以下全部是同一句话：「没找到蜡笔小新，您再说一遍呗」"
    for group_title, group_desc, cards in _VOICE_GROUPS:
        rows = []
        for fn, title, desc in cards:
            p = os.path.join(VOICE_SAMPLE_DIR, fn)
            if not os.path.isfile(p):
                continue
            rows.append(
                '<div class="card">'
                f'<div class="t">{title}</div><div class="d">{desc}</div>'
                f'<audio controls preload="none" src="/vs/{fn}"></audio>'
                '</div>')
        if not rows:
            continue
        blocks.append(
            f'<h2>{group_title}</h2><p class="gd">{group_desc}</p>' + "".join(rows))
    body = "".join(blocks) or '<p class="tip">还没有样本文件。</p>'
    return ('<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            '<title>音色试听</title><style>'
            'body{font-family:-apple-system,"PingFang SC",sans-serif;margin:0;background:#f5f6f8;color:#111}'
            '.wrap{max-width:680px;margin:0 auto;padding:24px 16px 40px}'
            'h1{font-size:23px;margin:4px 0 6px}'
            'h2{font-size:17px;margin:26px 0 4px;color:#1677ff}'
            'p.sub{color:#666;font-size:15px;margin:0 0 6px}'
            'p.gd{color:#888;font-size:13px;margin:0 0 10px;line-height:1.6}'
            '.card{background:#fff;border-radius:14px;padding:14px 16px;margin-bottom:12px;'
            'box-shadow:0 1px 4px rgba(0,0,0,.08)}'
            '.t{font-size:17px;font-weight:600}.d{font-size:13px;color:#666;margin-top:4px}'
            'audio{width:100%;margin-top:10px}'
            'p.tip{color:#888;font-size:14px;line-height:1.7;margin-top:20px}'
            '</style></head><body><div class="wrap">'
            '<h1>音色试听</h1>'
            f'<p class="sub">{hint}</p>'
            f'{body}'
            '<p class="tip">听到喜欢的，把标题（比如「① 晓晓 +8%」）告诉我，我切成默认。'
            '本地模型几十毫秒出音；云端（晓晓系列）要 2~7 秒，但我会加缓存和预热尽量少等。</p>'
            '</div></body></html>')


def apk_html(host):
    def card(fn, title, desc):
        path = os.path.join(APK_DIR, fn)
        if not os.path.isfile(path):
            return ""
        mb = "%.1f MB" % (os.path.getsize(path) / 1048576.0)
        # 卡片本身不可点，只有「下载」按钮触发，避免误触
        return (
            '<div class="card">'
            f'<div class="info"><div class="t">{title}</div>'
            f'<div class="d">{desc} · {mb}</div></div>'
            f'<a class="b" href="/dl/{fn}">下载</a>'
            '</div>'
        )

    main = "".join(card(*m) for m in APP_META)
    extra = "".join(card(*m) for m in APP_EXTRA)
    if not main and not extra:
        main = '<p class="tip">服务端还没放安装包。</p>'
    extra_block = ('<p class="more">备用版本</p>' + extra) if extra else ""
    cfg_url = "http://%s/tvbox.json" % host
    page = r"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>安装包下载</title>
<style>
*{box-sizing:border-box}
body{font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;margin:0;background:#f5f6f8;color:#111}
.wrap{max-width:680px;margin:0 auto;padding:26px 16px 44px}
h1{font-size:24px;margin:6px 0}
p.sub{color:#666;font-size:15px;margin:0 0 20px}
.card{display:flex;align-items:center;background:#fff;border-radius:16px;padding:18px 20px;margin-bottom:14px;box-shadow:0 1px 5px rgba(0,0,0,.08)}
.card .info{flex:1;min-width:0;padding-right:12px}
.card .t{font-size:21px;font-weight:600}
.card .d{font-size:14px;color:#666;margin-top:6px;line-height:1.5}
a.b{flex:none;background:#1677ff;color:#fff;border-radius:12px;padding:14px 26px;font-size:18px;text-decoration:none}
a.b:active{background:#0958d9}
.cfg{background:#fff;border-radius:16px;padding:18px 20px;margin-top:24px;box-shadow:0 1px 5px rgba(0,0,0,.08)}
.cfg .t{font-size:17px;font-weight:600}
.cfg .hint{font-size:14px;color:#666;margin-top:8px;line-height:1.7}
.row{display:flex;align-items:center;margin-top:12px}
code{flex:1;min-width:0;font-family:ui-monospace,Menlo,Consolas,monospace;font-size:14px;background:#f2f4f7;border-radius:10px;padding:12px;word-break:break-all;user-select:all;-webkit-user-select:all}
button.copy{flex:none;margin-left:10px;background:#eef3ff;color:#1677ff;border:0;border-radius:10px;padding:12px 18px;font-size:15px}
button.copy:active{background:#dbe7ff}
p.more{font-size:15px;color:#666;margin:24px 0 10px}
p.tip{font-size:14px;color:#888;line-height:1.8;margin-top:22px}
</style></head><body><div class="wrap">
<h1>安装包下载</h1>
<p class="sub">点右边的「下载」，下完点开安装</p>
__MAIN__
__EXTRA__
<div class="cfg">
<div class="t">影视配置地址</div>
<div class="hint">语音点播不用填这一项，每次都会自动带上。只有你想手动打开影视自己翻的时候，才需要填一次。</div>
<div class="row">
<code id="cfgurl">__CFGURL__</code>
<button class="copy" type="button" onclick="copyCfg(this)">复制</button>
</div>
</div>
<p class="tip">装的时候如果提示“禁止安装未知应用”，在弹出的设置里允许一次。</p>
</div>
<script>
function copyCfg(btn){
  var el=document.getElementById('cfgurl');
  var t=(el.textContent||el.innerText||'').replace(/\s+/g,'');
  var ok=function(){btn.textContent='已复制';setTimeout(function(){btn.textContent='复制';},1600);};
  var fb=function(){
    var ta=document.createElement('textarea');
    ta.value=t;ta.setAttribute('readonly','');
    ta.style.position='fixed';ta.style.top='-9999px';
    document.body.appendChild(ta);ta.select();
    try{ta.setSelectionRange(0,t.length);document.execCommand('copy');ok();}
    catch(e){alert('请长按地址手动复制');}
    document.body.removeChild(ta);
  };
  if(navigator.clipboard&&window.isSecureContext){navigator.clipboard.writeText(t).then(ok).catch(fb);}
  else{fb();}
}
</script>
</body></html>"""
    return (page.replace("__MAIN__", main)
                .replace("__EXTRA__", extra_block)
                .replace("__CFGURL__", cfg_url))


# ---------------------------------------------------------------- HTTP
class H(BaseHTTPRequestHandler):
    server_version = "VoiceRemote/1.1"

    def _client_id(self):
        """同一台设备用同一个 id，唤醒后的免喊窗口才生效。"""
        cid = self.headers.get("X-Client-Id")
        if cid:
            return cid.strip()[:64]
        return (self.client_address[0] if self.client_address else "lan")

    def _speak_error(self, key, exc=None):
        if exc is not None:
            print("[err] %s %r" % (key, exc), flush=True)
        return {"action": "none", "target": "", "via": "error",
                "reply": rules.reply(key), "steps": [{"op": "none"}], "conf": 0.0}

    def log_message(self, fmt, *args):  # noqa: A003
        print("[http] " + fmt % args, flush=True)

    def _send(self, obj, code=200, ctype="application/json; charset=utf-8"):
        if isinstance(obj, (dict, list)):
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        elif isinstance(obj, str):
            body = obj.encode("utf-8")
        else:
            body = obj
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def _send_apk(self, name):
        """下载安装包：只允许 apps 目录里的 .apk，防止路径穿越。"""
        fn = os.path.basename(urllib.parse.unquote(name or ""))
        if not fn.endswith(".apk"):
            return self._send({"err": "not found"}, 404)
        path = os.path.join(APK_DIR, fn)
        if not os.path.isfile(path):
            return self._send({"err": "not found"}, 404)
        try:
            size = os.path.getsize(path)
            self.send_response(200)
            self.send_header("Content-Type", APK_MIME)
            self.send_header("Content-Length", str(size))
            self.send_header("Content-Disposition",
                             'attachment; filename="%s"' % fn)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            with open(path, "rb") as f:
                while True:
                    b = f.read(256 * 1024)
                    if not b:
                        break
                    self.wfile.write(b)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as e:  # noqa: BLE001
            print("[dl] err %r" % (e,), flush=True)

    def do_HEAD(self):  # noqa: N802
        """有些下载器/浏览器会先探 HEAD，必须回同样的头，否则会以为下载失败。"""
        u = urlparse(self.path)
        host = self.headers.get("Host") or "127.0.0.1:%d" % PORT
        if u.path in ("/", "/index.html"):
            body = apk_html(host).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            return
        if u.path.startswith("/dl/"):
            fn = os.path.basename(urllib.parse.unquote(u.path[4:] or ""))
            path = os.path.join(APK_DIR, fn)
            if not fn.endswith(".apk") or not os.path.isfile(path):
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Type", APK_MIME)
            self.send_header("Content-Length", str(os.path.getsize(path)))
            self.send_header("Content-Disposition", 'attachment; filename="%s"' % fn)
            self.end_headers()
            return
        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_OPTIONS(self):  # noqa: N802
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.end_headers()

    def do_GET(self):  # noqa: N802
        u = urlparse(self.path)
        q = parse_qs(u.query)
        host = self.headers.get("Host") or "127.0.0.1:%d" % PORT
        if u.path in ("/", "/index.html"):
            return self._send(apk_html(host), ctype="text/html; charset=utf-8")
        if u.path == "/voice-test":
            return self._send(voice_test_html(), ctype="text/html; charset=utf-8")
        if u.path.startswith("/vs/"):
            # 试听样本（只允许这目录下的 wav/mp3，防路径穿越）
            name = os.path.basename(u.path[4:])
            if not name.endswith((".wav", ".mp3")) or "/" in name or ".." in name:
                return self._send({"err": "bad"}, 400)
            p = os.path.join(VOICE_SAMPLE_DIR, name)
            if not os.path.isfile(p):
                return self._send({"err": "missing"}, 404)
            ct = "audio/mpeg" if name.endswith(".mp3") else "audio/wav"
            return self._send(open(p, "rb").read(), ctype=ct)
        if u.path.startswith("/dl/"):
            return self._send_apk(u.path[4:])
        if u.path in ("/health",):
            return self._send({"ok": True, "asr": _asr_ready, "model": LLM_MODEL,
                               "llm": bool(LLM_KEY), "channels": len(_channels["list"]),
                               "live": _live_state.get("name"),
                               "wake_word": rules.wake_word(),
                               "wake_ack": rules.wake_ack(),
                               "last_watch": (last_watch() or {}).get("title", ""),
                               "stats": _read_stats(),
                               "clients": {k: int(time.time() - v.get("ts", 0))
                                           for k, v in _heartbeat.items()},
                               "bark": BARK_ON,
                               "uptime": int(time.time() - START)})
        if u.path == "/tts":
            txt = (q.get("text", [""])[0] or "").strip()[:120]
            if not txt:
                return self._send({"err": "empty"}, 400)
            try:
                path = tts_mp3(txt)
            except Exception as e:  # noqa: BLE001
                print("[tts] err %r" % (e,), flush=True)
                return self._send({"err": "tts"}, 500)
            try:
                body = open(path, "rb").read()
            except Exception as e:  # noqa: BLE001
                print("[tts] read %r" % (e,), flush=True)
                return self._send({"err": "tts"}, 500)
            # 本地通道产出 wav、edge 通道产出 mp3：Content-Type 必须按实际格式给，
            # 否则 MediaPlayer 可能猜错容器直接播不出来（表现是"没声音"）。
            ctype = "audio/wav" if path.endswith(".wav") else "audio/mpeg"
            return self._send(body, ctype=ctype)
        if u.path == "/phrases":
            # APK 缓存这份话术；网络断了就拿不到服务端时用它兜底播报
            keys = ("net_slow", "net_down", "server_err", "asr_empty",
                    "fongmi_missing", "wake_ack", "wake_only", "dismiss")
            return self._send({k: rules.reply(k) for k in keys})
        if u.path == "/channels":
            return self._send(load_channels())
        if u.path == "/channel":
            it = find_channel(q.get("q", [""])[0])
            return self._send(it or {"name": "", "url": ""})
        if u.path == "/search":
            got = search_vod(q.get("q", [""])[0], int((q.get("ep") or ["0"])[0] or 0))
            return self._send(got or {"err": "not found"})
        if u.path == "/tvbox.json":
            cfg = json.loads(json.dumps(TVBOX_JSON))
            cfg["lives"][0]["url"] = "http://%s/live.m3u" % host
            return self._send(cfg)
        if u.path == "/live.m3u":
            lines = ["#EXTM3U"]
            for it in load_channels():
                lines.append('#EXTINF:-1 tvg-name="%s",%s' % (it["name"], it["name"]))
                lines.append(it["url"])
            return self._send("\n".join(lines), ctype="audio/x-mpegurl")
        if u.path == "/intent":
            cli = self._client_id()
            woke_hdr = (self.headers.get("X-Wake") or "").strip() == "1"
            r = resolve(intent(q.get("text", [""])[0], None, cli, woke_hdr), cli)
            r["config_url"] = "http://%s/tvbox.json" % host
            r["steps"] = steps(r)
            return self._send(r)
        if u.path == "/resume":
            lw = last_watch()
            if not lw or not lw.get("vod_id"):
                return self._send({"ok": False, "steps": [],
                                   "reply": rules.reply("resume_empty")})
            return self._send({"ok": True, "steps": [cast_step(lw, "http://%s/tvbox.json" % host)],
                               "reply": rules.reply("resume_last"),
                               "title": lw.get("title", ""),
                               "ep_label": lw.get("ep_label", "")})
        if u.path == "/diag":
            n = int((q.get("n") or ["10"])[0] or 10)
            return self._send({"n": n, "items": read_diag(n)})
        if u.path == "/logs":
            n = int((q.get("n") or ["50"])[0] or 50)
            bad = (q.get("bad") or [""])[0] in ("1", "true", "yes")
            return self._send({"n": n, "bad_only": bad, "items": read_log(n, bad)})
        if u.path == "/rules":
            return self._send(rules.load())
        if u.path == "/reload":
            rules._cache["cfg"] = None
            rules.load()
            return self._send({"ok": True, "rules": rules.CONF_PATH})
        return self._send({"err": "not found"}, 404)

    def do_POST(self):  # noqa: N802
        u = urlparse(self.path)
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n) if n else b""
        if u.path == "/diag":
            try:
                j = json.loads(body.decode("utf-8", "replace") or "{}")
            except Exception:  # noqa: BLE001
                j = {}
            cli = self._client_id()
            name = save_diag(cli, j)
            print("[diag] %s from %s" % (name, cli), flush=True)
            return self._send({"ok": True, "file": name})
        if u.path == "/hb":
            try:
                j = json.loads(body.decode("utf-8", "replace") or "{}")
            except Exception:  # noqa: BLE001
                j = {}
            cli = self._client_id()
            _hb_put(cli, j, ip=self.client_address[0] if self.client_address else None)
            alert_clear("client-" + cli)   # 回来了：清冷却，下次真掉线能立刻通知
            _hb_note_progress(j)
            return self._send({"ok": True, "ts": int(time.time())})
        if u.path == "/intent":
            try:
                j = json.loads(body.decode("utf-8", "replace") or "{}")
            except Exception:  # noqa: BLE001
                j = {}
            ctx = build_ctx(j.get("state"), self.headers.get("X-TV-State"))
            t0 = time.time()
            woke_hdr = (self.headers.get("X-Wake") or "").strip() == "1"
            cli = self._client_id()
            r = resolve(intent(j.get("text", ""), ctx, cli, woke_hdr), cli)
            r["ms"] = int((time.time() - t0) * 1000)
            host = self.headers.get("Host") or "127.0.0.1:%d" % PORT
            r["config_url"] = "http://%s/tvbox.json" % host
            r["steps"] = steps(r)
            r["listen_ms"] = _listen_ms(r)
            log_turn(j.get("text", ""), r, ctx, {"src": "intent"})
            return self._send(r)
        if u.path in ("/asr", "/voice"):
            t0 = time.time()
            if not body:
                return self._send({"err": "empty", "action": "none",
                                   "reply": rules.reply("asr_empty"), "steps": [{"op": "none"}]}, 200)
            try:
                audio = decode_audio(body)
            except Exception as e:  # noqa: BLE001
                print("[voice] decode err %r" % (e,), flush=True)
                return self._send({"err": "decode", "action": "none",
                                   "reply": rules.reply("asr_empty"),
                                   "steps": [{"op": "none"}]}, 200)
            dur = audio.size / float(SR)
            if dur > 15:
                audio = audio[:int(SR * 15)]
                dur = 15.0
            t1 = time.time()
            try:
                text = asr(audio)
            except Exception as e:  # noqa: BLE001
                print("[voice] asr err %r" % (e,), flush=True)
                return self._send({"err": "asr", "action": "none",
                                   "reply": rules.reply("server_err"),
                                   "steps": [{"op": "none"}]}, 200)
            t2 = time.time()
            ctx = build_ctx(None, self.headers.get("X-TV-State"))
            try:
                woke_hdr = (self.headers.get("X-Wake") or "").strip() == "1"
                cli = self._client_id()
                r = resolve(intent(text, ctx, cli, woke_hdr), cli)
            except Exception as e:  # noqa: BLE001
                print("[voice] intent err %r" % (e,), flush=True)
                r = {"action": "none", "target": "", "via": "error",
                     "reply": rules.reply("server_err"), "conf": 0.0}
            t3 = time.time()
            host = self.headers.get("Host") or "127.0.0.1:%d" % PORT
            r["config_url"] = "http://%s/tvbox.json" % host
            r["steps"] = steps(r)
            r.update({"text": text, "dur": round(dur, 2), "asr_ms": int((t2 - t1) * 1000),
                      "intent_ms": int((t3 - t2) * 1000), "ms": int((t3 - t0) * 1000),
                      "listen_ms": _listen_ms(r)})
            log_turn(text, r, ctx, {"asr_ms": r.get("asr_ms"), "dur": dur})
            print("[voice] %.1fs %r -> %s/%s url=%s via=%s %dms" % (
                dur, text, r.get("action"), r.get("target", ""),
                (r.get("url") or "")[:60], r.get("via"), r["ms"]), flush=True)
            return self._send(r)
        return self._send({"err": "not found"}, 404)


START = time.time()

if __name__ == "__main__":
    os.makedirs(DATA_DIR, exist_ok=True)
    rules.save_defaults_if_missing()
    threading.Thread(target=build_asr, daemon=True).start()
    threading.Thread(target=load_channels, kwargs={"force": True}, daemon=True).start()
    # 播报语预热要等网络就绪，放后台线程，失败不影响主服务
    threading.Thread(target=warm_tts, daemon=True).start()
    threading.Thread(target=_zv_preload, daemon=True).start()
    threading.Thread(target=warm_guides, daemon=True).start()
    threading.Thread(target=_hb_check_loop, daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), H)
    srv.daemon_threads = True
    print("[boot] 0.0.0.0:%d model=%s" % (PORT, MODEL_DIR), flush=True)
    srv.serve_forever()
