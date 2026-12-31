package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.portfolio.opspilot.agent.Embeddings;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 真实服务诊断的页面接口，以及 Alertmanager webhook 入口。 */
@RestController
@RequestMapping("/api")
public class LiveController {

  public record InvestigateRequest(
    @NotBlank @Size(max = 50) String service,
    @NotBlank @Pattern(regexp = "BASELINE|MODEL") String mode,
    @NotBlank @Size(max = 500) String question
  ) {}

  public record QuestionRequest(@NotBlank @Size(max = 500) String question) {}

  public record ReplayRequest(@NotBlank @Pattern(regexp = "BASELINE|MODEL") String mode) {}

  public record ReviewRequest(@NotBlank @Size(max = 40) String actualCause, @NotBlank @Size(max = 1000) String resolution) {}

  /** Alertmanager webhook v4 中用到的字段；其余字段忽略。 */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Webhook(@NotNull @Size(max = 200) List<WebhookAlert> alerts) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record WebhookAlert(
    String status,
    Map<String, String> labels,
    Map<String, String> annotations,
    Instant startsAt,
    Instant endsAt,
    String fingerprint
  ) {}

  private final LiveSettings settings;
  private final LiveDesk desk;
  private final SignalReader signals;
  private final LiveRunbooks runbooks;
  private final IncidentReviews reviews;
  private final LiveUsage usage;
  private final LiveQuestions questions;
  private final LiveInspector inspector;
  private final LiveCases cases;
  private final LiveReplay replay;
  private final Notifier notifier;
  private final DocumentStore store;
  private final Embeddings embeddings;
  private final boolean mcpEnabled;

  public LiveController(
    LiveSettings settings,
    LiveDesk desk,
    SignalReader signals,
    LiveRunbooks runbooks,
    IncidentReviews reviews,
    LiveUsage usage,
    LiveQuestions questions,
    LiveInspector inspector,
    LiveCases cases,
    LiveReplay replay,
    Notifier notifier,
    DocumentStore store,
    Embeddings embeddings,
    @Value("${spring.ai.mcp.server.enabled:true}") boolean mcpEnabled
  ) {
    this.settings = settings;
    this.desk = desk;
    this.signals = signals;
    this.runbooks = runbooks;
    this.reviews = reviews;
    this.usage = usage;
    this.questions = questions;
    this.inspector = inspector;
    this.cases = cases;
    this.replay = replay;
    this.notifier = notifier;
    this.store = store;
    this.embeddings = embeddings;
    this.mcpEnabled = mcpEnabled;
  }

  @GetMapping("/live/status")
  public Map<String, Object> status() {
    // 不返回日志路径，只说明是否配置。
    var services = settings
      .services()
      .stream()
      .map(s ->
        Map.of("name", s.name(), "job", s.job(), "owner", s.owner(), "logs", s.hasLogs(), "slo", s.slo())
      )
      .toList();
    return Map.of(
      "prometheusConfigured",
      signals.configured(),
      "webhookEnabled",
      !settings.webhookToken().isEmpty(),
      "alertMode",
      settings.alertMode(),
      "cooldownMinutes",
      settings.cooldownMinutes(),
      "settleSeconds",
      settings.settleSeconds(),
      "notification",
      notifier.status(),
      "mcpEnabled",
      mcpEnabled,
      "semanticSearch",
      embeddings.configured(),
      "services",
      services
    );
  }

  /** 服务当前的信号；页面定时读取，结果短暂缓存。 */
  @GetMapping("/live/services/{name}/signals")
  public SignalReader.Snapshot signals(@PathVariable String name) {
    var service = settings.find(name).orElseThrow(() -> new NoSuchElementException("服务未配置"));
    return signals.recent(service);
  }

  @GetMapping("/live/services/{name}/trend")
  public SignalReader.Trend trend(@PathVariable String name, @RequestParam String signal, @RequestParam int minutes) {
    var service = settings.find(name).orElseThrow(() -> new NoSuchElementException("服务未配置"));
    return signals.trend(service, signal, minutes);
  }

  @GetMapping("/live/incidents")
  public List<LiveDesk.Incident> incidents() {
    return desk.incidents();
  }

  /** 最近一次每日巡检；time 为空表示没有开启定时巡检。 */
  @GetMapping("/live/inspection")
  public Map<String, Object> inspection() {
    var result = new HashMap<String, Object>(Map.of("time", settings.inspectionTime(), "running", inspector.running()));
    inspector.latest().ifPresent(report -> result.put("report", report));
    return result;
  }

  @PostMapping("/live/inspection")
  public Map<String, Object> inspect() {
    inspector.start();
    return inspection();
  }

  @GetMapping("/live/runbooks")
  public List<LiveRunbooks.Runbook> runbooks() {
    return runbooks.all();
  }

  @GetMapping("/live/runbooks/search")
  public List<LiveRunbooks.Hit> searchRunbooks(@RequestParam String q) {
    if (q.isBlank() || q.length() > 500) throw new IllegalArgumentException("请输入 1–500 字的现象或报错");
    return runbooks.search(q.strip());
  }

