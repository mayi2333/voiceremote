#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成本地音色对比页（纯静态 HTML，双击就能听，不依赖服务器）。

把 tools/local/out 下所有 raw/eq 样本 + 参考音色排成一张表：
每行一个音色，左边原始、右边校准，第一行是晓晓 +8% 作为参照。
"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "tools", "local", "out")
REF = os.path.join(ROOT, "tools", "local", "models", "voice_samples")

# 人工补充的听感备注（按 sid 索引，之前已经听过的印象）
NOTE = {
    31: "基频最接近晓晓（258 vs 253），原始偏暗，校准后透亮",
    28: "校准后频谱最接近（0.47dB），声音偏温柔",
    12: "基频 255，语速感觉稍快",
    24: "老候选，声音偏软",
    14: "校准数值最好看（0.42dB），但底噪稍高",
    7: "偏低沉一点",
    17: "中性，起伏小",
    50: "偏成熟",
    37: "校准后仍偏闷（1.26dB）",
    25: "上一版默认，原始频谱差最大（6.08dB），最需要校准",
}


def scan_map():
    p = os.path.join(OUT, "scan.json")
    if not os.path.isfile(p):
        return {}
    return {r["sid"]: r for r in json.load(open(p, encoding="utf-8"))}


def main():
    sm = scan_map()
    rows = []
    # 参考音色放最上面
    refmp3 = os.path.join(REF, "xiaoxiao_8.mp3")
    ref_html = ""
    if os.path.isfile(refmp3):
        ref_html = ('<tr class="ref"><td><b>晓晓 +8%（参照）</b><div class="sub">'
                    '微软云端，这就是我们要学的目标音色</div></td>'
                    '<td colspan="2"><audio controls preload="none" '
                    'src="ref_xiaoxiao8.mp3"></audio></td>'
                    '<td class="num">—</td><td class="num">—</td></tr>')

    sids = sorted({int(f[6:].split("_")[0]) for f in os.listdir(OUT)
                   if f.startswith("kokoro") and f.endswith(".wav")})
    for sid in sids:
        raw = "kokoro%d_raw.wav" % sid
        eq = "kokoro%d_eq.wav" % sid
        if not os.path.isfile(os.path.join(OUT, raw)):
            continue
        info = sm.get(sid, {})
        f0 = info.get("f0", "")
        d0 = info.get("dist_db", "")
        deq = ""
        # 校准后的频谱差写在 sample 日志里，这里重算一遍太慢，读不到就留空
        rows.append(
            '<tr><td><b>Kokoro #%d</b><div class="sub">%s</div></td>'
            '<td><audio controls preload="none" src="%s"></audio>'
            '<div class="tag">原始</div></td>'
            '<td><audio controls preload="none" src="%s"></audio>'
            '<div class="tag ok">校准后</div></td>'
            '<td class="num">%.0f Hz</td><td class="num">%s</td></tr>' % (
                sid, NOTE.get(sid, ""), raw, eq if os.path.isfile(os.path.join(OUT, eq)) else raw,
                f0, ("%.2f dB" % d0) if d0 != "" else "—"))

    html = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>音色对比（本地）</title>
<style>
:root{--bg:#fbf9f5;--card:#fff;--line:#e8e2d8;--ink:#2b2620;--muted:#8a8175;
--accent:#b4541e;--ok:#2f7a4f}
*{box-sizing:border-box}
body{margin:0;padding:24px 18px 60px;background:var(--bg);color:var(--ink);
font:15px/1.6 -apple-system,"Segoe UI",system-ui,"Microsoft YaHei",sans-serif}
h1{font-size:21px;margin:0 0 6px;font-weight:600}
.lead{color:var(--muted);font-size:13.5px;margin:0 0 22px;max-width:760px}
.lead b{color:var(--accent)}
table{width:100%;border-collapse:collapse;background:var(--card);
border:1px solid var(--line);border-radius:10px;overflow:hidden}
th{text-align:left;font-size:12px;letter-spacing:.04em;color:var(--muted);
font-weight:600;padding:11px 14px;background:#f5f1ea;border-bottom:1px solid var(--line)}
td{padding:13px 14px;border-bottom:1px solid #f0ece5;vertical-align:middle}
tr:last-child td{border-bottom:0}
tr.ref{background:#fdf6ee}
tr.ref td{border-bottom:2px solid var(--line)}
td b{font-weight:600}
.sub{color:var(--muted);font-size:12.5px;margin-top:2px}
.num{font-variant-numeric:tabular-nums;color:var(--muted);font-size:13px;white-space:nowrap}
audio{width:100%;max-width:230px;height:32px}
.tag{font-size:11px;color:var(--muted);margin-top:3px}
.tag.ok{color:var(--ok)}
.foot{margin-top:18px;color:var(--muted);font-size:12.5px}
</style></head><body>
<h1>音色对比 — 本地合成</h1>
<p class="lead">全部在你这台电脑上合成，服务器一点没动。「基频」是嗓音高低，
晓晓约 <b>253 Hz</b>；「频谱差」是明亮度差距，越小越像。<br>
每行左边是模型原声、右边是按晓晓频谱校准后的声音，同一句话连着听更容易分辨。</p>
<table>
<thead><tr><th style="width:30%">音色</th><th style="width:26%">原始</th>
<th style="width:26%">校准后</th><th class="num">基频</th><th class="num">频谱差</th></tr></thead>
<tbody>
__ROWS__
</tbody></table>
<p class="foot">样本句：「没找到蜡笔小新，您再说一遍呗」· 语速 1.15×</p>
</body></html>""".replace("__ROWS__", ref_html + "\n".join(rows))

    p = os.path.join(OUT, "voices.html")
    with open(p, "w", encoding="utf-8") as f:
        f.write(html)
    print("written", p, "rows=%d" % len(rows))


if __name__ == "__main__":
    main()
