package desktop;

import com.example.server.dto.*;
import com.example.server.service.mode.ModeProfile;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.*;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.http.*;
import org.springframework.core.io.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.nio.file.*;
import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.time.*;
import java.util.stream.*;
import static desktop.Engine.*;
import static java.nio.file.Files.*;

@SpringBootConfiguration
@ImportAutoConfiguration({
  ServletWebServerFactoryAutoConfiguration.class,
  DispatcherServletAutoConfiguration.class,
  WebMvcAutoConfiguration.class,
  MultipartAutoConfiguration.class,
  JacksonAutoConfiguration.class,
  HttpMessageConvertersAutoConfiguration.class,
  ErrorMvcAutoConfiguration.class
})
@RestController
public class Desktop {
  static final Path ROOT = Path.of("data").toAbsolutePath();
  static final String HOST = "127.0.0.1:5173";
  static final String DEFAULT = "理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议";
  static final Engine engine = new Engine();
  static final ExecutorService queue = Executors.newSingleThreadExecutor();
  static final ExecutorService importPool = Executors.newFixedThreadPool(2);
  static final Map<String, Job> jobs = new ConcurrentHashMap<>();
  static final Map<String, ImportJob> importJobs = new ConcurrentHashMap<>();
  static final long CHUNK = 5242880L;