  @PostMapping("/live/investigations")
  public Investigation investigate(@Valid @RequestBody InvestigateRequest request) {
    return desk.investigate(request.service(), request.mode(), request.question());
  }

  /** 对结论的核对和追问；没有配置模型时只有逐项核对。 */
  @GetMapping("/live/investigations/{id}/questions")
  public Map<String, Object> questions(@PathVariable String id) {
    var run = store.get("run", id, Investigation.class);
    return Map.of("available", questions.available(), "checks", CauseCheck.of(run.evidence()), "exchanges", questions.find(id));
  }

  @PostMapping("/live/investigations/{id}/questions")
  public List<LiveQuestions.Exchange> ask(@PathVariable String id, @Valid @RequestBody QuestionRequest request) {
    return questions.ask(store.get("run", id, Investigation.class), request.question().strip());
  }

  @GetMapping("/live/investigations/{id}/review")
  public Map<String, Object> review(@PathVariable String id) {
    return reviews.find(id).map(r -> Map.<String, Object>of("review", r)).orElse(Map.of());
  }

  @PostMapping("/live/investigations/{id}/review")
  public IncidentReviews.Review saveReview(@PathVariable String id, @Valid @RequestBody ReviewRequest request) {
    return reviews.save(store.get("run", id, Investigation.class), request.actualCause(), request.resolution());
  }

  @GetMapping("/live/quality")
  public List<IncidentReviews.Quality> quality() {
    return reviews.quality();
  }

  @GetMapping("/live/usage")
  public List<LiveUsage.Usage> usage() {
    return usage.recent();
  }

  /** 考题数量和最近几次评测，不含每道题的结论原文。 */
  @GetMapping("/live/replay")
  public Map<String, Object> replay() {
    var result = new HashMap<String, Object>(Map.of(
      "builtin", cases.builtin().size(),
      "confirmed", cases.confirmedCount(),
      "reports", replay.finished().stream().map(LiveReplay.Report::brief).toList()
    ));
    replay.current().ifPresent(report -> result.put("current", report.brief()));
    return result;
  }

  @GetMapping("/live/replay/{id}")
  public LiveReplay.Report replay(@PathVariable String id) {
    return replay.find(id);
  }

  @PostMapping("/live/replay")
  public Map<String, Object> startReplay(@Valid @RequestBody ReplayRequest request) {
    replay.start(request.mode());
    return replay();
  }

  @PostMapping("/live/replay/stop")
  public Map<String, Object> stopReplay() {
    replay.stop();
    return replay();
  }

  @PostMapping("/live/notifications/test")
  public Notifier.Delivery testNotification() {
    return notifier.test();
  }

  @PostMapping("/alerts/alertmanager")
  public ResponseEntity<?> alertmanager(
    @RequestHeader(value = "Authorization", defaultValue = "") String authorization,
    @Valid @RequestBody Webhook payload
  ) {
    if (settings.webhookToken().isEmpty()) return ResponseEntity.status(403).body(
      Map.of("error", "告警入口未启用，请设置 ALERT_WEBHOOK_TOKEN")
    );
    if (!sameToken(authorization)) return ResponseEntity.status(401).body(Map.of("error", "告警凭证无效"));
    int accepted = 0;
    int ignored = 0;
    // 同一批告警共用一次调查，从最早的一条开始处理，等待时间也从它触发时算起。
    var alerts = new ArrayList<>(payload.alerts());
    alerts.sort(Comparator.comparing(WebhookAlert::startsAt, Comparator.nullsLast(Comparator.naturalOrder())));
    for (var alert : alerts) {
      var labels = alert.labels() == null ? Map.<String, String>of() : alert.labels();
      var service = settings.match(labels);
      if (service.isEmpty() || alert.startsAt() == null) {
        ignored++;
        continue;
      }
      desk.accept(service.get(), convert(alert, labels));
      accepted++;
    }
    return ResponseEntity.ok(Map.of("accepted", accepted, "ignored", ignored));
  }

  private boolean sameToken(String authorization) {
    return MessageDigest.isEqual(
      ("Bearer " + settings.webhookToken()).getBytes(StandardCharsets.UTF_8),
      authorization.getBytes(StandardCharsets.UTF_8)
    );
  }

  private static LiveDesk.Alert convert(WebhookAlert alert, Map<String, String> labels) {
    var notes = alert.annotations() == null ? Map.<String, String>of() : alert.annotations();
    String summary = notes.getOrDefault("summary", notes.getOrDefault("description", ""));
    String name = labels.getOrDefault("alertname", "未命名告警");
    String fingerprint = alert.fingerprint() == null ? new TreeMap<>(labels).toString() : alert.fingerprint();
    return new LiveDesk.Alert(
      fingerprint,
      LogReader.redact(cut(name, 100)),
      cut(labels.getOrDefault("severity", ""), 30),
      LogReader.redact(cut(summary, 300)),
      !"resolved".equals(alert.status()),
      alert.startsAt(),
      alert.endsAt()
    );
  }

  private static String cut(String text, int limit) {
    return text.length() <= limit ? text : text.substring(0, limit);
  }
}
