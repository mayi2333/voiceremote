import os, sys, time
ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT_DIR)
from deploy.gw import conn, put, run

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LLM_BASE = os.environ.get("LLM_BASE", "http://127.0.0.1:3065/v1")
LLM_KEY = os.environ.get("LLM_KEY", "")
BARK_KEY = os.environ.get("BARK_KEY", "nRhhXaJaWjraHpJXwFVwGK")
BARK_GROUP = os.environ.get("BARK_GROUP", "小团语音遥控")

APP = '/opt/voiceremote'

c = conn()
print('[1] upload', flush=True)
put(c, os.path.join(ROOT, 'server', 'asr_server.py'), APP + '/asr_server.py')
put(c, os.path.join(ROOT, 'server', 'rules.py'), APP + '/rules.py')

print('[2] build', flush=True)
out, err = run(c, 'cd %s && docker build -t voiceremote:1 . 2>&1 | tail -4' % APP, 600)
print(out, flush=True)

print('[3] restart', flush=True)
run(c, 'docker rm -f voiceremote 2>/dev/null; true', 90)
cmd = ('docker run -d --name voiceremote --restart unless-stopped --network host '
       # 容器日志必须限大小，否则 [http] 每行累积会把 5.8G 的小盘吃满
       '--log-opt max-size=8m --log-opt max-file=2 '
       f'-v {APP}/model:/model:ro -v {APP}/data:/data '
       '-e ASR_MODEL_DIR=/model -e DATA_DIR=/data -e PORT=3070 '
       f'-e LLM_BASE={LLM_BASE} -e LLM_KEY={LLM_KEY} '
       '-e LLM_MODEL=voiceremote-llm -e ASR_THREADS=2 -e ZV_STEPS=4 '
       f'-e BARK_KEY={BARK_KEY} -e BARK_GROUP={BARK_GROUP} voiceremote:1')
out, err = run(c, cmd, 120)
print('id:', out.strip()[:16], err.strip()[:200], flush=True)

print('[4] wait', flush=True)
for i in range(20):
    time.sleep(4)
    out, _ = run(c, 'docker exec voiceremote python -c "import urllib.request;print(urllib.request.urlopen(\'http://127.0.0.1:3070/health\',timeout=4).read().decode())" 2>&1', 30)
    s = out.strip()
    if s.startswith('{'):
        print('  ', s[:200], flush=True)
        if '"asr": true' in s:
            break

print('[5] logs', flush=True)
out, _ = run(c, 'docker logs --tail 12 voiceremote 2>&1; echo ---; docker ps --format "{{.Names}} {{.Status}}"', 60)
print(out, flush=True)
c.close()
print('DONE', flush=True)