  public static void main(String[] args) throws Exception {
    createDirectories(ROOT);
    createDirectories(ROOT.resolve("uploads"));
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  queue.shutdownNow();
                  importPool.shutdownNow();
                  engine.close();
                }));
    SpringApplication.run(
        Desktop.class,
        "--spring.config.name=dovideo-desktop",
        "--server.address=127.0.0.1",
        "--server.port=5173",
        "--spring.web.resources.static-locations=" + Path.of("web").toAbsolutePath().toUri(),
        "--spring.servlet.multipart.max-file-size=6MB",
        "--spring.servlet.multipart.max-request-size=7MB",
        "--server.undertow.threads.io=2",
        "--server.undertow.threads.worker=16",
        "--server.max-http-request-header-size=48KB");
  }

  @Bean
  Filter localOnly() {
    return (req, res, chain) -> {
      var request = (HttpServletRequest) req;
      var response = (HttpServletResponse) res;
      String origin = request.getHeader("Origin"), site = request.getHeader("Sec-Fetch-Site");
      boolean home = "GET".equals(request.getMethod()) && "/".equals(request.getRequestURI());
      if (!HOST.equals(request.getHeader("Host"))
          || (!home
              && ((origin != null && !origin.equals("http://" + HOST))
                  || (site != null && !Set.of("same-origin", "none").contains(site))))) {
        response.setStatus(403);
        return;
      }
      response.setHeader("X-Content-Type-Options", "nosniff");
      response.setHeader(
          "Content-Security-Policy",
          "default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; media-src 'self' blob:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'");
      response.setHeader("Cache-Control", "no-store");
      chain.doFilter(req, res);
    };
  }

  @GetMapping("/health")
  Object health() {
    return Map.of("code", 0, "message", "success", "data", "UP", "edition", "DOVideo-Local");
  }

  @ExceptionHandler(AsyncRequestNotUsableException.class)
  void ignoreSseDisconnect() {
    // Client closed SSE connection normally; do not pollute err.log.
  }

  @ExceptionHandler(NoSuchElementException.class)
  ResponseEntity<String> notFound(NoSuchElementException e) {
    return ResponseEntity.status(404).body(e.getMessage() == null ? "资源不存在" : e.getMessage());
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<String> error(Exception e) {
    System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage() + " at " + e.getStackTrace()[0]);
    if (e instanceof IllegalArgumentException) {
      String msg = e.getMessage();
      return ResponseEntity.badRequest()
          .body(msg != null && !msg.isBlank() ? msg : "参数或视频格式无效，请重新选择视频。");
    }
    return ResponseEntity.badRequest().body("本地处理失败，请核对文件、剩余空间或任务状态。");
  }

  static void check(boolean ok) {
    if (!ok) throw new IllegalArgumentException();
  }

  static Path dir(long id) {
    check(id > 0);
    return ROOT.resolve("" + id);
  }

  static <T> T read(Path p, Class<T> type) throws IOException {
    return JSON.readValue(p.toFile(), type);
  }

  static void save(Path p, Object value) throws IOException {
    Path tmp = createTempFile(p.getParent(), "writing-", ".tmp");
    JSON.writeValue(tmp.toFile(), value);
    move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  record Media(long id, String filename, String uploadTime, String status, String ext) {}

  static Media media(long id) throws IOException {
    Path info = dir(id).resolve("info.json");
    if (!exists(info)) throw new NoSuchElementException("视频不存在");
    return read(info, Media.class);
  }

  static Path path(long id) throws IOException {
    return dir(id).resolve("video." + media(id).ext());
  }

  static String ext(String name) {
    String suffix = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    check(Set.of("mp4", "mov", "mkv", "avi", "webm", "m4v").contains(suffix));
    return suffix;
  }

  @GetMapping("/media/list")
  List<Media> list(
      @RequestParam(defaultValue = "") String query,
      @RequestParam(defaultValue = "30") int limit,
      @RequestParam(defaultValue = "9223372036854775807") long before)
      throws Exception {
    try (var paths = Files.list(ROOT)) {
      return paths
          .filter(p -> p.getFileName().toString().matches("[0-9]+"))
          .map(
              p -> {
                try {
                  return read(p.resolve("info.json"), Media.class);
                } catch (Exception e) {
                  return null;
                }
              })
          .filter(Objects::nonNull)
          .filter(m -> m.id < before && m.filename.toLowerCase().contains(query.toLowerCase()))
          .sorted(Comparator.comparingLong(Media::id).reversed())
          .limit(Math.clamp(limit, 1, 100))
          .toList();
    }
  }

  @GetMapping("/media/playback")
  String playback(long id) throws Exception {
    media(id);
    return "/clip/" + id;
  }

  @GetMapping("/clip/{id}")
  ResponseEntity<Resource> clip(@PathVariable long id) throws Exception {
    String type =
        switch (media(id).ext) {
          case "webm" -> "video/webm";
          case "avi" -> "video/x-msvideo";
          case "mov" -> "video/quicktime";
          case "mkv" -> "video/x-matroska";
          default -> "video/mp4";
        };
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(type))
        .body(new FileSystemResource(path(id)));
  }

  record Session(String filename, int total, long size, String fingerprint) {}

  static Path upload(String uid) {
    check(uid.matches("[a-f0-9-]{36}"));
    return ROOT.resolve("uploads").resolve(uid);
  }

  static Session session(String uid) throws Exception {
    return read(upload(uid).resolve("meta.json"), Session.class);
  }

  @PostMapping("/media/init-upload")
  String init(
      String filename,
      int totalChunks,
      long size,
      @RequestParam(defaultValue = "") String fingerprint)
      throws Exception {
    ext(filename);
    check(
        filename.length() <= 255
            && size > 0
            && size <= 2147483648L
            && totalChunks == Math.ceilDiv(size, CHUNK));
    String uid = UUID.randomUUID().toString();
    save(
        createDirectory(upload(uid)).resolve("meta.json"),
        new Session(filename, totalChunks, size, fingerprint));
    return uid;
  }

  @PostMapping("/media/upload-chunk")
  String chunk(
      String uploadId, int chunkIndex, int totalChunks, @RequestParam MultipartFile file)
      throws Exception {
    var s = session(uploadId);
    check(
        s.total == totalChunks
            && chunkIndex >= 0
            && chunkIndex < s.total
            && file.getSize() == Math.min(CHUNK, s.size - chunkIndex * CHUNK));
    Path p = createTempFile(upload(uploadId), "part", ".tmp");
    // Copy from InputStream instead of transferTo to avoid Undertow UT005005 temp file lock on Windows.
    try (var in = file.getInputStream()) {
      copy(in, p, StandardCopyOption.REPLACE_EXISTING);
    }
    move(p, upload(uploadId).resolve("" + chunkIndex), StandardCopyOption.REPLACE_EXISTING);
    return "OK";
  }

  @GetMapping("/media/upload-status")
  Object status(String uploadId, String fingerprint) throws Exception {
    var s = session(uploadId);
    check(s.fingerprint.equals(fingerprint));
    return IntStream.range(0, s.total)
        .filter(i -> exists(upload(uploadId).resolve("" + i)))
        .toArray();
  }

  static void removeTree(Path base) throws IOException {
    check(
        base.toAbsolutePath().normalize().startsWith(ROOT)
            && base.getNameCount() > ROOT.getNameCount());
    try (var paths = walk(base)) {
      for (var p : paths.sorted(Comparator.reverseOrder()).toList()) deleteIfExists(p);
    }
  }

  @DeleteMapping("/media/upload-session")
  String discard(String uploadId) throws Exception {
    removeTree(upload(uploadId));
    return "OK";
  }

  static synchronized Media registerLocalVideo(String filename, Path sourceFile, String extName)
      throws Exception {
    long id = System.currentTimeMillis();
    while (exists(dir(id))) id++;
    var info = new Media(id, filename, LocalDateTime.now().toString(), "COMPLETED", extName);
    var dst = createDirectory(dir(id));
    Path f = dst.resolve("video." + extName);
    try {
      move(sourceFile, f, StandardCopyOption.REPLACE_EXISTING);
      var probe = engine.runner.probe(f.toString());
      check(probe.durationMs() > 0);
      save(dst.resolve("info.json"), info);
      return info;
    } catch (Exception e) {
      removeTree(dst);
      throw e;
    }
  }

  @PostMapping("/media/complete-upload")
  synchronized Media complete(String uploadId) throws Exception {
    Path home = upload(uploadId);
    var s = session(uploadId);
    Path merged = createTempFile(home, "merged-", ".tmp");
    try (var stream = newOutputStream(merged)) {
      for (int i = 0; i < s.total; i++) copy(home.resolve("" + i), stream);
    }
    check(size(merged) == s.size);
    Media info = registerLocalVideo(s.filename, merged, ext(s.filename));
    removeTree(home);
    return info;
  }

  // --- Upstream-aligned async URL link import (yt-dlp + SSRF guard) ---
  record ImportStatus(String id, String state, Media media, String error) {}

  static final class ImportJob {
    final String id;
    final String url;
    volatile String state = "QUEUED";
    volatile Media media;
    volatile String error;

    ImportJob(String id, String url) {
      this.id = id;
      this.url = url;
    }

    ImportStatus view() {
      return new ImportStatus(id, state, media, error);
    }
  }

  @PostMapping("/media/upload-url/jobs")
  ResponseEntity<ImportStatus> startImport(@RequestParam String url) {
    if (url == null || url.isBlank() || url.length() > 4096) {
      throw new IllegalArgumentException("请输入有效视频链接");
    }
    String cleanUrl = url.trim();
    URI uri = URI.create(cleanUrl);
    if (uri.getHost() == null
        || !("http".equalsIgnoreCase(uri.getScheme())
            || "https".equalsIgnoreCase(uri.getScheme()))) {
      throw new IllegalArgumentException("仅支持合法的 http/https 视频链接");
    }
    String id = UUID.randomUUID().toString();
    var job = new ImportJob(id, cleanUrl);
    importJobs.put(id, job);
    importPool.submit(() -> runImport(job));
    return ResponseEntity.accepted().body(job.view());
  }

  @GetMapping("/media/upload-url/jobs/{id}")
  ImportStatus readImport(@PathVariable String id) {
    ImportJob job = importJobs.get(id);
    if (job == null) throw new NoSuchElementException("导入任务不存在或已过期");
    return job.view();
  }

  @PostMapping("/media/upload-url")
  Media uploadUrlSync(@RequestParam String url) throws Exception {
    File downloaded = engine.ytdlp.downloadVideo(url.trim());
    try {
      String host = URI.create(url.trim()).getHost();
      String name = "链接视频_" + (host == null ? "web" : host) + ".mp4";
      return registerLocalVideo(name, downloaded.toPath(), "mp4");
    } finally {
      deleteIfExists(downloaded.toPath());
    }
  }

  private void runImport(ImportJob job) {
    File downloaded = null;
    try {
      downloaded = engine.ytdlp.downloadVideo(job.url);
      String host = URI.create(job.url).getHost();
      String name = "链接视频_" + (host == null ? "web" : host) + ".mp4";
      job.media = registerLocalVideo(name, downloaded.toPath(), "mp4");
      job.state = "COMPLETED";
    } catch (Exception e) {
      System.err.println("[Desktop] link import failed: " + e.getMessage());
      job.error = e.getMessage();
      job.state = "FAILED";
    } finally {
      if (downloaded != null) {
        try {
          deleteIfExists(downloaded.toPath());
        } catch (IOException ignored) {
        }
      }
    }
  }

  @DeleteMapping("/media/delete")
  synchronized String remove(long id) throws Exception {
    check(jobs.values().stream().noneMatch(j -> j.id == id && !j.ended()));
    jobs.values().removeIf(j -> j.id == id);
    removeTree(dir(id));
    return "OK";
  }

  @GetMapping("/analysis/download")
  synchronized ResponseEntity<Resource> audio(long id) throws Exception {
    var out = dir(id).resolve("audio.mp3");
    if (!exists(out)) {
      var temp = out.resolveSibling("working.mp3");
      engine.runner.ffmpeg(
          List.of("-y", "-i", path(id).toString(), "-vn", "-codec:a", "libmp3lame", temp.toString()),
          null,
          Duration.ofMinutes(15));
      move(temp, out);
    }
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("audio/mpeg"))
        .body(new FileSystemResource(out));
  }

  record Report(
      String result, AgentState.AgentPlan plan, Object evaluation, Object trace, String runId) {}

  static String key(long id, String goal, String mode) {
    return id
        + "-"
        + UUID.nameUUIDFromBytes(
            (mode + "\n" + goal).getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  static Path report(long id, String goal, String mode) {
    return dir(id).resolve(key(id, goal, mode) + ".json");
  }

  static class Job {
    final long id;
    final String goal, mode, filename, runId = UUID.randomUUID().toString();
    volatile String state = "QUEUED", message = "已加入本机队列", stage = "QUEUED", result = "";
    volatile AgentState.AgentPlan plan;

    Job(long id, String goal, String mode) throws Exception {
      this.id = id;
      this.goal = goal;
      this.mode = mode;
      filename = media(id).filename;
    }

    boolean ended() {
      return state.equals("FAILED") || state.equals("COMPLETED");
    }

    Object event() {
      return Map.of(
          "id", id,
          "type", mode.equals("TEXT") ? "text" : "ai",
          "mode", mode,
          "goal", goal,
          "runId", runId,
          "filename", filename,
          "message", message,
          "state", state,
          "result", result,
          "stage", stage);
    }

    void run(List<String> tasks) {
      try {
        long start = System.nanoTime();
        state = "PROCESSING";
        message = "正在本机抽帧、识别画面和语音";
        stage = "VIDEO_CONTEXT";
        Path p = dir(id).resolve("context.json");
        var c = exists(p) ? read(p, VideoContext.class) : engine.video.build(path(id).toString(), goal);
        if (!exists(p)) save(p, c);
        c = c.forGoal(goal);
        long parsed = System.nanoTime();
        Object eval = Map.of();
        Map<String, Long> stages = new LinkedHashMap<>();
        stages.put("VIDEO_CONTEXT", (parsed - start) / 1_000_000);

        if (mode.equals("TEXT")) {
          result = transcript(c);
        } else {
          AnalysisMode analysisMode = AnalysisMode.fromRequest(mode);
          ModeProfile profile = engine.modes.of(analysisMode);
          engine.model.resetRun(
              analysisMode,
              tasks,
              x -> {
                plan = x;
                stage = "PLAN_COMPLETED";
                message = "Planner 已拆解任务，正在本机生成结构化分析";
              });
          AgentState agent = engine.loop.run(null, c, profile);
          eval = engine.evaluation.evaluate(c, agent);
          stages.putAll(engine.model.stageMs);

          StringBuilder b = new StringBuilder();
          if (c.coverage().degraded()) b.append("> ").append(c.coverage().warning()).append("\n\n");
          b.append("## 本地分析\n\n").append(engine.model.summary).append("\n");
          for (var section : agent.result().sections()) {
            b.append("\n## ")
                .append(section.title())
                .append(section.creative() ? "（创作建议，需复核）" : "")
                .append("\n");
            for (String item : section.items()) {
              b.append("- ").append(item).append("\n");
            }
          }
          b.append("\n## 视频证据\n\n");
          Set<String> seenEvidence = new LinkedHashSet<>();
          for (var e : agent.result().evidence()) {
            String line = time(e.timestampMs()) + " " + e.source() + " · " + e.content();
            if (seenEvidence.add(line)) {
              b.append("- ").append(line).append("\n");
            }
          }
          b.append("\n> 自动核验仅覆盖识别原文、来源和片段时间。模型解读请对照原片确认。");
          result = b.toString();
        }
        var trace = Map.of("stageDurationMs", stages);
        save(report(id, goal, mode), new Report(result, plan, eval, trace, runId));
        message = "已完成";
        stage = "COMPLETED";
        state = "COMPLETED";
      } catch (Exception e) {
        e.printStackTrace(System.err);
        message = "视频处理失败。请检查视频是否包含清晰语音或文字，并查看本地日志。";
        state = "FAILED";
      }
    }
  }

  static synchronized ResponseEntity<String> start(
      long id, String goal, String mode, List<String> tasks) throws Exception {
    check(
        goal.length() <= 1600
            && Set.of("TEXT", "GENERAL", "LEARNING", "CREATION", "REVIEW").contains(mode));
    check(
        tasks == null
            || tasks.size() <= 5
                && tasks.stream().allMatch(s -> !s.isBlank() && s.length() <= 500));
    var k = key(id, goal, mode);
    Job old = jobs.get(k);
    if (old != null && !old.ended()) {
      return ResponseEntity.status(409).header("X-Analysis-Run", old.runId).body("分析进行中");
    }
    var j = new Job(id, goal, mode);
    jobs.put(k, j);
    queue.submit(
        () -> {
          j.run(tasks);
          if (j.state.equals("COMPLETED")) jobs.remove(k, j);
        });
    return ResponseEntity.accepted().header("X-Analysis-Run", j.runId).body("OK");
  }

  @PostMapping("/analysis/route")
  RouteDecision route(@RequestBody JsonNode body) {
    return engine.routeMode(body.path("goal").asText(""));
  }

  @PostMapping("/analysis/ai")
  ResponseEntity<String> analyze(
      long id,
      @RequestParam(defaultValue = DEFAULT) String goal,
      @RequestParam(defaultValue = "GENERAL") String mode)
      throws Exception {
    return start(id, goal, mode, null);
  }

  @PostMapping("/analysis/transcribe")
  ResponseEntity<String> text(long id) throws Exception {
    return start(id, "", "TEXT", null);
  }

  record Revision(long mediaId, String goal, List<String> correctedTasks) {}

  @PostMapping("/analysis/agent-revise")
  ResponseEntity<String> revise(@RequestBody Revision r, String mode) throws Exception {
    return start(r.mediaId, r.goal, mode == null || mode.isBlank() ? "GENERAL" : mode, r.correctedTasks);
  }

  @PostMapping("/analysis/agent-feedback")
  String rate(@RequestBody JsonNode body) throws Exception {
    long id = body.path("mediaId").asLong();
    media(id);
    save(
        dir(id).resolve("rating-" + key(id, body.path("goal").asText(), body.path("mode").asText()) + ".json"),
        body);
    return "OK";
  }

  @GetMapping("/analysis/active-tasks")
  Object tasks() {
    return jobs.values().stream().filter(j -> !j.ended()).map(Job::event).toList();
  }

  @GetMapping({
    "/analysis/analysis-status",
    "/analysis/transcription-status",
    "/analysis/agent-plan",
    "/analysis/agent-evaluation",
    "/analysis/agent-trace"
  })
  Object info(
      long id,
      @RequestParam(defaultValue = "") String goal,
      @RequestParam(defaultValue = "TEXT") String mode,
      HttpServletRequest request)
      throws Exception {
    String uri = request.getRequestURI();
    var j = jobs.get(key(id, goal, mode));
    if (j != null) return uri.endsWith("-plan") ? j.plan : uri.endsWith("-status") ? j.event() : null;
    var file = report(id, goal, mode);
    if (!exists(file)) return uri.endsWith("-status") ? Map.of("state", "NOT_STARTED") : null;
    Report r = read(file, Report.class);
    if (uri.endsWith("-plan")) return r.plan;
    if (uri.endsWith("-evaluation")) return r.evaluation;
    if (uri.endsWith("-trace")) return r.trace;
    return Map.of("state", "COMPLETED", "result", r.result, "runId", r.runId);
  }

  @GetMapping(
      value = {"/analysis/analysis-events", "/analysis/transcription-events"},
      produces = "text/event-stream")
  SseEmitter stream(
      long id,
      @RequestParam(defaultValue = "") String goal,
      @RequestParam(defaultValue = "TEXT") String mode) {
    var stream = new SseEmitter(3600000L);
    Thread.startVirtualThread(
        () -> {
          try {
            String prev = "";
            int heartbeat = 0;
            while (true) {
              Job j = jobs.get(key(id, goal, mode));
              if (j == null) {
                var r = read(report(id, goal, mode), Report.class);
                stream.send(Map.of("state", "COMPLETED", "runId", r.runId, "result", r.result));
                break;
              }
              boolean terminal = j.ended();
              if (terminal || !prev.equals(j.message) || heartbeat++ % 30 == 0) {
                prev = j.message;
                stream.send(j.event());
              }
              if (terminal) break;
              Thread.sleep(350);
            }
            stream.complete();
          } catch (IOException | IllegalStateException ignored) {
            // Client disconnected; complete quietly.
          } catch (Exception e) {
            stream.completeWithError(e);
          }
        });
    return stream;
  }

  static VideoContext context(long id) throws IOException {
    Path p = dir(id).resolve("context.json");
    if (!exists(p)) throw new NoSuchElementException("视频上下文不存在，请先运行分析");
    return read(p, VideoContext.class);
  }

  @GetMapping("/analysis/evidence-search")
  Object evidence(long id, String query) throws Exception {
    VideoContext ctx = context(id);
    String term = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
    check(!term.isEmpty());
    var ranked = engine.search.searchEvidence(null, ctx.forGoal(query));
    var exact =
        ranked.stream()
            .filter(
                x ->
                    (x.transcript() + " " + String.join(" ", x.ocrTexts()))
                        .toLowerCase(Locale.ROOT)
                        .contains(term))
            .toList();
    if (!exact.isEmpty()) return exact;

    // Semantic vector ranking fallback (BGE-small-zh-v1.5) when exact lexical substring has 0 hits.
    List<Double> qVec = engine.embedText(query);
    if (qVec.isEmpty()) return List.of();
    record ScoredHit(VideoEvidenceHit hit, double score) {}
    List<ScoredHit> semantic = new ArrayList<>();
    for (var s : ctx.segments()) {
      String text =
          (s.transcript() + " " + s.ocrTexts().stream().map(Engine::forPrompt).collect(Collectors.joining(" ")))
              .trim();
      if (text.isEmpty()) continue;
      double sim = Engine.cosine(qVec, engine.embedText(limit(text, 600)));
      if (sim >= 0.42) {
        String source =
            !s.transcript().isBlank() && !s.ocrTexts().isEmpty()
                ? "ASR+OCR"
                : !s.ocrTexts().isEmpty() ? "OCR" : "ASR";
        String snippet = limit(text, 180);
        semantic.add(
            new ScoredHit(
                new VideoEvidenceHit(s.startMs(), s.endMs(), source, snippet, s.transcript(), s.ocrTexts()),
                sim));
      }
    }
    return semantic.stream()
        .sorted(Comparator.comparingDouble(ScoredHit::score).reversed())
        .limit(5)
        .map(ScoredHit::hit)
        .toList();
  }

  @GetMapping("/analysis/evidence-detail")
  VideoEvidenceHit evidenceDetail(long id, long startMs) throws Exception {
    VideoContext ctx = context(id);
    var s =
        ctx.segments().stream()
            .filter(segment -> segment.startMs() == startMs)
            .findFirst()
            .orElseThrow(() -> new NoSuchElementException("证据片段不存在"));
    String source =
        s.transcript().isBlank() ? "OCR" : s.ocrTexts().isEmpty() ? "ASR" : "ASR+OCR";
    return new VideoEvidenceHit(s.startMs(), s.endMs(), source, "", s.transcript(), s.ocrTexts());
  }

  @PostMapping("/analysis/follow-up")
  String ask(@RequestBody JsonNode body) throws Exception {
    long id = body.path("id").asLong();
    String question = body.path("question").asText("");
    String goal = body.path("goal").asText(DEFAULT);
    String mode = body.path("mode").asText("GENERAL");
    check(!question.isBlank());
    String excerpt = "";
    Path rep = report(id, goal, mode);
    if (exists(rep)) {
      String full = read(rep, Report.class).result();
      int idx = full.indexOf("## 视频证据");
      excerpt = idx > 0 ? full.substring(0, idx) : limit(full, 900);
    }
    return engine.ask(dir(id), context(id), question, excerpt);
  }
}
