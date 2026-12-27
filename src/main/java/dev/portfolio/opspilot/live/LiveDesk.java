package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * 真实服务的值班台：接收手动请求和告警，排队执行只读调查，并把告警与调查关联起来。
 *
 * <p>与实验室的互斥锁无关，两边可以同时运行。去重规则：
 * <ul>
 *   <li>同一条告警（同一 fingerprint 与开始时间）重复通知只更新次数，不重复调查。</li>
 *   <li>告警触发后等一段时间再读取数据，其间到达的其他告警共用这次调查；一次故障通常只诊断一次。</li>
 *   <li>读取数据之后才出现的不同告警会重新调查，因为旧结论没有观察到新的异常。</li>
 *   <li>冷却时间内反复抖动的同名告警先沿用上一次的结论；冷却结束时还没有恢复，就重新调查。</li>
 *   <li>上一次调查失败的告警（例如 Prometheus 短暂不可用），在下次通知时重试；本服务重启后，仍在进行的告警重新安排。</li>
 * </ul>
 */
@Service
public class LiveDesk {

  private static final Logger log = LoggerFactory.getLogger(LiveDesk.class);
  static final String TARGET = "live:";
  private static final Duration STALE = Duration.ofHours(24);
  private static final int MAX_WAITING = 20;
  private static final int MAX_SECONDS = 30;

