# -*- coding: utf-8 -*-
"""把语音服务部署到网关 192.168.1.204（LXC / Alpine / docker）。"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from deploy.gw import conn, put, run  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODEL = os.path.join(ROOT, 'tools', 'sherpa', 'sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17')
APP = '/opt/voiceremote'
LLM_BASE = os.environ.get('LLM_BASE', 'http://127.0.0.1:3065/v1')
LLM_KEY = os.environ.get('LLM_KEY', '')

DOCKERFILE = '''FROM python:3.12-slim
RUN pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple sherpa-onnx numpy pypinyin
WORKDIR /app
COPY asr_server.py /app/asr_server.py
COPY rules.py /app/rules.py
EXPOSE 3070
CMD ["python", "-u", "/app/asr_server.py"]
'''


def main():
    c = conn()
    t0 = time.time()
    print('[1] prepare dirs', flush=True)
    out, err = run(c, 'mkdir -p %s/model %s/data && df -h / | tail -1' % (APP, APP), 40)
    print(out, err[:200], flush=True)

    print('[2] upload server', flush=True)
    put(c, os.path.join(ROOT, 'server', 'asr_server.py'), APP + '/asr_server.py')
    sftp = c.open_sftp()
    df = sftp.open(APP + '/Dockerfile', 'w')
    df.write(DOCKERFILE)
    df.close()
    sftp.close()

    print('[3] upload model (240MB, LAN)', flush=True)
    for f in ('model.int8.onnx', 'tokens.txt'):
        src = os.path.join(MODEL, f)
        dst = APP + '/model/' + f
        out, _ = run(c, 'stat -c %%s %s 2>/dev/null || echo 0' % dst, 20)
        try:
            remote = int(out.strip() or 0)
        except ValueError:
            remote = 0
        local = os.path.getsize(src)
        if remote == local:
            print('    skip %s (%d)' % (f, local), flush=True)
            continue
        t = time.time()
        put(c, src, dst)
        print('    %s %d bytes in %.1fs' % (f, local, time.time() - t), flush=True)

    print('[4] docker build', flush=True)
    out, err = run(c, 'cd %s && docker build -t voiceremote:1 . 2>&1 | tail -12' % APP, 900)
    print(out, flush=True)
    if err.strip():
        print('[err]', err[:400], flush=True)

    print('[5] (re)start container', flush=True)
    run(c, 'docker rm -f voiceremote 2>/dev/null; true', 60)
    start_cmd = (
        'docker run -d --name voiceremote --restart unless-stopped --network host '
        '-v %s/model:/model:ro -v %s/data:/data '
        '-e ASR_MODEL_DIR=/model -e DATA_DIR=/data -e PORT=3070 '
        '-e LLM_BASE=%s -e LLM_KEY=%s ' % (LLM_BASE, LLM_KEY) +
        '-e LLM_MODEL=deepseek-v4.1-flash -e ASR_THREADS=2 '
        '--memory=1100m --cpus=1.5 voiceremote:1' % (APP, APP)
    )
    out, err = run(c, start_cmd, 120)
    print('container:', out.strip()[:80], err[:300], flush=True)

    print('[6] wait health', flush=True)
    ok = False
    for i in range(36):
        time.sleep(5)
        out, _ = run(c, 'docker exec voiceremote python -c "import urllib.request;print(urllib.request.urlopen(\'http://127.0.0.1:3070/health\',timeout=5).read().decode())" 2>&1', 30)
        s = out.strip()
        if s.startswith('{'):
            print('    %ds %s' % ((i + 1) * 5, s[:220]), flush=True)
            if '"asr": true' in s:
                ok = True
                break
        else:
            print('    %ds %s' % ((i + 1) * 5, s[:120]), flush=True)

    print('[7] logs', flush=True)
    out, _ = run(c, 'docker logs --tail 25 voiceremote 2>&1', 40)
    print(out, flush=True)

    print('[8] disk', flush=True)
    out, _ = run(c, 'df -h / | tail -1; docker ps --format "{{.Names}} {{.Status}}"', 40)
    print(out, flush=True)

    print('DONE ok=%s elapsed=%.0fs' % (ok, time.time() - t0), flush=True)
    c.close()


if __name__ == '__main__':
    main()
