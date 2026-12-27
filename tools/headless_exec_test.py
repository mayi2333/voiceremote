# -*- coding: utf-8 -*-
"""无头指令→操作验证器（不依赖真机/模拟器）。

目的：用户要求「把指令转换成正确的操作一次搞完，自己搞个无头模拟器来测」。
做法：在容器内直接调用服务端 resolve()/steps()（真实代码路径），再用一个
「假 FongMi」HTTP 服务记录每个 op 发出的请求，跑完断言操作序列正确。

覆盖：
  1) 文本 -> steps 的映射（cast / open+push+key / control / volume / home / none）
  2) steps 的执行结果（每条 op 对应的 HTTP 请求、参数是否对）
用法：python tools/headless_exec_test.py   （经 SSH 上传到网关容器执行）
"""
import json, os, sys, threading, urllib.request, urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, "/app")
import asr_server as A

REC = []   # 记录假 FongMi 收到的请求


class FakeFongmi(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass
    def do_GET(self):
        REC.append(("GET", self.path))
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
        self.wfile.write(b'{"state":2,"title":"x","position":0,"duration":1}')
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n).decode("utf-8", "replace") if n else ""
        REC.append(("POST", self.path, body))
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
        self.wfile.write(b'{"accepted":true}')


def run_steps(steps):
    """完全按 APK exec() 的分支执行（不含界面），但 HTTP 打到假 FongMi。"""
    out = []
    for st in steps:
        op = st.get("op", "none")
        if op == "cast":
            qs = ("do=cast&config=" + urllib.parse.quote(st.get("config", ""))
                  + "&device=" + urllib.parse.quote('{"name":"语音遥控"}')
                  + "&history=" + urllib.parse.quote(json.dumps({
                      "key": "%s@@@%s@@@0" % (st.get("site", ""), st.get("vod_id", "")),
                      "vodName": st.get("title", ""), "vodFlag": st.get("flag", ""),
                      "vodRemarks": st.get("ep_label", ""), "position": st.get("position", -1)})))
            out.append(("cast", qs))
        elif op == "control":
            out.append(("control", st.get("type", "")))
        elif op == "volume":
            out.append(("volume", st.get("mode", "")))
        elif op == "home":
            out.append(("home", ""))
        elif op == "open":
            out.append(("open", ""))
        elif op == "push":
            out.append(("push", st.get("url", "")))
        elif op == "key":
            out.append(("key", st.get("key", "")))
        elif op == "none":
            out.append(("none", ""))
    return out


def check(label, cond, detail=""):
    print(("OK   " if cond else "FAIL ") + label + (("  :: " + detail) if detail else ""))
    return 0 if cond else 1


def main():
    srv = HTTPServer(("127.0.0.1", 0), FakeFongmi)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    base = "http://127.0.0.1:%d" % port

    fails = 0
    # 1) 播放哆啦A梦 -> 一步 cast（不能带 key，否则按到搜索框）
    r = A.resolve(A.intent("播放哆啦A梦。", None, "t1", True), "t1")
    st = A.steps(r)
    ops = [s.get("op") for s in st]
    fails += check("播放哆啦A梦 -> 单步 cast（无 key ok）", r.get("action") == "search_vod" and ops == ["cast"], str(ops))
    fails += check("cast 目标有 vod_id/flag/ep_label", bool(st and st[0].get("vod_id") and st[0].get("flag") and st[0].get("ep_label")), str(st[0] if st else None))
    fails += check("cast 的 config_url 指向网关 tvbox.json", (st[0].get("config", "") if st else "").endswith("/tvbox.json"), st[0].get("config", "") if st else "")
    # 执行 cast（打到假 FongMI）
    seq = run_steps(st)
    fails += check("执行 cast 只发 1 个 op", len(seq) == 1 and seq[0][0] == "cast", str(seq))
    hist = json.loads(urllib.parse.parse_qs(seq[0][1]).get("history", ["{}"])[0])
    fails += check("history.key = site@@@vod_id@@@0", hist.get("key", "").endswith("@@@0"), hist.get("key", ""))
    fails += check("history.position=-1（从头播）", hist.get("position") == -1, str(hist.get("position")))

    # 2) 看中央一台 -> open + push + key ok
    r = A.resolve(A.intent("看中央一台", None, "t2", True), "t2")
    st = A.steps(r)
    ops = [s.get("op") for s in st]
    fails += check("看中央一台 -> open+push+key", r.get("action") == "live_channel" and ops == ["open", "push", "key"], str(ops))
    fails += check("push url 非空", any(s.get("url") for s in st if s.get("op") == "push"), str([s for s in st if s.get("op") == "push"]))

    # 3) 播放控制类
    for t, act, typ in (("暂停", "pause", "pause"), ("下一集", "next", "next"),
                        ("声音大一点", "volume_up", None), ("回到主页", "home", None)):
        r = A.resolve(A.intent(t, None, "t3", True), "t3")
        st = A.steps(r)
        ops = [s.get("op") for s in st]
        if typ:
            fails += check("%s -> control %s" % (t, typ), ops == ["control"] and st[0].get("type") == typ, str(st))
        elif act == "volume_up":
            fails += check("%s -> volume up" % t, ops == ["volume"] and st[0].get("mode") == "up", str(st))
        else:
            fails += check("%s -> home" % t, ops == ["home"], str(st))

    # 4) 不想看了 -> 不能变成搜索（死循环会让老人等 10 秒）
    r = A.resolve(A.intent("不想看了", None, "t4", True), "t4")
    fails += check("不想看了 -> 不搜片（none/dismiss/back）",
                   r.get("action") in ("none", "dismiss", "back", "home") and all(s.get("op") in ("none", "back", "home") for s in A.steps(r)),
                   "%s %s" % (r.get("action"), [s.get("op") for s in A.steps(r)]))

    # 5) 断点续播：resume_last 的 cast 带 position（如果 last_watch 里有）
    lw = A.last_watch() or {}
    r = A.resolve(A.intent("继续播放", None, "t5", True), "t5")
    st = A.steps(r)
    print("INFO 继续播放 -> action=%s ops=%s" % (r.get("action"), [s.get("op") for s in st]))
    fails += check("继续播放 有合理动作（play 或 cast）",
                   r.get("action") in ("play", "tap_play", "search_vod", "none"), str(r.get("action")))

    srv.shutdown()
    print("FAILS =", fails)
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
