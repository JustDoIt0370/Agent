package dev.portfolio.opspilot.lab;

import com.zaxxer.hikari.HikariDataSource;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import jakarta.annotation.PreDestroy;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;

/** A bounded, loopback-only checkout workload. Observations come from real JDBC/HTTP calls. */
@Service
public class LabService {

  public enum Scenario {
    HEALTHY,
    SLOW_SQL,
    POOL_EXHAUSTION,
    DOWNSTREAM_TIMEOUT,
  }

  public record Span(String name, long durationMs, String outcome) {}

  public record Trace(String id, Instant startedAt, long durationMs, String outcome, List<Span> spans) {}

  public record LogEntry(Instant timestamp, String level, String traceId, String message) {}

  public record Change(Instant timestamp, String field, String before, String after) {}

  public record Metrics(
    String windowId,
    Instant collectedAt,
    int samples,
    int errors,
    double errorRate,
    long p95Ms,
    double meanSqlMs,
    double meanPoolWaitMs,
    double meanDownstreamMs,
    int poolActive,
    int poolIdle,
    int poolPending,
    int poolCapacity,
    List<String> traceIds
  ) {}

  public record State(
    String windowId,
    Scenario scenario,
    boolean faultActive,
    boolean ready,
    String service,
    Instant startedAt,
    Metrics metrics
  ) {}

  private record Observation(String windowId, Trace trace) {}

  private HikariDataSource pool;
  private ScheduledExecutorService workers;
  private CheckoutWorkload workload;
  private boolean closed = true;
  private final ArrayDeque<Observation> observations = new ArrayDeque<>();
  private final List<Connection> heldConnections = new ArrayList<>();
  private final List<Change> changes = new ArrayList<>();
  private volatile String windowId = UUID.randomUUID().toString();
  private volatile Instant startedAt = Instant.now();
  private volatile Scenario scenario = Scenario.HEALTHY;
  private volatile int sqlDelayMs;
  private volatile int partnerDelayMs;
  private volatile int partnerStatus = 200;
  private volatile LabFaults faults = LabFaults.forScenario(Scenario.HEALTHY);
  private volatile boolean ready;

  public LabService() throws Exception {
    openWorkload();
  }

  private void openWorkload() throws Exception {
    workload = new CheckoutWorkload(() -> partnerDelayMs, () -> partnerStatus);
    pool = workload.pool();
    workers = Executors.newScheduledThreadPool(6, ResourceShutdown.threads("checkout"));
    closed = false;
    ready = true;
    for (int i = 0; i < 6; i++) workers.scheduleWithFixedDelay(this::request, i * 30L, 100, TimeUnit.MILLISECONDS);
  }

  /** Evaluation isolates queued inventory requests as well as the observation window. */
  public synchronized State resetForEvaluation(LabFaults parameters) {
    return resetForEvaluation(parameters, false);
  }

  public synchronized State resetForEvaluation(LabFaults parameters, boolean hideFaultChanges) {
    var state = openIsolatedWindow(parameters);
    if (hideFaultChanges) changes.removeIf(c ->
      Set.of("checkout.sqlDelayMs", "inventory.latencyMs", "checkout.reservedConnections", "inventory.responseStatus").contains(c.field())
    );
    return state;
  }

  /** Start with a fresh checkout pool and inventory listener so queued requests cannot cross into this window. */
  public synchronized State openIsolatedWindow(LabFaults parameters) {
    close();
    sqlDelayMs = 0;
    partnerDelayMs = 0;
    partnerStatus = 200;
    faults = LabFaults.forScenario(Scenario.HEALTHY);
    try {
      openWorkload();
    } catch (Exception e) {
      throw new IllegalStateException("实验室初始化失败", e);
    }
    return activate(parameters);
  }

  public synchronized RecipeWindow recipeWindow() {
    requireWindow(windowId);
    return new RecipeWindow(windowId, startedAt, new RecipeParameters(
      sqlDelayMs, heldConnections.size(), (int) pool.getConnectionTimeout(), partnerDelayMs, partnerStatus
    ));
  }

  public synchronized RecipeObservations observeRecipe(String expectedWindow) {
    var samples = traces(expectedWindow, startedAt);
    return RecipeObservations.from(LabMetrics.summarize(expectedWindow, samples, pool), samples);
  }

  public synchronized State activate(Scenario selected) {
    return activate(selected, LabFaults.forScenario(selected));
  }

  public synchronized State activate(LabFaults parameters) {
    return activate(parameters.primaryScenario(), parameters);
  }

