package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.portfolio.opspilot.agent.Investigation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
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

  public LiveController(LiveSettings settings, LiveDesk desk, SignalReader signals, LiveRunbooks runbooks) {
    this.settings = settings;
    this.desk = desk;
    this.signals = signals;
    this.runbooks = runbooks;
  }

  @GetMapping("/live/status")
  public Map<String, Object> status() {
    // 不返回日志路径，只说明是否配置。
    var services = settings
      .services()
      .stream()
      .map(s ->
        Map.of("name", s.name(), "job", s.job(), "owner", s.owner(), "logs", !s.logFile().isEmpty(), "slo", s.slo())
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
      "services",
      services
    );
  }

  @GetMapping("/live/incidents")
  public List<LiveDesk.Incident> incidents() {
    return desk.incidents();
  }

  @GetMapping("/live/runbooks")
  public List<LiveRunbooks.Runbook> runbooks() {
    return runbooks.all();
  }

  @PostMapping("/live/investigations")
  public Investigation investigate(@Valid @RequestBody InvestigateRequest request) {
    return desk.investigate(request.service(), request.mode(), request.question());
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
    for (var alert : payload.alerts()) {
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
