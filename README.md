# voiceremote — 给老人用的电视语音遥控

不会用遥控器的老人，直接说话就能看直播、点播电视剧。

配合 [FongMi/TV](https://github.com/FongMi/TV)（TVBox 生态的播放器）使用：说话 → 识别 → 理解 → FongMi 播放。

**核心设计：APK 装一次就定版，之后所有维护只改服务端。**

## 架构

```
┌──────────────────────┐          ┌────────────────────────────┐
│ 电视 / 平板（定版）   │          │ 服务端（唯一维护点）        │
│                      │          │                            │
│ ① FongMi APK         │ ◄──────► │  asr_server.py  接口与调度  │
│    播放 / 剧集 / 历史 │  cast协议 │  rules.py       规则与话术  │
│                      │          │  rules.json     热改配置    │
│ ② voiceremote APK    │          │  channels_local.txt 频道表  │
│    只听 + 执行原语     │ ───────► │  voice_log.jsonl 对话日志   │
└──────────────────────┘   音频    └────────────────────────────┘
```

- **唤醒词识别**在设备本地跑（sherpa-onnx KWS，3.3M 模型），只听"小团小团"，命中才上传
- **语音识别**在服务端跑（sherpa-onnx + SenseVoice，离线），APK 不需要装 230MB 模型
- **意图理解**规则优先（~50ms），有歧义时才调大模型（~1.8s）
- **点播**走 FongMi 的 `do=cast` 投屏协议，FongMi 用自己的剧集链播放 ——
  自动下一集、历史续播、片头片尾跳过全部是原生行为

## APK 为什么能定版

APK 只认 6 种原语，不理解任何业务：

| 原语 | 作用 |
|---|---|
| `cast` | 让 FongMi 用自己的剧集链播放 |
| `push` | 直接推一个可播放地址（直播换台） |
| `control` | play / pause / next / prev / stop |
| `key` | 遥控按键 up/down/left/right/ok/back |
| `open` | 打开 FongMi |
| `volume` | 音量加 / 减 / 静音 |

服务端把"人话"编译成这串原语下发。所以加频道、换采集源、改说法、改播报语，
全部只改服务端。

## 快速开始

### 1. 服务端（Docker）

```bash
# 下载 SenseVoice 中文模型（约 230MB）
wget https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/\
sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2
tar xjf sherpa-onnx-sense-voice-*.tar.bz2 && mkdir -p model \
  && cp sherpa-onnx-sense-voice-*/model.int8.onnx sherpa-onnx-sense-voice-*/tokens.txt model/

# 构建并启动
docker build -t voiceremote:1 .
docker run -d --name voiceremote --restart unless-stopped --network host \
  -v $PWD/model:/model:ro -v $PWD/data:/data \
  -e ASR_MODEL_DIR=/model -e DATA_DIR=/data -e PORT=3070 \
  -e LLM_BASE=http://127.0.0.1:3065/v1 -e LLM_KEY=sk-xxx \
  -e LLM_MODEL=deepseek-v4.1-flash voiceremote:1

curl http://127.0.0.1:3070/health
# {"ok":true,"asr":true,...}
```

`LLM_BASE` 任意 OpenAI 兼容接口即可（DeepSeek / 通义 / 本地 Ollama 都行）。
不填 `LLM_KEY` 也能跑，只是失去模糊说法兜底和歧义判断能力。

### 2. FongMi 配置

在 FongMi 里把配置地址填成 `http://<服务端IP>:3070/tvbox.json`。
这个文件由服务端生成，包含采集站点和直播源。

### 3. 装 APK

```bash
bash tools/build_apk.sh     # 需要 JDK 21 + Android SDK build-tools 35
# 产物：dist/voiceremote.apk
```

装上后：授权麦克风 → 填服务端地址 → 点"开始免唤醒"。

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 健康状态，`asr` 字段判断模型是否就绪 |
| POST | `/voice` | 音频（WAV 或裸 PCM16 16k 单声道）→ 识别 + 意图 + steps |
| POST | `/intent` | `{"text":"看中央一台"}` → 意图 + steps（调试用） |
| GET | `/channels` | 当前频道表 |
| GET | `/channel?q=湖北卫视` | 单频道查询 |
| GET | `/search?q=父母爱情&ep=3` | 点播搜索 |
| GET | `/tvbox.json` | FongMi 配置 |
| GET | `/live.m3u` | 直播源清单 |
| GET | `/resume` | 续上次观看 |
| GET | `/logs?n=50&bad=1` | 对话日志，`bad=1` 只看没听懂的 |
| GET | `/rules` | 当前生效规则 |
| GET | `/reload` | 热加载 rules.json |

请求头 `X-TV-State`（URL 编码 JSON）传递电视当前状态，仅用于歧义判定。

**`steps` 是 APK 与服务端之间唯一的契约。**

## 维护

### 改老人说法（最常见）

编辑 `data/rules.json` 的 `corrections`：

```json
"corrections": {
  "吓一集": "下一集",
  "湖北省台": "湖北卫视"
}
```

```bash
curl http://<服务端IP>:3070/reload    # 立即生效，不用重启
```

### 改播报语

`rules.json` 的 `replies`。播报语就是 App 执行完动作后 TTS 说的确认话（"好的""下一集"）。

### 本地唤醒（KWS）

APK 内置关键词识别模型，**在设备上判断有没有喊"小团小团"**，命中后才上传音频。

| | 无 KWS | 有 KWS |
|---|---|---|
| 唤醒前上传 | 有人声就传整段 | **完全不传** |
| 服务端负载 | 每句话都跑 ASR | 只在唤醒后跑 |
| 误触发 | 电视台词能触发 | 精确匹配，基本不触发 |

模型 4.6MB（encoder 3.9MB + decoder 660KB + joiner 64KB），原生库 35.5MB，APK 合计约 17MB。

**关键词格式**（`android/assets/kws/keywords.txt`）：
```
x iǎo t uán x iǎo t uán @小团小团
x iǎo t uán @小团
```
必须按拼音音节空格分隔，且每个音节都要在 `tokens.txt` 里存在，否则加载失败。

**三层容错**：KWS 正常 → 只听唤醒词；KWS 初始化失败 → 退回服务端判断；连续漏检 3 次 → 放行一次。

APK 命中后通过 `X-Wake: 1` 请求头告诉服务端"已唤醒"，服务端跳过前缀校验。

### 权限与常驻（一键授权）

主界面点「一键完成所有授权」，按顺序自动串起来：

```
录音 + 通知（系统弹窗）
    ↓ 自动
悬浮窗（跳系统页，允许后返回）
    ↓ 自动
电池优化白名单（跳系统页，允许后返回）
```

后台常驻：前台服务 + `PARTIAL_WAKE_LOCK` + 电池白名单。**除非在 App 里点停止，否则一直跑。**

开机自启：`BootReceiver` 监听 `BOOT_COMPLETED` 等四个广播，默认自动启动。

### 唤醒词

`rules.json` 的 `wake_word`：

| 取值 | 行为 |
|---|---|
| `""`（默认） | 完全免唤醒，直接说指令 |
| `"小团小团"` | 必须先说这个词（默认值） |

注意：不能用"小度小度"，那是 DuerOS 的系统唤醒词，第三方 App 拿不到。

### 加频道

编辑 `data/channels_local.txt`，一行一个 `频道名,流地址`，然后重启容器。

### 用日志调优

每次识别都落在 `data/voice_log.jsonl`（2MB 滚动）。

```bash
curl 'http://<IP>:3070/logs?bad=1'     # 只看没听懂的
```

拿到识别错的原文 → 往 `corrections` 加一条 → `/reload`。这是提升方言识别最有效的办法。

## 已知限制

- **频道源易失效**：公开 IPTV 源随时挂，湖北卫视和部分央视台当前没有可用源。建议自建或抓取本地广电盒子地址。
- **`cast` 依赖配置地址一致**：`config_url` 必须与 FongMi 里填的完全一致，换地址要同步。
- **免唤醒会误触发**：电视外放声音大时可能自触发。可用 `wake_word` 或调高 APK 里的能量阈值缓解。
- **关屏常听靠 wakelock**，耗电比系统级远场唤醒高，且可能被省电策略杀掉，需加电池优化白名单。
- **不涉及版权内容**：本仓库只做语音控制层，播放内容来自用户自行配置的源。

## 致谢

- [FongMi/TV](https://github.com/FongMi/TV) — 播放底座，`do=cast` 协议让原生下集与历史成为可能
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) — 离线语音识别
- [SenseVoice](https://github.com/FunAudioLLM/SenseVoice) — 中英粤日韩识别模型

## 许可

MIT（不含 FongMi/TV 与第三方模型的代码）。
