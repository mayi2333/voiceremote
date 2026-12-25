FROM python:3.12-slim

# 只装推理所需的三个包，镜像约 250MB
RUN pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple \
    sherpa-onnx numpy pypinyin edge-tts

WORKDIR /app
COPY server/asr_server.py /app/asr_server.py
COPY server/rules.py /app/rules.py

ENV ASR_MODEL_DIR=/model \
    DATA_DIR=/data \
    PORT=3070 \
    ASR_THREADS=2

EXPOSE 3070

# 模型与数据都从外部挂载，重建镜像不影响已积累的规则与日志
VOLUME ["/model", "/data"]

CMD ["python", "-u", "/app/asr_server.py"]