  /**
   * @param startsAt 监控机器的时钟偏快时，以收到第一次通知的时间为准
   * @param runId null 表示尚未调查（例如队列已满），下次通知时会重试
   */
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
  ) {
    private Incident with(String runId) {
      return new Incident(
        id, service, alertName, severity, summary, status, startsAt, lastSeenAt, resolvedAt, notifications, runId
      );
    }

    /** 太久没有再收到通知的不算：恢复通知可能在本服务停机时错过了。 */
    private boolean ongoing() {
      return status.equals("FIRING") && lastSeenAt.plus(STALE).isAfter(Instant.now());
    }
  }

  public record Alert(
    String fingerprint,
    String name,
    String severity,
    String summary,
    boolean firing,
    Instant startsAt,
    Instant endsAt
  ) {}

  /** readAt 是读取数据的时间，等待期间晚于当前时间。 */
  private record Recent(String runId, Instant readAt) {}

  private final LiveSettings settings;
  private final AgentEngine engine;
  private final LiveRules rules;
  private final SignalReader signals;
  private final LiveScopes scopes;
  private final Notifier notifier;
  private final DocumentStore store;
  /** 只记录由告警触发的调查：手动调查可能早于故障，不能拿来当作告警的结论。 */
  private final Map<String, Recent> recent = new HashMap<>();
  /** 模型诊断要几十秒甚至几分钟，与规则诊断分开排队，不能让手动的模型诊断堵住告警。 */
  private final Map<String, ScheduledThreadPoolExecutor> queues = Map.of("BASELINE", queue("live-rules"), "MODEL", queue("live-model"));
  /** 只用来在冷却结束时再看一次告警，不占调查的排队名额。 */
  private final ScheduledThreadPoolExecutor rechecks = queue("live-recheck");
  /** 只有测试会改短。 */
  Duration cooldown;

  public LiveDesk(
    LiveSettings settings,
    AgentEngine engine,
    LiveRules rules,
    SignalReader signals,
    LiveScopes scopes,
    Notifier notifier,
    DocumentStore store
  ) {
    this.settings = settings;
    this.engine = engine;
    this.rules = rules;
    this.signals = signals;
    this.scopes = scopes;
    this.notifier = notifier;
    this.store = store;
    this.cooldown = Duration.ofMinutes(settings.cooldownMinutes());
  }

  private static ScheduledThreadPoolExecutor queue(String name) {
    return new ScheduledThreadPoolExecutor(1, ResourceShutdown.threads(name));
  }

  public Investigation investigate(String serviceName, String mode, String question) {
    var service = settings.find(serviceName).orElseThrow(() -> new NoSuchElementException("服务未配置"));
    return start(service, mode, question, Duration.ZERO, run -> {});
  }

  /** 用规则诊断并等到结束。 */
  public Investigation diagnose(String serviceName, String question) {
    var service = settings.find(serviceName).orElseThrow(() -> new NoSuchElementException("服务未配置"));
    var done = new CompletableFuture<Investigation>();
    start(service, "BASELINE", question, Duration.ZERO, done::complete);
    try {
      return done.get(MAX_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("诊断被中断");
    } catch (ExecutionException | TimeoutException e) {
      throw new IllegalStateException("诊断没有在 " + MAX_SECONDS + " 秒内完成，请稍后重试");
    }
  }

  private synchronized Investigation start(
    LiveSettings.Service service,
    String mode,
    String question,
    Duration wait,
    Consumer<Investigation> finished
  ) {
    if (!signals.configured()) throw new IllegalStateException("请先配置 PROMETHEUS_BASE_URL 并重启");
    var queue = queues.get(mode);
    if (queue == null) throw new IllegalArgumentException("未知诊断模式");
    if (queue.getQueue().size() >= MAX_WAITING) throw new IllegalStateException("等待中的调查已满，请稍后重试");
    var scope = scopes.open(service);
    var run = engine.prepare(TARGET + service.name(), mode, question, scope);
    queue.schedule(() -> {
      try {
        finished.accept(engine.execute(run, scope, rules));
      } catch (RuntimeException e) {
        log.error("Live investigation failed: runId={}", run.id(), e);
      }
    }, wait.toMillis(), TimeUnit.MILLISECONDS);
    return run;
  }

  /**
   * 告警刚触发时，统计窗口里还有很多故障之前的请求，平均值被拉低：数据库慢会显示成只有连接池排队。
   * 等告警持续了设定的时间再读取。
   */
  private Duration settle(Instant startsAt) {
    var remaining = Duration.between(Instant.now(), startsAt.plusSeconds(settings.settleSeconds()));
    return remaining.isNegative() ? Duration.ZERO : remaining;
  }

  /** 处理一条告警；返回更新后的事件。 */
  public synchronized Incident accept(LiveSettings.Service service, Alert alert) {
    String key = service.name() + "|" + alert.fingerprint() + "|" + alert.startsAt();
    String id = UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    Incident previous = find(id);
    var now = Instant.now();
    var startsAt = previous != null ? previous.startsAt() : alert.startsAt().isAfter(now) ? now : alert.startsAt();
    var incident = new Incident(
      id,
      service.name(),
      alert.name(),
      alert.severity(),
      alert.summary(),
      alert.firing() ? "FIRING" : "RESOLVED",
      startsAt,
      now,
      alert.firing() ? null : alert.endsAt(),
      previous == null ? 1 : previous.notifications() + 1,
      previous == null ? null : previous.runId()
    );
    if (alert.firing()) incident = investigated(service, incident);
    store.save("incident", id, incident);
    boolean ended = !alert.firing() && previous != null && previous.status().equals("FIRING");
    // 一次故障往往触发多条告警，全部恢复后只通知一次。
    if (ended && !firing(service.name())) notifier.recovered(service.name(), incident);
    return incident;
  }

  /** 共用这次调查的全部告警，先触发的在前。 */
  private synchronized List<Incident> covered(String runId) {
    return incidents()
      .stream()
      .filter(i -> runId.equals(i.runId()))
      .sorted(Comparator.comparing(Incident::startsAt))
      .toList();
  }

  private boolean firing(String service) {
    return incidents().stream().anyMatch(i -> i.service().equals(service) && i.ongoing());
  }

  private boolean failed(String runId) {
    return run(runId).map(r -> r.status().equals("FAILED")).orElse(true);
  }

  /** 这次调查能否作为告警的结论：还没有读取数据，或者读取时告警已经触发。 */
  private boolean covers(String runId, Instant startsAt) {
    if (runId == null || failed(runId)) return false;
    return run(runId)
      .stream()
      .flatMap(r -> r.evidence().stream())
      .filter(e -> e.tool().equals("get_service_signals"))
      .limit(1)
      .noneMatch(e -> e.collectedAt().isBefore(startsAt));
  }

  /** 告警还没有可用的结论时安排一次调查。 */
  private Incident investigated(LiveSettings.Service service, Incident incident) {
    return covers(incident.runId(), incident.startsAt()) ? incident : incident.with(investigateAlert(service, incident));
  }

  private synchronized void recheck(String id) {
    var incident = find(id);
    if (incident == null || !incident.ongoing()) return;
    settings.find(incident.service()).ifPresent(service -> store.save("incident", id, investigated(service, incident)));
  }

  /** 等待中的调查只在内存里，重启后就没有了；仍在进行的告警从最早的一条开始重新安排。 */
  @EventListener(ApplicationReadyEvent.class)
  void resume() {
    incidents().reversed().forEach(i -> recheck(i.id()));
  }

  private Optional<Investigation> run(String id) {
    try {
      return Optional.of(store.get("run", id, Investigation.class));
    } catch (NoSuchElementException e) {
      return Optional.empty();
    }
  }

  /** 告警对应的诊断；尚未得出结论时为 null。 */
  Investigation.Diagnosis diagnosis(Incident incident) {
    return incident.runId() == null ? null : run(incident.runId()).map(Investigation::diagnosis).orElse(null);
  }

  private String investigateAlert(LiveSettings.Service service, Incident incident) {
    var last = recent.get(service.name());
    // 失败的调查没有结论可以共用，也不占冷却时间。
    if (last != null && !failed(last.runId())) {
      var cooling = Duration.between(Instant.now(), last.readAt().plus(cooldown));
      boolean observed = !last.readAt().isBefore(incident.startsAt());
      // 上一次调查里已经有同名的告警，说明它恢复后又触发了。
      boolean repeated = covered(last.runId()).stream().anyMatch(i -> i.alertName().equals(incident.alertName()));
      if (cooling.isPositive() && (observed || repeated)) {
        if (!observed) rechecks.schedule(() -> recheck(incident.id()), cooling.toMillis(), TimeUnit.MILLISECONDS);
        return last.runId();
      }
    }
    try {
      String question = "告警 " + incident.alertName() + (incident.summary().isBlank() ? "" : "：" + incident.summary());
      var wait = settle(incident.startsAt());
      String runId = start(service, settings.alertMode(), question, wait, run ->
        notifier.diagnosed(service.name(), covered(run.id()), run)
      ).id();
      recent.put(service.name(), new Recent(runId, Instant.now().plus(wait)));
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

  /** 最近更新的 100 条告警，新触发的在前。 */
  public List<Incident> incidents() {
    return store
      .list("incident", Incident.class)
      .stream()
      .sorted(Comparator.comparing(Incident::startsAt).reversed())
      .toList();
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(rechecks);
    queues.values().forEach(ResourceShutdown::stop);
  }
}
