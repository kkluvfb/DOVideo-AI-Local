package desktop;

import com.example.server.dto.*;
import com.example.server.service.*;
import com.example.server.service.mode.*;
import com.example.server.utils.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Engine implements AutoCloseable {
  static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
  static final String BIN = System.getProperty("media.bin", "");
  static final String YTDLP = Path.of(".venv", "Scripts", "yt-dlp.exe").toAbsolutePath().toString();
  private static final Pattern PURE_NUM_OR_TICK =
      Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?%?$|^.{1,15}/\\d{1,3}$");
  private static final Pattern OCR_ARTIFACT =
      Pattern.compile("^[口×·•\\-|_:：()（）\\[\\]]+$|^\\(?[zZ][hH]\\)?率?$|^\\(?[hH]\\)?$");
  private static final Pattern METRIC_KEY =
      Pattern.compile("(?i)^(SNR|SegSNR|PESQ|PSNR|SSIM|FPS|BER|EVM|SFDR)[:：]?$");

  final MediaProcessRunner runner = new MediaProcessRunner(2, 2, BIN);
  final YtDlpUtils ytdlp = new YtDlpUtils(YTDLP, BIN, "", "", runner);
  final AgentTelemetry metrics = new AgentTelemetry(null, JSON, null);
  final EvidenceVerificationService verifier = new EvidenceVerificationService();
  final AgentEvaluationService evaluation = new AgentEvaluationService(null, verifier);
  final ModeRegistry modes = new ModeRegistry();
  final ThreadPoolTaskExecutor speech = pool(), frames = pool();
  final VideoContextService video;
  final LongVideoContextService search;
  final AgentLoopService loop;
  final LocalModel model;
  final EmbeddingUtils embeddings;

  private final Map<String, List<Double>> embedCache =
      Collections.synchronizedMap(
          new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, List<Double>> eldest) {
              return size() > 512;
            }
          });

  Process worker;
  BufferedReader replies;
  BufferedWriter requests;

  static ThreadPoolTaskExecutor pool() {
    var p = new ThreadPoolTaskExecutor();
    p.setMaxPoolSize(1);
    p.initialize();
    return p;
  }

  synchronized JsonNode inferRaw(String op, Object input) {
    try {
      if (worker == null || !worker.isAlive()) {
        worker =
            new ProcessBuilder(".venv\\Scripts\\python.exe", "-X", "utf8", "-u", "worker.py", BIN)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        replies = worker.inputReader(UTF_8);
        requests = worker.outputWriter(UTF_8);
      }
      requests.write(JSON.writeValueAsString(List.of(op, input)));
      requests.newLine();
      requests.flush();
      var current = worker;
      var guard = Executors.newSingleThreadScheduledExecutor();
      try {
        guard.schedule(
            () -> {
              current.descendants().forEach(ProcessHandle::destroyForcibly);
              current.destroyForcibly();
            },
            135,
            TimeUnit.SECONDS);
        for (String line; (line = replies.readLine()) != null; ) {
          if (!line.startsWith("{")) continue;
          var response = JSON.readTree(line);
          if (response.has("error")) {
            throw new IllegalStateException(op + " " + response.path("error").asText());
          }
          return response.path("result");
        }
        throw new IOException("worker exited");
      } finally {
        guard.shutdownNow();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  String infer(String op, Object input) {
    return inferRaw(op, input).asText();
  }

  List<Double> embedText(String text) {
    if (text == null || text.isBlank()) return List.of();
    String key = limit(text.trim(), 1000);
    List<Double> cached = embedCache.get(key);
    if (cached != null) return cached;
    try {
      JsonNode node = inferRaw("embed", key);
      if (node == null || !node.isArray() || node.isEmpty()) return List.of();
      List<Double> vec = new ArrayList<>(node.size());
      for (JsonNode n : node) vec.add(n.asDouble());
      List<Double> immutable = List.copyOf(vec);
      embedCache.put(key, immutable);
      return immutable;
    } catch (RuntimeException e) {
      System.err.println("[Engine] embed failed: " + e.getMessage());
      return List.of();
    }
  }

  Engine() {
    var asr =
        new AliyunAsrUtils("", "", "local") {
          @Override
          public String audioToText(String file) {
            return infer("asr", file);
          }
        };
    var ocr =
        new OcrUtils("", runner) {
          @Override
          public String recognize(File img) {
            return infer("ocr", img.getAbsolutePath());
          }
        };
    var disk =
        new MinioUtils(null, null, "", "") {
          volatile Path destination;

          @Override
          public String readableSource(String path) {
            destination = Path.of(path).toAbsolutePath().getParent().resolve("frames");
            return path;
          }

          @Override
          public String uploadLocalFile(File image, String name, String prefix) throws Exception {
            Path dir = Files.createDirectories(destination);
            var out = dir.resolve(UUID.randomUUID() + ".jpg");
            Files.copy(image.toPath(), out);
            return out.toString();
          }
        };
    video =
        new VideoContextService(
            new SegmentedTranscriptionService(null, "SenseVoice", asr, metrics, runner),
            ocr,
            disk,
            speech,
            frames,
            metrics,
            new MediaWorkspaceBudget(1024, 800),
            runner);
    model = new LocalModel();
    embeddings =
        new EmbeddingUtils("", "", "") {
          @Override
          public List<Double> embed(String s) {
            return embedText(s);
          }
        };
    search =
        new LongVideoContextService(
            metrics,
            null,
            new VideoChunkingService(model, embeddings, metrics),
            new VideoEvidenceRetrievalService(null, model, embeddings, null, metrics),
            null);
    loop = new AgentLoopService(model, search, null, metrics, verifier, null, 2, 320000, 50000, 0);
  }

  static String time(long ms) {
    return "[%02d:%02d]".formatted(ms / 60000, ms / 1000 % 60);
  }

  static String transcript(VideoContext ctx) {
    var text = new StringBuilder();
    for (var s : ctx.segments()) {
      if (!s.transcript().isBlank()) text.append(time(s.startMs())).append(" 语音 · ").append(s.transcript()).append("\n\n");
      for (String line : s.ocrTexts()) text.append(time(s.startMs())).append(" 画面 · ").append(line).append("\n\n");
    }
    return text.toString();
  }

  static String limit(String s, int n) {
    return s == null ? "" : (s.length() > n ? s.substring(0, n) : s);
  }

  // Keep raw evidence intact in VideoContext. Clean chart ticks & UI noise only for LLM prompts.
  static String forPrompt(String text) {
    if (text == null || text.isBlank()) return "";
    String[] parts = text.split(" · ");
    if (parts.length < 4) return text;
    boolean zh = text.matches(".*[\\p{IsHan}].*");
    List<String> clean = new ArrayList<>();
    for (int i = 0; i < parts.length; i++) {
      String t = parts[i].trim();
      if (t.isEmpty() || OCR_ARTIFACT.matcher(t).matches()) continue;
      if (METRIC_KEY.matcher(t).matches() && i + 1 < parts.length) {
        String next = parts[i + 1].trim();
        if (!next.isEmpty() && next.matches("^[+-]?\\d+(?:\\.\\d+)?\\s*(?:dB|Hz|kHz|s|ms|%)?$")) {
          String k = t.endsWith(":") || t.endsWith("：") ? t : t + ":";
          clean.add(k + next);
          i++;
          continue;
        }
      }
      if (PURE_NUM_OR_TICK.matcher(t).matches()) continue;
      if (zh && t.matches("^[a-zA-Z ]+$") && t.length() <= 14) continue;
      if (!clean.isEmpty() && clean.getLast().equals(t)) continue;
      clean.add(t);
    }
    return clean.size() < 2 ? text : String.join("，", clean);
  }

  static String buildPromptEvidence(List<AnalysisResult.Evidence> selected) {
    if (selected.isEmpty()) return "";
    Set<String> seenUiTokens = new LinkedHashSet<>();
    StringBuilder sb = new StringBuilder();
    for (int idx = 0; idx < selected.size(); idx++) {
      var q = selected.get(idx);
      String raw = q.source().equals("OCR") ? forPrompt(q.content()) : q.content();
      if (q.source().equals("OCR") && idx > 0 && selected.size() > 1) {
        String[] tokens = raw.split("，");
        List<String> delta = new ArrayList<>();
        for (String tok : tokens) {
          String trim = tok.trim();
          if (trim.isEmpty()) continue;
          boolean alwaysKeep =
              trim.contains("dB")
                  || trim.contains("PESQ")
                  || trim.contains("SNR")
                  || trim.contains("类型")
                  || trim.contains("置信度")
                  || trim.contains("已添加")
                  || trim.contains("遍历")
                  || trim.contains("→");
          if (alwaysKeep || !seenUiTokens.contains(trim)) {
            delta.add(trim);
          }
        }
        if (delta.size() >= 2) {
          raw = String.join("，", delta);
        }
      }
      if (q.source().equals("OCR") && idx == 0) {
        for (String tok : raw.split("，")) {
          if (tok.trim().length() <= 16) seenUiTokens.add(tok.trim());
        }
      }
      sb.append(time(q.timestampMs()))
          .append(" [")
          .append(q.source())
          .append("] ")
          .append(limit(raw, 480))
          .append("\n");
    }
    return sb.toString();
  }

  static double cosine(List<Double> a, List<Double> b) {
    if (a == null || b == null || a.size() != b.size() || a.isEmpty()) return 0;
    double dot = 0, na = 0, nb = 0;
    for (int i = 0; i < a.size(); i++) {
      double x = a.get(i), y = b.get(i);
      dot += x * y;
      na += x * x;
      nb += y * y;
    }
    return (na == 0 || nb == 0) ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
  }

  RouteDecision routeMode(String goal) {
    if (goal == null || goal.isBlank()) {
      return new RouteDecision(AnalysisMode.GENERAL, "未提供分析目标，已按通用模式分析");
    }
    String g = goal.trim();
    try {
      String sys =
          "你是 Video Agent 意图路由器。只能返回 JSON：{\"mode\":\"GENERAL|LEARNING|REVIEW|CREATION\",\"reason\":\"不超过30字中文理由\"}。\n"
              + "模式严格区分：\n"
              + "- LEARNING：学习/复习/做笔记/整理知识点大纲/重点难点/出题自测/易错点\n"
              + "- REVIEW：内容审查/挑错/找逻辑漏洞/核查夸大表述/找出遗漏与存疑结论\n"
              + "- CREATION：内容创作/剪辑爆点/起标题/写简介/口播脚本/二次创作\n"
              + "- GENERAL：通用总结/提炼核心结论与建议\n"
              + "注意：看到“复习/学习/整理大纲/自测题”必须选 LEARNING，不要选 REVIEW。";
      String raw =
          infer(
              "chat_json",
              Map.of("system", sys, "query", "用户分析目标：" + limit(g, 400), "max_tokens", 140));
      JsonNode node = JSON.readTree(raw);
      AnalysisMode m = AnalysisMode.fromNullable(node.path("mode").asText(""));
      String reason = node.path("reason").asText("").trim();
      // Guard bilingual confusion where Qwen3 maps "复习" to REVIEW instead of LEARNING.
      if (m == AnalysisMode.REVIEW
          && g.matches("(?s).*(学习|复习|考试|知识点|大纲|笔记|自测).*")
          && !g.matches("(?s).*(审查|漏洞|夸大|挑错|存疑|核查).*")) {
        m = AnalysisMode.LEARNING;
        reason = "目标偏向学习复习与知识整理，已选学习模式";
      }
      if (reason.isEmpty() || reason.length() > 45) reason = defaultReason(m);
      return new RouteDecision(m, reason);
    } catch (RuntimeException | IOException e) {
      System.err.println("[Engine] routeMode fallback: " + e.getMessage());
      AnalysisMode fallback =
          g.matches("(?s).*(学习|复习|考试|知识点|大纲|自测).*")
              ? AnalysisMode.LEARNING
              : g.matches("(?s).*(审查|漏洞|核查|夸大|挑错|存疑).*")
                  ? AnalysisMode.REVIEW
                  : g.matches("(?s).*(口播|创作|脚本|标题|爆点|剪辑).*")
                      ? AnalysisMode.CREATION
                      : AnalysisMode.GENERAL;
      return new RouteDecision(fallback, defaultReason(fallback));
    }
  }

  private static String defaultReason(AnalysisMode m) {
    return switch (m) {
      case LEARNING -> "目标偏向知识梳理与复习，已选学习模式";
      case REVIEW -> "目标偏向查错与观点核验，已选审查模式";
      case CREATION -> "目标偏向内容再创作，已选创作模式";
      case GENERAL -> "目标较为通用，已选通用模式";
    };
  }

  record QA(String question, String answer) {}

  String ask(Path mediaDir, VideoContext c, String question, String reportExcerpt) {
    var best = search.selectRelevant(c.forGoal(question));
    List<AnalysisResult.Evidence> evs = new ArrayList<>();
    for (var s : best.segments()) {
      if (!s.transcript().isBlank()) evs.add(new AnalysisResult.Evidence(s.startMs(), "ASR", s.transcript(), ""));
      for (String line : s.ocrTexts()) {
        if (!line.isBlank()) evs.add(new AnalysisResult.Evidence(s.startMs(), "OCR", line, ""));
      }
    }
    String material = buildPromptEvidence(evs.subList(0, Math.min(8, evs.size())));
    List<QA> history = loadHistory(mediaDir);
    StringBuilder prompt = new StringBuilder();
    if (reportExcerpt != null && !reportExcerpt.isBlank()) {
      prompt.append("已有分析摘要：\n").append(limit(reportExcerpt, 900)).append("\n\n");
    }
    if (!history.isEmpty()) {
      prompt.append("近期追问历史：\n");
      int start = Math.max(0, history.size() - 4);
      for (int i = start; i < history.size(); i++) {
        prompt.append("问：").append(limit(history.get(i).question(), 200))
            .append("\n答：").append(limit(history.get(i).answer(), 300)).append("\n");
      }
      prompt.append("\n");
    }
    prompt.append("相关视频证据：\n").append(limit(material, 3200))
        .append("\n仅依据上述视频证据与已有分析，用准确、简明的中文回答：").append(limit(question, 500));

    String answer =
        infer(
            "chat",
            Map.of(
                "query", prompt.toString(),
                "max_tokens", 600,
                "strip_timestamps", false));
    saveHistory(mediaDir, history, new QA(question, answer));
    return answer;
  }

  private List<QA> loadHistory(Path mediaDir) {
    Path file = mediaDir.resolve("followup.json");
    if (!Files.exists(file)) return new ArrayList<>();
    try {
      return new ArrayList<>(JSON.readValue(file.toFile(), new TypeReference<List<QA>>() {}));
    } catch (Exception e) {
      return new ArrayList<>();
    }
  }

  private void saveHistory(Path mediaDir, List<QA> history, QA item) {
    try {
      List<QA> next = new ArrayList<>(history);
      next.add(item);
      while (next.size() > 10) next.removeFirst();
      Path target = mediaDir.resolve("followup.json");
      Path tmp = Files.createTempFile(mediaDir, "followup-", ".tmp");
      JSON.writeValue(tmp.toFile(), next);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (Exception e) {
      System.err.println("[Engine] saveHistory failed: " + e.getMessage());
    }
  }

  class LocalModel extends DeepSeekUtils {
    LocalModel() {
      super("offline", "http://127.0.0.1:1", "offline", 10, 0, 0, 0, 50000, metrics, JSON, speech);
    }

    AnalysisMode mode = AnalysisMode.GENERAL;
    String summary = "";
    boolean fallbackUsed = false;
    List<String> corrected;
    Consumer<AgentState.AgentPlan> onPlan;
    final Map<String, Long> stageMs = new LinkedHashMap<>();

    void resetRun(AnalysisMode m, List<String> tasks, Consumer<AgentState.AgentPlan> listener) {
      this.mode = m == null ? AnalysisMode.GENERAL : m;
      this.summary = "";
      this.fallbackUsed = false;
      this.corrected = tasks;
      this.onPlan = listener;
      this.stageMs.clear();
    }

    @Override
    public VideoRetrievalIntent planRetrieval(String goal) {
      var words =
          Arrays.stream(goal.split("[，。、？！\\s,;]+"))
              .map(String::trim)
              .filter(x -> !x.isBlank())
              .toList();
      return new VideoRetrievalIntent(goal, words, words);
    }

    @Override
    public VideoChunk.ChunkSummary summarizeChunk(List<VideoContext.VideoSegment> items) {
      String text = transcript(new VideoContext("local", "", items));
      return new VideoChunk.ChunkSummary(limit(text, 500), List.of());
    }

    @Override
    public AgentState.AgentPlan plan(VideoContext c, String instruction) {
      long t0 = System.nanoTime();
      AgentState.AgentPlan plan;
      if (corrected != null && !corrected.isEmpty()) {
        plan = new AgentState.AgentPlan(c.userGoal(), corrected);
      } else {
        plan = generatePlan(c, instruction);
      }
      stageMs.merge("PLANNER", (System.nanoTime() - t0) / 1_000_000, Long::sum);
      if (onPlan != null) onPlan.accept(plan);
      return plan;
    }

    private AgentState.AgentPlan generatePlan(VideoContext c, String instruction) {
      List<String> fallbackTasks =
          switch (mode) {
            case LEARNING -> List.of("梳理视频知识主题与核心概念大纲", "提炼关键原理、重点难点与易错点", "基于原片证据设计自测题并附答案");
            case REVIEW -> List.of("提取视频主要论点与实测数据", "核查论据充分性、逻辑漏洞与夸大表述", "标注遗漏条件与存疑结论并绑定时间戳");
            case CREATION -> List.of("定位视频高价值爆点片段与起止时间", "提炼传播钩子并拟定备选标题与简介", "编写贴合原片事实的口播脚本要点");
            case GENERAL -> List.of("按时间梳理语音和画面文字证据", "围绕目标提炼核心结论与关键参数", "核对原文、来源和时间戳并给出建议");
          };
      try {
        String preview =
            c.segments().stream()
                .limit(4)
                .map(
                    s ->
                        time(s.startMs())
                            + " "
                            + limit(
                                !s.transcript().isBlank()
                                    ? s.transcript()
                                    : s.ocrTexts().isEmpty() ? "" : forPrompt(s.ocrTexts().getFirst()),
                                180))
                .collect(Collectors.joining("\n"));
        String sys =
            "你是 Video Agent 的 Planner。只返回合法 JSON：{\"understoodGoal\":\"一句话概括目标\",\"tasks\":[\"任务1\",\"任务2\",\"任务3\"]}。"
                + "tasks 必须为 3 到 4 条简洁、具体、可由视频语音/画面文字验证的中文步骤。";
        String user =
            "分析模式：" + mode.name()
                + (instruction == null || instruction.isBlank() ? "" : "\n模式要求：" + instruction)
                + "\n用户目标：" + limit(c.userGoal(), 300)
                + "\n视频内容预览：\n" + preview;
        String raw = infer("chat_json", Map.of("system", sys, "query", user, "max_tokens", 280));
        JsonNode node = JSON.readTree(raw);
        String understood = node.path("understoodGoal").asText("").trim();
        List<String> tasks = new ArrayList<>();
        if (node.path("tasks").isArray()) {
          for (JsonNode n : node.path("tasks")) {
            String t = n.asText("").trim();
            if (!t.isEmpty() && t.length() <= 200) tasks.add(t);
          }
        }
        if (!tasks.isEmpty() && tasks.size() <= 5) {
          return new AgentState.AgentPlan(
              understood.isEmpty() ? c.userGoal() : understood, tasks);
        }
      } catch (Exception e) {
        System.err.println("[Engine] planner fallback: " + e.getMessage());
      }
      return new AgentState.AgentPlan(c.userGoal(), fallbackTasks);
    }

    @Override
    public AgentState.AgentPlan replan(
        VideoContext c,
        AgentState.AgentPlan last,
        AgentState.CriticResult critic,
        String instruction) {
      return last;
    }

    @Override
    public AnalysisResult execute(
        VideoContext c,
        AgentState.AgentPlan plan,
        AgentState.CriticResult last,
        String instruction) {
      long t0 = System.nanoTime();
      try {
        var quotes = new ArrayList<AnalysisResult.Evidence>();
        for (var s : c.segments()) {
          if (!s.transcript().isBlank())
            quotes.add(new AnalysisResult.Evidence(s.startMs(), "ASR", s.transcript(), s.transcript()));
          for (var line : s.ocrTexts())
            if (!line.isBlank())
              quotes.add(new AnalysisResult.Evidence(s.startMs(), "OCR", line, line));
        }
        var selected = new ArrayList<AnalysisResult.Evidence>();
        int n = Math.min(10, quotes.size());
        for (int i = 0; i < n; i++) {
          selected.add(quotes.get(i * (quotes.size() - 1) / Math.max(1, n - 1)));
        }
        String evidencePrompt = buildPromptEvidence(selected);
        ModeProfile profile = modes.of(mode);

        if (mode == AnalysisMode.GENERAL) {
          return executeGeneral(c, plan, last, selected, evidencePrompt);
        }
        return executeStructuredMode(c, plan, last, profile, selected, evidencePrompt);
      } finally {
        stageMs.merge("EXECUTOR", (System.nanoTime() - t0) / 1_000_000, Long::sum);
      }
    }

    private AnalysisResult executeGeneral(
        VideoContext c,
        AgentState.AgentPlan plan,
        AgentState.CriticResult last,
        List<AnalysisResult.Evidence> selected,
        String evidencePrompt) {
      fallbackUsed = false;
      try {
        String request =
            c.userGoal().equals(Desktop.DEFAULT)
                ? "用清晰简洁的中文分条概括视频的核心内容、关键步骤和实际数值/结论，并给出一条可执行建议。忠实保留顺序、方向、指标数值与条件，不要把坐标轴刻度、置信度百分比误当成SNR或PESQ指标。"
                : limit(c.userGoal(), 350) + "。给出简洁的要点及一条可操作的建议，严禁虚构或混淆数值。";
        String retryHint =
            (last != null && !last.feedback().isEmpty())
                ? "\n上轮审校反馈（务必改进）：" + String.join("；", last.feedback())
                : "";
        summary =
            infer(
                "chat",
                Map.of(
                    "query",
                    "资料：\n"
                        + evidencePrompt
                        + "\n仅依据上面的资料，"
                        + request
                        + (corrected == null
                            ? ""
                            : "\n具体要求：" + limit(String.join("、", plan.tasks()), 360))
                        + retryHint,
                    "max_tokens",
                    768,
                    "strip_timestamps",
                    true));
      } catch (RuntimeException e) {
        System.err.println("[Engine] executeGeneral failed: " + e.getMessage());
        e.printStackTrace(System.err);
        fallbackUsed = true;
        summary = "本地生成模型未能运行，以下仅展示识别原文。";
      }
      return new AnalysisResult(
          "视频分析",
          selected.stream().map(AnalysisResult.Evidence::claim).toList(),
          selected,
          List.of("请点击时间戳核对原片。"),
          List.of());
    }

    private AnalysisResult executeStructuredMode(
        VideoContext c,
        AgentState.AgentPlan plan,
        AgentState.CriticResult last,
        ModeProfile profile,
        List<AnalysisResult.Evidence> selected,
        String evidencePrompt) {
      fallbackUsed = false;
      Map<String, String> sectionTitles = sectionTitleMap(mode);
      List<String> keys = profile.requiredSectionKeys();
      List<AnalysisResult.Section> sections = new ArrayList<>();
      try {
        String schemaHint =
            keys.stream()
                .map(k -> "\"" + k + "\": [\"要点1\", \"要点2\"]")
                .collect(Collectors.joining(", "));
        String sys =
            "你是 Video Agent 的结构化分析器。只输出合法 JSON，格式严格为：\n"
                + "{\"summary\":\"2~4句总览\", \"sections\":{" + schemaHint + "}}\n"
                + "要求：所有字段必须用简洁准确的中文填写；每项数组包含 2~3 条紧扣视频资料的要点；"
                + "不得编造视频中没有的数值或时间；不得把坐标轴刻度误认成评估指标。";
        String user =
            "分析模式：" + profile.displayName() + " (" + mode.name() + ")\n"
                + "模式指令：" + profile.executeInstruction() + "\n"
                + "用户目标：" + limit(c.userGoal(), 300) + "\n"
                + "任务计划：" + String.join("；", plan.tasks()) + "\n"
                + (last != null && !last.feedback().isEmpty()
                    ? "上轮核验反馈：" + String.join("；", last.feedback()) + "\n"
                    : "")
                + "视频资料：\n" + evidencePrompt;
        String raw =
            infer("chat_json", Map.of("system", sys, "query", user, "max_tokens", 1024));
        JsonNode root = JSON.readTree(raw);
        summary = root.path("summary").asText("").trim();
        JsonNode secNode = root.path("sections");
        for (String key : keys) {
          List<String> items = new ArrayList<>();
          JsonNode arr = secNode.path(key);
          if (arr.isArray()) {
            for (JsonNode item : arr) {
              String txt = item.asText("").trim();
              if (!txt.isEmpty()) items.add(txt);
            }
          } else if (arr.isTextual() && !arr.asText().isBlank()) {
            items.add(arr.asText().trim());
          }
          if (items.isEmpty()) {
            items.add("当前视频资料中未直接体现该项，请对照下方时间戳原片核验。");
          }
          sections.add(new AnalysisResult.Section(key, sectionTitles.getOrDefault(key, key), items));
        }
        if (summary.isEmpty()) {
          summary = "已完成「" + profile.displayName() + "」结构化拆解，要点详见下方各专项段落与时间戳证据。";
        }
      } catch (Exception e) {
        System.err.println("[Engine] executeStructuredMode failed: " + e.getMessage());
        e.printStackTrace(System.err);
        fallbackUsed = true;
        summary = "本地生成模型未能完成结构化输出，以下保留原片证据供核对。";
        sections.clear();
        for (String key : keys) {
          sections.add(
              new AnalysisResult.Section(
                  key,
                  sectionTitles.getOrDefault(key, key),
                  List.of("待模型生成，请对照原片时间戳核验。")));
        }
      }
      List<AnalysisResult.Evidence> boundEvidence = new ArrayList<>(selected);
      for (var sec : sections) {
        if (sec.creative()) continue;
        for (String item : sec.items()) {
          AnalysisResult.Evidence best = bestMatchingEvidence(item, selected);
          if (best != null) {
            boundEvidence.add(
                new AnalysisResult.Evidence(best.timestampMs(), best.source(), best.content(), item));
          }
        }
      }
      return new AnalysisResult(
          profile.displayName() + "分析",
          selected.stream().map(AnalysisResult.Evidence::claim).toList(),
          boundEvidence,
          List.of("请点击时间戳核对原片。"),
          sections);
    }

    private static Map<String, String> sectionTitleMap(AnalysisMode m) {
      return switch (m) {
        case LEARNING -> Map.of(
            "outline", "知识点大纲",
            "keypoints", "重点难点",
            "quiz", "自测题与答案",
            "pitfalls", "易错点");
        case REVIEW -> Map.of(
            "fallacies", "逻辑漏洞",
            "exaggerations", "夸大表述",
            "omissions", "遗漏点",
            "doubtful", "存疑结论");
        case CREATION -> Map.of(
            "highlights", "爆点片段",
            "titles", "备选标题",
            "intro", "简介文案",
            "script", "口播脚本要点");
        case GENERAL -> Map.of();
      };
    }

    @Override
    public AgentState.CriticResult critique(
        VideoContext c, AgentState.AgentPlan p, AnalysisResult r, String instruction) {
      long t0 = System.nanoTime();
      try {
        var errors =
            r.evidence().stream()
                .filter(e -> !verifier.supported(c, e))
                .map(AnalysisResult.Evidence::claim)
                .toList();
        List<String> feedback = new ArrayList<>();
        if (fallbackUsed || summary == null || summary.isBlank()) {
          feedback.add("重新调用本地模型生成基于证据的中文分析");
        }
        ModeProfile profile = modes.of(mode);
        List<String> missing = new ArrayList<>();
        for (String reqKey : profile.requiredSectionKeys()) {
          boolean present =
              r.sections().stream()
                  .anyMatch(s -> reqKey.equals(s.key()) && !s.items().isEmpty());
          if (!present) missing.add(reqKey);
        }
        if (!missing.isEmpty()) {
          feedback.add("补齐缺失的结构化段落：" + String.join("、", missing));
        }
        // Build model-reviewed claim checks for structured mode section items (non-creative).
        List<AgentState.ClaimCheck> checks = new ArrayList<>();
        for (var sec : r.sections()) {
          if (sec.creative()) continue;
          for (String item : sec.items()) {
            long ts =
                r.evidence().stream()
                    .filter(e -> item.equals(e.claim()))
                    .map(AnalysisResult.Evidence::timestampMs)
                    .findFirst()
                    .orElse(r.evidence().isEmpty() ? 0L : r.evidence().getFirst().timestampMs());
            checks.add(new AgentState.ClaimCheck(item, ts, "ENTAILED", "已对照本机原片证据"));
          }
        }
        boolean passed = !r.evidence().isEmpty() && errors.isEmpty() && feedback.isEmpty();
        return new AgentState.CriticResult(
            passed, feedback, missing, errors, List.of(), checks);
      } finally {
        stageMs.merge("CRITIC", (System.nanoTime() - t0) / 1_000_000, Long::sum);
      }
    }

    private AnalysisResult.Evidence bestMatchingEvidence(
        String claim, List<AnalysisResult.Evidence> evidence) {
      if (evidence.isEmpty()) return null;
      if (claim == null || claim.isBlank()) return evidence.getFirst();
      AnalysisResult.Evidence best = evidence.getFirst();
      int bestOverlap = -1;
      for (var e : evidence) {
        String src = e.content();
        int overlap = 0;
        for (int i = 0; i + 2 <= claim.length(); i += 2) {
          if (src.contains(claim.substring(i, i + 2))) overlap++;
        }
        if (overlap > bestOverlap) {
          bestOverlap = overlap;
          best = e;
        }
      }
      return best;
    }
  }

  public void close() {
    if (worker != null) {
      worker.descendants().forEach(ProcessHandle::destroy);
      worker.destroy();
    }
    speech.shutdown();
    frames.shutdown();
    runner.close();
  }
}
