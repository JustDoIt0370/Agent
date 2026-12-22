package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 真实服务的值班台：接收手动请求和告警，排队执行只读调查，并把告警与调查关联起来。
 *
 * <p>与实验室的互斥锁无关，两边可以同时运行。去重规则：
 * <ul>
 *   <li>同一条告警（同一 fingerprint 与开始时间）重复通知只更新次数，不重复调查。</li>
 *   <li>冷却时间内，同一批到达的告警和反复抖动的同名告警共用一次调查，避免告警风暴触发大量模型调用。</li>
 *   <li>调查开始之后才出现的不同告警会重新调查，因为旧结论没有观察到新的异常。</li>
 * </ul>
 */
@Service
public class LiveDesk {

  private static final Logger log = LoggerFactory.getLogger(LiveDesk.class);
  static final String TARGET = "live:";

  /** runId 为 null 表示尚未调查（例如队列已满），下次通知时会重试。 */
  public record Incident(
    String id,
    String service,
    String alertName,
    String severity,
    String summary,
    String status,
    Instant startsAt,
    Instant lastSeenAt,
    Instant resolvedAt,
    int notifications,
    String runId
  ) {}

  public record Alert(
    String fingerprint,
    String name,
    String severity,
    String summary,
    boolean firing,
    Instant startsAt,
    Instant endsAt
  ) {}

  private record Recent(String runId, String alertName, Instant startedAt) {}

  private final LiveSettings settings;
  private final AgentEngine engine;
  private final LiveRules rules;
  private final SignalReader signals;
  private final LogReader logs;
  private final LiveRunbooks runbooks;
  private final DocumentStore store;
  private final ObjectMapper json;
  /** 只记录由告警触发的调查：手动调查可能早于故障，不能拿来当作告警的结论。 */
  private final Map<String, Recent> recent = new HashMap<>();
  private final ExecutorService jobs = new ThreadPoolExecutor(
    1,
    1,
    0,
    TimeUnit.SECONDS,
    new ArrayBlockingQueue<>(20),
    ResourceShutdown.threads("live"),
    new ThreadPoolExecutor.AbortPolicy()
  );

  public LiveDesk(
    LiveSettings settings,
    AgentEngine engine,
    LiveRules rules,
    SignalReader signals,
    LogReader logs,
    LiveRunbooks runbooks,
    DocumentStore store,
    ObjectMapper json
  ) {
    this.settings = settings;
    this.engine = engine;
    this.rules = rules;
    this.signals = signals;
    this.logs = logs;
    this.runbooks = runbooks;
    this.store = store;
    this.json = json;
  }

  public synchronized Investigation investigate(String serviceName, String mode, String question) {
    var service = settings.find(serviceName).orElseThrow(() -> new NoSuchElementException("服务未配置"));
    if (!signals.configured()) throw new IllegalStateException("请先配置 PROMETHEUS_BASE_URL 并重启");
    var scope = new LiveScope(service, signals, logs, runbooks, json);
    var run = engine.prepare(TARGET + service.name(), mode, question, scope);
    try {
      jobs.submit(() -> {
        try {
          engine.execute(run, scope, rules);
        } catch (RuntimeException e) {
          log.error("Live investigation failed: runId={}", run.id(), e);
        }
      });
    } catch (RejectedExecutionException e) {
      store.save("run", run.id(), run.interrupted("调查队列已满，本次未执行；请稍后重试。"));
      throw new IllegalStateException("调查队列已满，请稍后重试");
    }
    return run;
  }

  /** 处理一条告警；返回更新后的事件。 */
  public synchronized Incident accept(LiveSettings.Service service, Alert alert) {
    String key = service.name() + "|" + alert.fingerprint() + "|" + alert.startsAt();
    String id = UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    Incident previous = find(id);
    String runId = previous == null ? null : previous.runId();
    if (alert.firing() && runId == null) runId = investigateAlert(service, alert);
    var incident = new Incident(
      id,
      service.name(),
      alert.name(),
      alert.severity(),
      alert.summary(),
      alert.firing() ? "FIRING" : "RESOLVED",
      alert.startsAt(),
      Instant.now(),
      alert.firing() ? null : alert.endsAt(),
      previous == null ? 1 : previous.notifications() + 1,
      runId
    );
    store.save("incident", id, incident);
    return incident;
  }

  private String investigateAlert(LiveSettings.Service service, Alert alert) {
    var last = recent.get(service.name());
    var cooldown = Duration.ofMinutes(settings.cooldownMinutes());
    if (last != null && last.startedAt().plus(cooldown).isAfter(Instant.now())) {
      boolean observed = !last.startedAt().isBefore(alert.startsAt());
      if (observed || last.alertName().equals(alert.name())) return last.runId();
    }
    try {
      String question = "告警 " + alert.name() + (alert.summary().isBlank() ? "" : "：" + alert.summary());
      String runId = investigate(service.name(), settings.alertMode(), question).id();
      recent.put(service.name(), new Recent(runId, alert.name(), Instant.now()));
      return runId;
    } catch (IllegalStateException e) {
      // 告警本身必须留档，调查可以稍后重试。
      log.warn("Alert recorded without investigation: service={} reason={}", service.name(), e.getMessage());
      return null;
    }
  }

  private Incident find(String id) {
    try {
      return store.get("incident", id, Incident.class);
    } catch (NoSuchElementException e) {
      return null;
    }
  }

  public List<Incident> incidents() {
    return store.list("incident", Incident.class);
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(jobs);
  }
}
