# 本地运行说明

上游基线提交：`a365b57b840e9090a46334a680244103b339e14a`。完整部署说明见 [Local/README.md](README.md)，验证记录见 [HANDOFF.md](HANDOFF.md)。

## 构建路径

- 原版 `client` 用 Node 22+ / npm，执行 `npm.cmd ci --ignore-scripts --no-audit --no-fund`、`npm.cmd test`、`npm.cmd run build`。设置 `CHROME_PATH` 为本机 Edge 可执行文件后可执行 `npm.cmd run test:browser`。
- 原版 `server` 用 JDK 21、Maven Wrapper 3.9.12。将 FFmpeg 和 ffprobe 加入当前进程 `PATH`，设置 `DOVIDEO_MEDIA_IT=1`，执行 `.\mvnw.cmd -s .mvn/central-settings.xml -B -ntp package`。
- 单机版开发在 `Local` 目录。使用 `uv` 创建 Python 3.13 虚拟环境并通过 `uv pip sync --python .venv/Scripts/python.exe requirements-lock.txt` 恢复依赖（包含 `rapidocr-onnxruntime`、`sherpa-onnx`、`yt-dlp==2026.12.12`、`tokenizers==1.0.1`）。
- 服务停止后执行 `node build.mjs`、`pwsh -NoProfile -File compile.ps1`、`pwsh -NoProfile -File run.ps1 -NoBrowser`。首次编译从原版 JAR 提取 `BOOT-INF/lib`、`BOOT-INF/classes/com`。切换上游版本需要重新提取对应依赖和类。编译时仅在 `generated` 内调整取帧参数，保留各帧实际时间。
- `Desktop.java` 实现本地 HTTP、分片上传、异步链接导入（`YtDlpUtils`）、SSE 进度、证据详情与本地持久化。`Engine.java` 连接原版视频处理、混合向量检索、`ModeRegistry` 四模式规范、`AgentLoopService` 与评估。`worker.py` 通过私有进程管道提供 `ocr`、`asr`、`embed`、`chat`、`chat_json` 能力，按需拉起 loopback 常驻 `llama-server.exe`（失败回退 `llama-completion.exe`）。

## 模型来源与校验

- [Qwen3-1.7B GGUF](https://huggingface.co/unsloth/Qwen3-1.7B-GGUF) 的 `Qwen3-1.7B-Q4_K_M.gguf` 保存为 `Qwen3.gguf`（1,107,409,472 字节）。
- [SenseVoice](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17) 的 `model.int8.onnx`、`tokens.txt` 保存在 `models/` 内。OCR 随 `rapidocr-onnxruntime` 安装。
- [BGE-small-zh-v1.5 ONNX](https://huggingface.co/Xenova/bge-small-zh-v1.5) 的 `model_quantized.onnx`（24,010,842 字节）与 `tokenizer.json` 保存在 `models/bge-small-zh-v1.5/`，供本地 512 维语义向量检索使用。
- [llama.cpp b13726](https://github.com/ggml-org/llama.cpp/releases/tag/b13726) 的 Windows Vulkan x64 包解压至 `llama/`。三个模型 SHA-256 均在 `run.ps1 -CheckOnly` 中核对。
