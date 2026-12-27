# 复现交接 · 2026-12-27

当前阶段为 Windows 本地离线版已跑通并在线验证（仅监听 `127.0.0.1:5173`）。上游 Git 跟踪文件无改动，单机适配集中在 `Local/`。参见 [Local/README.md](README.md)。

## 已核实

- **原版基线构建与测试**：
  - Vue 3 构建成功，64 项单元测试及 5 项 Edge 浏览器测试通过；
  - Spring Boot 可执行 JAR 构建成功，开启 FFmpeg 媒体集成测试后 Java 644 项测试中 643 通过、0 失败、0 错误（1 项需专用 MySQL 空库测试跳过）。
- **推理可靠性与日志修复**：
  - 将 `worker.py` 升级为 loopback 常驻 `llama-server.exe`（Vulkan GPU `-ngl 99` 优先，自动回退 `-ngl 0` 与 `llama-completion.exe`，使用原生 `--reasoning-budget 0` 与 `response_format: json_object`，日志落盘至 `cache/llama.log`）；
  - 优化 `Engine.forPrompt()` 过滤图表坐标刻度与单字噪声、合并相邻指标键值对，并做跨帧增量提示，保留完整原始 `ocrTexts` 供核验；
  - 修复 `Desktop.java` 分片写入 `UT005005` 临时文件锁告警与 SSE 正常断开刷屏 `AsyncRequestNotUsableException`（实测均为 `0`）。
- **原版核心能力对齐验证**：
  - **AI 意图路由**（`POST /analysis/route`）：`LEARNING` / `REVIEW` / `CREATION` 三类测试目标均准确路由并附简短中文理由；
  - **四模式结构化 AgentLoop**：接入原版 `ModeRegistry`、`AgentLoopService` 与 `EvidenceVerificationService`，在多帧技术演示录屏实测 `GENERAL` 与 `LEARNING`（输出 `知识点大纲/重点难点/自测题与答案/易错点` 全部 4 段，`criticPassed=True`、`semanticStatus=MODEL_REVIEWED`、`contradictedClaims=0`）；
  - **本地语义向量检索 + 证据详情展开**：`BGE-small-zh-v1.5` 量化 ONNX（512 维）接入 `EmbeddingUtils`，非字面语义查询可召回相关片段，`GET /analysis/evidence-detail` 返回 HTTP `200`；
  - **多轮追问记忆**：`/analysis/follow-up` 持久化最近 10 轮至 `data/<id>/followup.json`，多轮指代追问命中；
  - **异步链接导入**：前端恢复链接导入框并实现 `/media/upload-url/jobs`（复用原版 `YtDlpUtils` + `yt-dlp`），实测 SSRF 内网地址拦截返回 `FAILED`。
- **独立复核脚本**：
  - `run.ps1 -CheckOnly` 通过（三模型 SHA-256、`yt-dlp`、RapidOCR / SenseVoice / BGE-ONNX）；
  - `.venv\Scripts\python.exe -B verify.py` 通过（内置样片哈希、5 帧、`中序 -> 24000ms`、HTTP 206 及上游 Java 测试计数）。

## 未验证范围

未实测公网受风控视频站点（需 cookies）实际下载、多小时 / 2 GB 超长视频、以及需要 Docker Compose 的原版分布式中间件（MySQL / Redis / RocketMQ / MinIO / Qdrant）。