  private State activate(Scenario selected, LabFaults parameters) {
    ready = false;
    releaseHolders();
    sqlDelayMs = 0;
    partnerDelayMs = 0;
    String nextWindow = UUID.randomUUID().toString();
    try {
      sqlDelayMs = parameters.sqlDelayMs();
      partnerDelayMs = parameters.partnerDelayMs();
      partnerStatus = parameters.partnerStatus();
      pool.setConnectionTimeout(parameters.connectionTimeoutMs());
      for (int i = 0; i < parameters.reservedConnections(); i++) heldConnections.add(pool.getConnection());
      faults = parameters;
      changes.clear();
      changes.addAll(parameters.changes());
      synchronized (observations) {
        observations.clear();
      }
      scenario = selected;
      startedAt = Instant.now();
      windowId = nextWindow;
    } catch (SQLException e) {
      releaseHolders();
      sqlDelayMs = 0;
      partnerDelayMs = 0;
      partnerStatus = 200;
      faults = LabFaults.forScenario(Scenario.HEALTHY);
      scenario = Scenario.HEALTHY;
      windowId = nextWindow;
      startedAt = Instant.now();
      throw new IllegalStateException("故障窗口初始化失败，请重试", e);
    } finally {
      ready = true;
    }
    return state();
  }

  /** The only mutation surface exposed to the approval workflow. No shell/SQL supplied by a model. */
  public synchronized Instant repair(String expectedWindow, String action) {
    requireWindow(expectedWindow);
    switch (action) {
      case "RESET_SQL_DELAY" -> {
        changes.add(new Change(Instant.now(), "checkout.sqlDelayMs", "" + sqlDelayMs, "0"));
        sqlDelayMs = 0;
      }
      case "RELEASE_POOL_HOLDERS" -> {
        changes.add(new Change(Instant.now(), "checkout.reservedConnections", "" + heldConnections.size(), "0"));
        releaseHolders();
      }
      case "RESET_PARTNER_LATENCY" -> {
        changes.add(new Change(Instant.now(), "inventory.latencyMs", "" + partnerDelayMs, "12"));
        partnerDelayMs = 0;
      }
      default -> throw new IllegalArgumentException("修复动作不在白名单内");
    }
    return Instant.now();
  }

  public synchronized State state() {
    return new State(
      windowId,
      scenario,
      sqlDelayMs > 0 || partnerDelayMs > 0 || partnerStatus != 200 || !heldConnections.isEmpty(),
      ready,
      "checkout-service",
      startedAt,
      metrics(windowId, startedAt)
    );
  }

  public void requireWindow(String expected) {
    if (!ready || !windowId.equals(expected)) throw new IllegalStateException("故障窗口已变化，请重新发起诊断");
  }

  public Metrics metrics(String expected, Instant since) {
    requireWindow(expected);
    var traces = traces(expected, since);
    return LabMetrics.summarize(expected, traces, pool);
  }

  public List<LogEntry> logs(String expected, int limit) {
    return logs(expected, startedAt, limit);
  }

  public List<LogEntry> logs(String expected, Instant since, int limit) {
    return LabMetrics.logs(traces(expected, since), limit, faults.logMessage());
  }

  public Trace trace(String expected, String id) {
    return traces(expected, startedAt)
      .stream()
      .filter(t -> t.id().equals(id))
      .findFirst()
      .orElseThrow(() -> new IllegalArgumentException("调用链不存在或已超出采样窗口"));
  }

  public synchronized List<Change> changes(String expected) {
    requireWindow(expected);
    return List.copyOf(changes);
  }

  public Metrics awaitSamples(String expected, Instant since, int minimum, Duration timeout)
    throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    Metrics result;
    do {
      result = metrics(expected, since);
      if (result.samples() >= minimum) return result;
      Thread.sleep(80);
    } while (System.nanoTime() < deadline);
    throw new IllegalStateException("有效采样不足，请稍后重试诊断");
  }

  private List<Trace> traces(String expected, Instant since) {
    requireWindow(expected);
    synchronized (observations) {
      return observations
        .stream()
        .filter(o -> o.windowId().equals(expected) && !o.trace().startedAt().isBefore(since))
        .map(Observation::trace)
        .toList();
    }
  }

  private void request() {
    if (!ready || Thread.currentThread().isInterrupted()) return;
    String window = windowId;
    Trace trace = workload.request(() -> sqlDelayMs);
    if (trace == null) return;
    synchronized (observations) {
      if (!window.equals(windowId)) return;
      observations.addLast(new Observation(window, trace));
      while (observations.size() > 240) observations.removeFirst();
    }
  }

  private void releaseHolders() {
    for (Connection connection : heldConnections)
      try {
        connection.close();
      } catch (SQLException ignored) {}
    heldConnections.clear();
  }

  @PreDestroy
  public synchronized void close() {
    if (closed) return;
    closed = true;
    ready = false;
    ResourceShutdown.stop(workers);
    releaseHolders();
    workload.close();
  }
}
