# -*- coding: utf-8 -*-
import json, sys, time, urllib.request
sys.path.insert(0, 'tools')
from gw import conn, put, run

BASE = 'http://192.168.1.204:3070'

def get(path, t=20):
    with urllib.request.urlopen(BASE + path, timeout=t) as r:
        return json.loads(r.read().decode('utf-8', 'replace'))

def post(path, data, ctype, t=60):
    req = urllib.request.Request(BASE + path, data=data, headers={'Content-Type': ctype})
    with urllib.request.urlopen(req, timeout=t) as r:
        return json.loads(r.read().decode('utf-8', 'replace'))

c = conn()
print('[0] restart container to reload channels', flush=True)
run(c, 'docker restart voiceremote', 90)
for i in range(20):
    time.sleep(3)
    try:
        h = get('/health', 5)
        if h.get('asr'):
            print('    health', json.dumps(h, ensure_ascii=False), flush=True)
            break
    except Exception:
        pass

print('[1] channels', flush=True)
chs = get('/channels', 25)
print('    n=%d' % len(chs), flush=True)
names = [x['name'] for x in chs]
print('    CCTV:', ','.join(n for n in names if n.startswith('CCTV')), flush=True)
print('    hubei:', 'YES' if any('湖北' in n for n in names) else 'NO', flush=True)

print('[2] tvbox.json', flush=True)
cfg = get('/tvbox.json')
print('    sites:', [(s['key'], s['name'], s['type']) for s in cfg['sites']], flush=True)
print('    lives:', cfg['lives'], flush=True)

print('[3] intent (rule path)', flush=True)
for t in ['看中央一台', '换到湖南卫视', '下一集', '声音大一点', '暂停']:
    r = post('/intent', json.dumps({'text': t}).encode(), 'application/json', 40)
    print('    %-8s -> %-12s %-9s %s' % (t, r.get('action'), r.get('title') or '', (r.get('url') or '')[:56]), flush=True)

print('[4] voice end-to-end (zh.wav)', flush=True)
wav = 'tools/sherpa/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17/test_wavs/zh.wav'
data = open(wav, 'rb').read()
r = post('/voice', data, 'application/octet-stream', 90)
print('    text=%r action=%s ms=%s' % (r.get('text'), r.get('action'), r.get('ms')), flush=True)
print('    asr_ms=%s intent_ms=%s' % (r.get('asr_ms'), r.get('intent_ms')), flush=True)

print('[5] logs tail', flush=True)
out, _ = run(c, 'docker logs --tail 8 voiceremote 2>&1', 40)
print(out, flush=True)
c.close()
print('VERIFY DONE', flush=True)
