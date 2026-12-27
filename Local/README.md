# DOVideo-AI · Windows 本地离线版 (`Local/`)

本目录为 [Xiaoc7r/DOVideo-AI](https://github.com/Xiaoc7r/DOVideo-AI) 的 **Windows 零 Docker 单机离线适配版**，保留原版 Vue 3 前端、Spring Boot 3.5.9 / Java 21 后端与核心 `AgentLoopService` / `ModeRegistry` / `EvidenceVerificationService` / `YtDlpUtils` 编排能力，无需配置 MySQL、Redis、RocketMQ、MinIO、Qdrant 或云端 API Key，即可在本地跑通完整视频分析闭环。

## 核心能力

- **单机免登录工作台**：基于原版 Vue 3 工作台构建，支持 5 MiB 分片断点续传（最大 2 GB）与异步视频链接导入（`yt-dlp` + 内置 SSRF 内网地址拦截）。
- **本地音视频多模态解析**：FFmpeg 抽帧分段 + RapidOCR 画面文字识别 + SenseVoice 本地离线语音转写。
- **语义 + 关键词混合检索**：本地 512 维 `BGE-small-zh-v1.5` 量化 ONNX 嵌入接入原版 `EmbeddingUtils`，精确关键词优先、语义向量兜底，支持点击命中卡片展开完整原文（`/analysis/evidence-detail`）并精准跳转原片回放。
- **完整四模式受控 Agent**：基于常驻 loopback `llama-server`（Vulkan GPU 优先，自动回退 CPU 与 `llama-completion`）运行 `Qwen3-1.7B`，支持：
  - **AI 意图路由**（`/analysis/route` 返回模式与理由）
  - **LLM Planner 任务拆解与手工改计划重跑**
  - **四模式结构化产物**：通用（`GENERAL`）、学习（`LEARNING`：大纲 / 重点难点 / 自测题 / 易错点）、审查（`REVIEW`：逻辑漏洞 / 夸大表述 / 遗漏点 / 存疑结论）、创作（`CREATION`：爆点片段 / 备选标题 / 简介 / 口播脚本）
  - **Critic 证据绑定核验** + 分阶段耗时轨迹（`VIDEO_CONTEXT` / `PLANNER` / `EXECUTOR` / `CRITIC`）
  - **多轮连续追问**（按视频持久化最近 10 轮问答）

## 目录结构（仓库跟踪文件）

| 文件 | 作用 |
| :--- | :--- |
| `Desktop.java` | 单机版 Spring Boot / Undertow 入口、分片与链接导入、SSE 进度、证据检索与本地持久化 |
| `Engine.java` | 桥接原版 `VideoContextService` / `LongVideoContextService` / `AgentLoopService` / `ModeRegistry` / `EvidenceVerificationService` |
| `worker.py` | 私有管道离线推理进程（RapidOCR、SenseVoice、BGE-ONNX、常驻 `llama-server`） |
| `build.mjs` / `compile.ps1` | 前端离线版构建脚本与 Java 增量编译脚本 |
| `run.ps1` / `*.bat` | 环境自检、一键启动、停止服务脚本 |
| `verify.py` | 只读独立复核脚本（核验样片哈希、抽帧、报告、检索、HTTP 206 与上游 Java 测试） |
| `requirements.txt` / `requirements-lock.txt` | Python 虚拟环境依赖及锁定版本 |

> 大体积模型文件（`Qwen3.gguf`、`models/`、`llama/`）、Python 虚拟环境（`.venv/`）、运行数据（`data/`）与日志（`cache/`）已通过 `.gitignore` 排除，不入版本库。

## 本地部署与构建步骤

### 1. 前置环境
- **JDK 21**、**Node.js 22+**、**Python 3.13**（推荐 `uv`）、**FFmpeg**（含 `ffprobe`）、**PowerShell 7 (`pwsh`)**

### 2. 构建原版前后端基线
```powershell
# 1) 构建原版前端依赖
cd client
npm ci --ignore-scripts --no-audit --no-fund
npm run build

# 2) 构建原版后端可执行 JAR（确保 ffmpeg/ffprobe 在 PATH 中）
cd ../server
.\mvnw.cmd -s .mvn/central-settings.xml -B -ntp package -DskipTests
```

### 3. 准备 `Local/` Python 环境与离线模型
```powershell
cd ../Local
uv venv .venv
uv pip sync --python .venv/Scripts/python.exe requirements-lock.txt
```

按以下路径放置离线模型与推理二进制：
1. **LLM（Qwen3-1.7B Q4_K_M）**：从 [unsloth/Qwen3-1.7B-GGUF](https://huggingface.co/unsloth/Qwen3-1.7B-GGUF) 下载 `Qwen3-1.7B-Q4_K_M.gguf` 保存为 `Local/Qwen3.gguf`
2. **llama.cpp**：从 [ggml-org/llama.cpp Releases](https://github.com/ggml-org/llama.cpp/releases) 下载 Windows Vulkan x64 压缩包并解压至 `Local/llama/`（需包含 `llama-server.exe` 与 `llama-completion.exe`）
3. **ASR（SenseVoice）**：从 [csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17) 下载 `model.int8.onnx` 与 `tokens.txt` 放入 `Local/models/`
4. **Embedding（BGE-small-zh-v1.5 量化 ONNX）**：从 [Xenova/bge-small-zh-v1.5](https://huggingface.co/Xenova/bge-small-zh-v1.5) 下载 `onnx/model_quantized.onnx` 与 `tokenizer.json` 放入 `Local/models/bge-small-zh-v1.5/`

### 4. 编译并启动
```powershell
cd Local
node build.mjs
pwsh -NoProfile -File compile.ps1
pwsh -NoProfile -File run.ps1 -CheckOnly
pwsh -NoProfile -File run.ps1
```
也可直接双击 `Local/` 目录下的 `0_环境自检.bat`、`1_启动视频分析.bat`、`2_停止本地服务.bat`。服务仅监听 `http://127.0.0.1:5173/`。

## 致谢与许可

本项目派生自开源项目 [Xiaoc7r/DOVideo-AI](https://github.com/Xiaoc7r/DOVideo-AI)，遵循原仓库 [MIT License](../LICENSE)。
