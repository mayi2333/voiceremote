#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
老人电视语音遥控 —— 规则与数据层（可在服务端热改，无需重装 APK）

设计原则：APK 是"哑执行器"，只认 6 种原语：
    cast     —— 让 FongMi 用自己的剧集链播放（自动下一集/历史续播全原生）
    push     —— 直接推一个可播放地址
    control  —— play/pause/next/prev/stop
    key      —— 遥控按键 up/down/left/right/ok/back
    open     —— 打开 FongMi
    toast    —— 只播报不动作

本文件里的任何内容改动，只需重启容器（或调 /reload），APK 不用动。
"""
import json
import os
import re

DATA_DIR = os.environ.get("DATA_DIR", "/data")
CONF_PATH = os.path.join(DATA_DIR, "rules.json")

# ---------------------------------------------------------------- 默认配置
DEFAULTS = {
    # 语音指令 -> 意图。key 是标准说法，value 是意图名
    "commands": {
        "next": ["下一集", "下集", "下一个", "下一期", "下一个视频", "下一部", "换下一集"],
        "prev": ["上一集", "上集", "上一个", "上一期", "回上一集"],
        "play": ["继续", "继续播放", "接着放", "接着播", "播放", "放吧", "开始吧", "看吧", "续播"],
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
    },
    # 方言/口音纠错：识别结果里出现的错词 -> 正确说法（整句替换后再匹配）
    "corrections": {
        "吓一集": "下一集",
        "吓级": "下一集",
        "下一极": "下一集",
        "上一极": "上一集",
        "搞大点": "大点声",
        "声音搞大": "声音大点",
        "搞小点": "小点声",
        "把声音搞": "声音",
        "接着放嘛": "继续播放",
        "甭放了": "暂停",
        "莫放了": "暂停",
        "停哈": "暂停",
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
    # 频道别名 -> 标准频道名（对应 channels_local.txt）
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
    # 唤醒词：留空=完全免唤醒（推荐老人用）；填了就必须先说这个词
    "wake_word": "",

    # 播报语，可改
    "replies": {
        "play": "好的", "pause": "暂停了", "next": "下一集", "prev": "上一集",
        "volume_up": "大声了", "volume_down": "小声了", "mute": "静音了",
        "open_live": "打开直播", "next_channel": "换台", "back": "返回",
        "home": "回主页", "none": "没听清", "cast": "好的，正在播放",
        "notfound": "没找到这个节目",
        "resume_live": "继续",
        "resume_last": "继续上次看的",
        "resume_empty": "还没有看过的节目",
    },
}

_cache = {"mtime": 0, "cfg": None}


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


def wake_word():
    return (load().get("wake_word") or "").strip()


def strip_wake(text):
    """
    返回 (剩余文本, 是否通过唤醒检查)。
    wake_word 为空时永远通过（免唤醒）。
    """
    w = wake_word()
    if not w:
        return text, True
    t = (text or "").strip()
    if w in t:
        return t.replace(w, "", 1).strip(), True
    return t, False


def command_phrases():
    cfg = load()
    return [(a, p) for a, ps in (cfg.get("commands") or {}).items() for p in ps]


def channel_alias(name):
    cfg = load()
    return (cfg.get("channel_alias") or {}).get(name, name)


def _n(x):
    """把字符串/数字统一成 int（用于集数）。"""
    try:
        return int(re.sub(r"[^\d]", "", str(x)) or 0)
    except Exception:  # noqa: BLE001
        return 0


def steps_for(r):
    """
    把解析结果编译成 APK 可执行的命令序列。
    APK 只按顺序执行，不需要知道业务含义。
    """
    a = r.get("action")
    if a in ("play", "pause", "next", "prev"):
        return [{"op": "control", "type": a}]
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
    if a == "live_channel" and r.get("url"):
        return [
            {"op": "open"},
            {"op": "push", "url": r["url"], "wait": 350},
        ]
    if a == "search_vod" and r.get("vod_id") and r.get("site"):
        return [{
            "op": "cast",
            "config": r.get("config_url", ""),
            "site": r["site"],
            "vod_id": r["vod_id"],
            "title": r.get("title", ""),
            "flag": r.get("flag", ""),
            "ep_label": r.get("ep_label", ""),
            "position": r.get("position", -1),
        }]
    if a == "search_vod" and r.get("url"):
        # 没有剧集 ID 时退回直链
        return [{"op": "open"}, {"op": "push", "url": r["url"], "wait": 350}]
    return [{"op": "none"}]
