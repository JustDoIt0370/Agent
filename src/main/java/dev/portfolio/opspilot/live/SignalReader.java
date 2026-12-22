package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.telemetry.PrometheusClient;
import dev.portfolio.opspilot.telemetry.PrometheusService;
import java.time.Instant;
import java.util.*;
import java.util.function.ToDoubleFunction;
import org.springframework.stereotype.Component;

/**
 * 从 Prometheus 读取一个服务的固定信号清单，并与该服务的阈值比较。
 *
 * <p>指标名采用 Spring Boot Actuator + Micrometer 的默认命名。没有数据的信号标为 NO_DATA，不当作正常。
 */
@Component
public class SignalReader {

  public enum State {
    OK,
    BREACH,
    NO_DATA,
    /** 只供参考，没有阈值。 */
    INFO,
  }

  public record Signal(String id, String title, String unit, Double value, Double threshold, State state) {}

  public record Snapshot(
    String service,
    Instant collectedAt,
    List<Signal> signals,
    List<String> breaches,
    List<String> missing
  ) {}

  public record TrendPoint(Instant timestamp, Double value) {}

  public record Trend(String service, String signal, String title, String unit, int minutes, List<TrendPoint> points) {}

  /** threshold 为 null 表示仅供参考；{@code up} 低于阈值为异常，其余信号达到阈值为异常。 */
  private record Definition(
    String id,
    String title,
    String unit,
    String expression,
    ToDoubleFunction<LiveSettings.Slo> threshold
  ) {}

  /** 窗口太长会把刚发生的异常稀释掉，太短则抓取间隔较大时没有数据；2 分钟适合不超过 30 秒的抓取间隔。 */
  static final String WINDOW = "2m";
  /** 排除监控自身的抓取请求，否则低流量服务的耗时和错误率会被拉低。 */
  private static final String BUSINESS = "{$,uri!~\"/actuator.*\"";

  private static final String HTTP = "http_server_requests_seconds";
  private static final String CLIENT = "http_client_requests_seconds";
  private static final String HOLD = "hikaricp_connections_usage_seconds";

  private static final List<Definition> CATALOG = List.of(
    new Definition("up", "实例可达（最差实例）", "0/1", "min(up{$})", s -> 1),
    new Definition("request_rate", "请求速率", "req/s", "sum(rate(" + HTTP + "_count" + BUSINESS + "}[$w]))", null),
    new Definition(
      "error_ratio",
      "HTTP 5xx 比例",
      "ratio",
      "(sum(rate(" + HTTP + "_count" + BUSINESS + ",status=~\"5..\"}[$w])) or vector(0)) / sum(rate(" + HTTP + "_count" + BUSINESS + "}[$w]))",
      LiveSettings.Slo::errorRatio
    ),
    new Definition("mean_latency_ms", "平均响应时间", "ms", mean(HTTP, BUSINESS), LiveSettings.Slo::meanLatencyMs),
    new Definition("pool_active", "数据库活跃连接", "个", "max(hikaricp_connections_active{$})", null),
    new Definition("pool_max", "数据库连接池上限", "个", "max(hikaricp_connections_max{$})", null),
    new Definition("pool_pending", "等待连接的线程", "个", "max(max_over_time(hikaricp_connections_pending{$}[$w]))", s -> 1),
    new Definition("pool_timeouts", "获取连接超时次数", "次", "sum(increase(hikaricp_connections_timeout_total{$}[$w]))", s -> 1),
    new Definition("connection_hold_ms", "单次占用连接时间", "ms", mean(HOLD, "{$"), LiveSettings.Slo::connectionHoldMs),
    new Definition("downstream_mean_ms", "下游平均耗时", "ms", mean(CLIENT, "{$"), LiveSettings.Slo::downstreamMeanMs),
    new Definition(
      "downstream_error_ratio",
      "下游失败比例",
      "ratio",
      "(sum(rate(" + CLIENT + "_count{$,outcome=~\"SERVER_ERROR|UNKNOWN\"}[$w])) or vector(0)) / sum(rate(" +
        CLIENT + "_count{$}[$w]))",
      LiveSettings.Slo::downstreamErrorRatio
    ),
    new Definition("heap_after_gc", "GC 后堆占用", "ratio", "max(jvm_memory_usage_after_gc{$})", LiveSettings.Slo::heapAfterGcRatio),
    new Definition("gc_overhead", "GC 占用 CPU 比例", "ratio", "max(jvm_gc_overhead{$})", s -> 0.2)
  );

