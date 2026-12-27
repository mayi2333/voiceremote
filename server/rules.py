#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
老人电视语音遥控 —— 规则与数据层（服务端热改，无需重装 APK）

APK 是"哑执行器"，只认 6 种原语：
    cast / push / control / key / open / volume

本文件任何改动，/reload 即生效，APK 不用动。
"""
import json
import os
import re
import time

DATA_DIR = os.environ.get("DATA_DIR", "/data")
CONF_PATH = os.path.join(DATA_DIR, "rules.json")

# ---------------------------------------------------------------- 默认配置
DEFAULTS = {
    "commands": {
        "next": ["下一集", "下集", "下一个", "下一期", "下一个视频", "下一部", "换下一集"],
        "prev": ["上一集", "上集", "上一个", "上一期", "回上一集"],
        "play": ["继续", "继续播放", "接着放", "接着播", "播放", "放吧", "开始吧", "看吧", "续播",
                 "开始播放", "开始放", "放一下", "放起来", "播起来", "播放吧", "开始"],
        "pause": ["暂停", "暂停一下", "停一下", "停下", "别放了", "不要放了", "停停", "先停"],
        "volume_up": ["声音大点", "声音大一点", "大点声", "大声点", "声音调大",
                      "音量大点", "声音大些", "开大点", "声音开大"],
        "volume_down": ["声音小点", "声音小一点", "小点声", "小声点", "声音调小",
                        "音量小点", "声音小些", "关小点"],
        "mute": ["静音", "关声音", "别出声"],
        "open_live": ["看直播", "打开直播", "看电视", "看电视台", "直播", "看央视"],
        "next_channel": ["换台", "换个台", "下一个台", "下个台", "换频道", "换个频道", "换一个台"],
        "back": ["返回", "退出", "退出去", "回去", "退一下"],
        "home": ["回主页", "主页", "首页", "回桌面", "桌面", "回首页"],
        # 叫错了 / 不想看了：只应一声，画面不动
        "dismiss": ["没事了", "没事", "算了", "不用了", "不要了", "取消", "退出吧",
                    "好了好了", "行了", "知道了", "莫搞了", "不看了", "关了吧", "没得事",
                    "我不看了", "不想看了", "别放了", "不看了吧", "可以了", "好了"],
    },
    "corrections": {
        "吓一集": "下一集",
        "吓级": "下一集",
        "下一极": "下一集",
        "上一极": "上一集",
        "再看一集": "下一集",
        "再放一集": "下一集",
        "再来一集": "下一集",
        "再看下一集": "下一集",
        "搞大点": "大点声",
        "声音搞大": "声音大点",
        "搞小点": "小点声",
        "把声音搞": "声音",
        "接着放嘛": "继续播放",
        "甭放了": "暂停",
        "莫放了": "暂停",
        "停哈": "暂停",
        "新闻联播": "CCTV-1",
        "看新闻": "CCTV-1",
        "中央一台": "CCTV-1",
        "中央1台": "CCTV-1",
        "中央二台": "CCTV-2",
        "中央三台": "CCTV-3",
        "中央四台": "CCTV-4",
        "中央五台": "CCTV-5",
        "中央六台": "CCTV-6",
        "中央七台": "CCTV-7",
        "中央八台": "CCTV-8",
        "中央电视台": "CCTV-1",
        "湖北台": "湖北卫视",
        "湖北省台": "湖北卫视",
    },
    "channel_alias": {
        "央视一台": "CCTV-1",
        "央视1台": "CCTV-1",
        "新闻频道": "CCTV-13",
        "央视新闻": "CCTV-13",
        "戏曲频道": "CCTV-11",
        "电影频道": "CCTV-6",
        "少儿频道": "CCTV-14",
        "体育频道": "CCTV-5",
        "湖北": "湖北卫视",
    },

    # ------------------------------------------------------------ 唤醒
    # 叠词，跟"小度小度"同构：喊起来顺口，且只认句首，不会因别的话里带字而误触发
    # 选"团"是因为 tuán 这个音在方言和普通话里差异小，且不像"盒"那样容易被识别成别的字
    "wake_word": "小团小团",
    # 识别偏差 / 只说一半，都算唤醒（ASR 对生造叠词不稳定，必须给变体）
    # tuán 的常见误识：tán(谭谈坛檀潭)、tuān(湍)、tún(屯豚)、duān(端)
    "wake_variants": ["小团", "小团团", "小谭谭", "小谭", "小谈谈", "小谈",
                      "小坛", "小檀", "小潭", "小端端", "小端", "小屯", "小豚"],
    # 唤醒应答：像小度那样应一声，但用"我在"更自然；留空则不出声
    "wake_ack": "我在",
    # 唤醒后多久没听到指令就自动取消（毫秒）
    "wake_timeout_ms": 6500,
    # 播报音色：小度用的是自家合成，这里用最接近的「晓晓」（微软 edge-tts）
    "tts_voice": "zh-CN-XiaoxiaoNeural",
    "tts_rate": "+8%",
    # 唤醒后这段时间内不用再喊（毫秒）
    "wake_window_ms": 9000,

    # cast 之后再按一下确定键（兜底「装了没打补丁的旧影视包」）。
    # 打了补丁的新包自己会起播，这一下多出来的键落在详情页/搜索框里反而是干扰：
    # 用户反馈「有一轮对话打开了一个搜索界面」—— 就是这一下 ok 键落在搜索框上的结果。
    "cast_confirm_key": False,

    # ------------------------------------------------------------ 播报语
    "replies": {
        "play": "好的", "pause": "暂停了", "next": "下一集", "prev": "上一集",
        "volume_up": "大声了", "volume_down": "小声了", "mute": "静音了",
        "open_live": "打开直播", "next_channel": "换台", "prev_channel": "上一个台",
        "back": "返回",
        "home": "回主页", "none": "没听清", "cast": "好的，正在播放",
        "notfound": "没找到这个节目",
        "nothing_playing": "现在没在放，你想看什么",
        "recommend": "找个好看的",
        "recommend_none": "这会儿没找到能放的，等会儿再试",
        "cancel": "",
        "clarify_lost": "没听清，你再说一遍",
        "resume_live": "继续",
        "resume_last": "继续上次看的",
        "resume_empty": "还没有看过的节目",

        # 唤醒与收起
        "wake_ack": "我在",
        "wake_only": "我在",
        "dismiss": "好",
        "no_wake": "",

        # 异常播报
        "net_slow": "网络有点慢，再说一遍",
        "net_down": "网络好像断了，等一下再喊",
        "server_err": "服务出了点问题，等一下再喊",
        "asr_empty": "没听清，再说一遍",
        "fongmi_missing": "播放软件没开，我先开一下",

        # 多轮澄清（大模型引导）
        "clarify": "你是想看哪一个？",
        "clarify_name": "你说片名",
        "guide": "没听清，你是想换台，还是想看哪个节目？",
    },
}

_cache = {"mtime": 0, "cfg": None}
_wake_state = {}


def load():
    """热加载 rules.json；文件不存在时用内置默认值。"""
    try:
        mt = os.path.getmtime(CONF_PATH)
    except OSError:
        mt = 0
    if _cache["cfg"] is not None and mt == _cache["mtime"]:
        return _cache["cfg"]
    cfg = json.loads(json.dumps(DEFAULTS))
    if mt:
        try:
            with open(CONF_PATH, encoding="utf-8") as f:
                user = json.load(f)
            for k, v in user.items():
                if isinstance(v, dict) and isinstance(cfg.get(k), dict):
                    cfg[k].update(v)
                else:
                    cfg[k] = v
            print("[rules] loaded %s" % CONF_PATH, flush=True)
        except Exception as e:  # noqa: BLE001
            print("[rules] parse err %r (use defaults)" % (e,), flush=True)
    _cache.update({"mtime": mt, "cfg": cfg})
    return cfg


def save_defaults_if_missing():
    """首次启动落地一份，方便后续直接编辑。"""
    try:
        os.makedirs(DATA_DIR, exist_ok=True)
        if not os.path.exists(CONF_PATH):
            with open(CONF_PATH, "w", encoding="utf-8") as f:
                json.dump(DEFAULTS, f, ensure_ascii=False, indent=2)
            print("[rules] created %s" % CONF_PATH, flush=True)
    except Exception as e:  # noqa: BLE001
        print("[rules] create err %r" % (e,), flush=True)


def apply_corrections(text):
    cfg = load()
    out = text or ""
    for wrong, right in (cfg.get("corrections") or {}).items():
        if wrong and wrong in out:
            out = out.replace(wrong, right)
    return out


def reply(key):
    return (load().get("replies") or {}).get(key, "")


def command_phrases():
    cfg = load()
    return [(a, p) for a, ps in (cfg.get("commands") or {}).items() for p in ps]


def channel_alias(name):
    cfg = load()
    return (cfg.get("channel_alias") or {}).get(name, name)


# ---------------------------------------------------------------- 唤醒判定
_PUNC = re.compile(r"[\s，。、？！,.?!~…\-—_:：;；\"'“”‘’()（）\[\]【】]+")


def _flat(s):
    return _PUNC.sub("", s or "")


def wake_word():
    return (load().get("wake_word") or "").strip()


def wake_ack():
    return (load().get("wake_ack") or "").strip()


def _variants(cfg):
    items = [cfg.get("wake_word") or ""] + list(cfg.get("wake_variants") or [])
    seen, out = set(), []
    for v in items:
        v = (v or "").strip()
        if v and v not in seen:
            seen.add(v)
            out.append(v)
    out.sort(key=len, reverse=True)  # 长词优先，避免"小盒小盒"被"小盒"截断
    return out


def strip_wake(text, client=None):
    """
    返回 (剩余文本, 是否通过唤醒, 是否本次刚唤醒)。

    - wake_word 为空：永远通过（完全免唤醒）
    - 有唤醒词：只认【句首】，不做全文子串匹配 —— 这是"没歧义"的关键
    - 刚唤醒后 wake_window_ms 内，后续指令不用再喊
    """
    cfg = load()
    word = (cfg.get("wake_word") or "").strip()
    t = (text or "").strip()
    if not word:
        return t, True, False

    flat = _flat(t)
    for v in _variants(cfg):
        fv = _flat(v)
        if not fv or not flat.startswith(fv):
            continue
        idx = t.find(v)
        rest = (t[:idx] + t[idx + len(v):]).strip() if idx >= 0 else flat[len(fv):]
        if client:
            _wake_state[client] = time.time()
        return rest, True, True

    win = float(cfg.get("wake_window_ms") or 0) / 1000.0
    if client and win > 0 and (time.time() - _wake_state.get(client, 0)) < win:
        return t, True, False
    return t, False, False


# 端上唤醒应答「我在」会被麦克风收进录音，ASR 结果常以它开头，
# 不剥掉会被当成片名或指令的一部分（"我在看中央一台" 匹配不到频道）。
_ACK_LEAD = re.compile(r"^(?:我在|在的)")


def strip_ack(text):
    """剥掉句首的应答词（端上播的「我在」被收进了这段录音）。

    只认真正播报的那两个词，所以「嗯嗯啊啊那个」这类口头语不会被吃掉。
    允许剥成空串：剥空说明这一段只有唤醒词加自己的应答回声，
    调用方据此保持安静，绝不能把「我在」当片名去搜。
    """
    t = _flat(text)
    # 连剥：「我在在的」是两次回声叠在一起，只剥一次会剩「在的」
    for _ in range(4):
        new = _ACK_LEAD.sub("", t)
        if new == t:
            break
        t = new
    return t


def strip_all_prefix(text):
    """连续剥掉句首的唤醒词，返回 (剩余, 剥了几次)。

    老人常连喊两遍（"小团小团小团"），只剥一次会剩个"小团"，
    它会被模糊匹配成"暂停"之类的指令。
    """
    cfg = load()
    t = _flat(text)
    n = 0
    while t:
        hit = ""
        for v in _variants(cfg):
            fv = _flat(v)
            if fv and t.startswith(fv):
                hit = fv
                break
        if not hit:
            break
        t = t[len(hit):]
        n += 1
    return t, n


def wake_variants():
    """所有唤醒词及其变体（长词优先），供服务端做残留判定。"""
    return _variants(load())


def is_wake_only(text):
    """判断整句是否只是唤醒词。

    端上 KWS 命中“小团小团”时，会把这一整段也上传，服务端不能再把它
    当指令去模糊匹配（否则会误命中音量之类）。
    """
    cfg = load()
    flat = _flat(text)
    if not flat:
        return False
    for v in _variants(cfg):
        fv = _flat(v)
        if fv and flat == fv:
            return True
    if len(flat) <= 4:
        for v in _variants(cfg):
            fv = _flat(v)
            if fv and fv.startswith(flat):
                return True
    return False


def _n(x):
    """把字符串/数字统一成 int（用于集数）。"""
    try:
        return int(re.sub(r"[^\d]", "", str(x)) or 0)
    except Exception:  # noqa: BLE001
        return 0


def steps_for(r):
    """把解析结果编译成 APK 可执行的命令序列。"""
    a = r.get("action")
    if a in ("play", "pause", "next", "prev"):
        return [{"op": "control", "type": a}]
    if a == "tap_play":
        # 播放器还没起来：点一下画面把它唤起来，再试一次播放控制。
        # 老人在详情页看到卡片时，发 control 是完全没反应的。
        return [{"op": "tap"}, {"op": "control", "type": "play", "wait": 900}]
    if a == "mute":
        return [{"op": "volume", "mode": "mute"}]
    if a == "volume_up":
        return [{"op": "volume", "mode": "up"}]
    if a == "volume_down":
        return [{"op": "volume", "mode": "down"}]
    if a == "home":
        return [{"op": "home"}]
    if a == "back":
        return [{"op": "back"}]
    if a in ("dismiss", "wake_only", "none", "clarify"):
        return [{"op": "none"}]  # 只出声，不动画面
    if a == "live_channel" and r.get("url"):
        # 直播走 push，FongMi 不像 cast 那样自动全屏；
        # push 之后有起播延迟，必须等播放器真的起来再按确定键，
        # 否则键落在空画面上什么也不会发生。wait 是「这一步之后等多久」，
        # 所以 1.8 秒要挂在 push 上，不能挂在 key 上。
        if load().get("live_fullscreen", True):
            return [{"op": "open"},
                    {"op": "push", "url": r["url"], "wait": 1800},
                    {"op": "key", "key": "ok"}]
        return [{"op": "open"}, {"op": "push", "url": r["url"], "wait": 350}]
    if a == "search_vod" and r.get("vod_id") and r.get("site"):
        # cast 让 FongMi 自己拉详情、选集、起播。
        # 触屏版的自动起播已经由 APK 补丁解决（VideoActivity.xwew 里判断 cast=true
        # 后找选中剧集直接 xuvt 起播并进全屏），正常情况下这里只发一步 cast 就够。
        # 后面那一下确定键是给「装的是没打补丁的旧包」兜底：等详情页把剧集列表
        # 渲染出来再按，落在已选中的那一集上就是起播。
        cfg = load()
        steps = [{
            "op": "cast",
            "config": r.get("config_url", ""),
            "site": r["site"],
            "vod_id": r["vod_id"],
            "title": r.get("title", ""),
            "flag": r.get("flag", ""),
            "ep_label": r.get("ep_label", ""),
            "position": r.get("position", -1),
            "wait": 2600 if cfg.get("vod_fullscreen", True) else 0,
        }]
        if cfg.get("vod_fullscreen", True) and cfg.get("cast_confirm_key", False):
            steps.append({"op": "key", "key": "ok"})
        return steps
    if a == "search_vod" and r.get("url"):
        # 没有剧集 ID 时退回直链
        return [{"op": "open"}, {"op": "push", "url": r["url"], "wait": 350}]
    return [{"op": "none"}]