  private static String mean(String metric, String selector) {
    return "sum(rate(" + metric + "_sum" + selector + "}[$w])) / sum(rate(" + metric + "_count" + selector + "}[$w])) * 1000";
  }

  private final PrometheusService prometheus;

  public SignalReader(PrometheusService prometheus) {
    this.prometheus = prometheus;
  }

  static List<String> ids() {
    return CATALOG.stream().map(Definition::id).toList();
  }

  public boolean configured() {
    return prometheus.configured();
  }

  /** 调查开始前确认数据源可用；失败时给出可读原因，而不是让工具反复报错直到轮次用尽。 */
  public void requireAvailable() {
    var result = prometheus.instant("vector(1)");
    if (result.status().equals("ERROR")) throw new IllegalStateException(result.message());
  }

  public Snapshot snapshot(LiveSettings.Service service) {
    var signals = new ArrayList<Signal>();
    for (var item : CATALOG) {
      var result = prometheus.instant(expression(item, service));
      // 数据源不可用时立即停止，避免把“读不到”误报成“没有异常”，也避免逐条等待超时。
      if (result.status().equals("ERROR")) throw new IllegalStateException(result.message());
      signals.add(judge(item, service, value(result)));
    }
    return new Snapshot(
      service.name(),
      Instant.now(),
      List.copyOf(signals),
      ids(signals, State.BREACH),
      ids(signals, State.NO_DATA)
    );
  }

  public Trend trend(LiveSettings.Service service, String id, int minutes) {
    var item = CATALOG.stream()
      .filter(d -> d.id().equals(id))
      .findFirst()
      .orElseThrow(() -> new IllegalArgumentException("signal 必须是：" + String.join(", ", ids())));
    if (!Set.of(15, 30, 60).contains(minutes)) throw new IllegalArgumentException("minutes 只能为 15、30 或 60");
    var result = prometheus.range(expression(item, service), minutes);
    if (result.status().equals("ERROR")) throw new IllegalStateException(result.message());
    var points = result.series().isEmpty()
      ? List.<TrendPoint>of()
      : result.series().getFirst().points()
        .stream()
        .map(p -> new TrendPoint(Instant.ofEpochSecond((long) p.timestamp()), round(p.value())))
        .toList();
    return new Trend(service.name(), item.id(), item.title(), item.unit(), minutes, points);
  }

  private static Signal judge(Definition item, LiveSettings.Service service, Double value) {
    Double threshold = item.threshold() == null ? null : item.threshold().applyAsDouble(service.slo());
    State state;
    if (value == null) state = State.NO_DATA;
    else if (threshold == null) state = State.INFO;
    else if (item.id().equals("up")) state = value < threshold ? State.BREACH : State.OK;
    else state = value >= threshold ? State.BREACH : State.OK;
    return new Signal(item.id(), item.title(), item.unit(), round(value), threshold, state);
  }

  private static Double value(PrometheusClient.Result result) {
    if (result.series().isEmpty() || result.series().getFirst().points().isEmpty()) return null;
    return result.series().getFirst().points().getFirst().value();
  }

  private static List<String> ids(List<Signal> signals, State state) {
    return signals
      .stream()
      .filter(s -> s.state() == state)
      .map(Signal::id)
      .toList();
  }

  private static String expression(Definition item, LiveSettings.Service service) {
    // PromQL 字符串与 JSON 一样用反斜杠转义，先转义反斜杠再转义引号。
    String job = service.job().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    return item.expression().replace("$w", WINDOW).replace("$", "job=\"" + job + "\"");
  }

  private static Double round(Double value) {
    return value == null ? null : Math.round(value * 10000) / 10000.0;
  }
}
