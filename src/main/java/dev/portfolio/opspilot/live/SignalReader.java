package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.telemetry.PrometheusClient;
import dev.portfolio.opspilot.telemetry.PrometheusService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * 从 Prometheus 读取一个服务的固定信号清单，与阈值和 1 小时前比较，并找出越界信号的主要来源（接口、下游或实例）。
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

  /** earlier 是 1 小时前的数值，没有数据时为 null。 */
  public record Signal(
    String id,
    String title,
    String unit,
    Double value,
    Double threshold,
    State state,
    Double earlier
  ) {}

  /**
   * 一个主要来源，例如 5xx 最多的接口。
   *
   * @param by 拆分维度：接口、下游、实例等
   * @param perSecond 该来源每秒的请求数，用来判断影响面；连接数、内存等指标没有此项
   */
  public record Hotspot(String signal, String by, String name, Double value, Double perSecond) {}

  /** rising 是没有越过阈值、但比 1 小时前明显升高的信号。 */
  public record Snapshot(
    String service,
    Instant collectedAt,
    List<Signal> signals,
    List<String> breaches,
    List<String> missing,
    List<String> rising,
    List<Hotspot> hotspots
  ) {}

  /** value 为 null 表示当时没有数据，例如服务停机。 */
  public record TrendPoint(Instant timestamp, Double value) {}

  /** points 按时间等间隔排列；整段时间都没有数据时为空。 */
  public record Trend(String service, String signal, String title, String unit, int minutes, List<TrendPoint> points) {}

  /**
   * 一项信号最近两天的走势，供每日巡检比较。每个点覆盖 30 分钟，没有数据的时段为 null；{@code up} 是这 30 分钟里可达的时间比例。
   *
   * @param threshold 为 null 表示没有阈值
   */
  record Daily(String id, String title, String unit, Double threshold, List<Double> yesterday, List<Double> today) {}

  /** 拆分维度：页面显示的名称和对应的标签。 */
  private enum Split {
    ENDPOINT("接口", "method", "uri"),
    DOWNSTREAM("下游", "client_name", "method", "uri"),
    POOL("连接池", "instance", "pool"),
    INSTANCE("实例", "instance");

    private final String title;
    private final List<String> labels;

    Split(String title, String... labels) {
      this.title = title;
      this.labels = List.of(labels);
    }
  }

  /**
   * 信号定义。比例和平均值写成 part / whole，这样整体数值和各来源的数值共用同一份定义；whole 为 null 时 part 就是信号本身。
   *
   * @param threshold null 表示仅供参考；{@code up} 低于阈值为异常，其余信号达到阈值为异常
   */
  private record Definition(
    String id,
    String title,
    String unit,
    String aggregate,
    String part,
    String whole,
    int scale,
    ToDoubleFunction<LiveSettings.Slo> threshold,
    List<Split> splits
  ) {
    String overall() {
      return whole == null
        ? aggregate + "(" + part + ")"
        : "(sum(" + part + ") or vector(0)) / sum(" + whole + ") * " + scale;
    }

    /** 影响最大的 3 个来源：比例类按分子排序，这样偶尔失败一次的冷门接口不会排在前面。 */
    private String top(String group) {
      String each = aggregate + group + "(" + part + ")";
      return id.equals("up") ? "bottomk(3, " + each + " < 1)" : "topk(3, " + each + " > 0)";
    }

    String hotspots(Split split) {
      String group = " by (" + String.join(",", split.labels) + ") ";
      return whole == null
        ? top(group)
        : "sum" + group + "(" + part + ") / sum" + group + "(" + whole + ") * " + scale + " and " + top(group);
    }

    String volume(Split split) {
      String group = " by (" + String.join(",", split.labels) + ") ";
      return "sum" + group + "(" + whole + ") and " + top(group);
    }
  }

  /** 窗口太长会把刚发生的异常稀释掉，太短则抓取间隔较大时没有数据；2 分钟适合不超过 30 秒的抓取间隔。 */
  static final String WINDOW = "2m";
  /** CPU 使用率本身已经是一段时间的平均，取 1 分钟即可；窗口再长，刚打满时反而看不出来。 */
  private static final String GAUGE_WINDOW = "1m";
  static final int DAILY_STEP_MINUTES = 30;
  private static final int EARLIER_SECONDS = 3600;
  private static final int CACHE_SECONDS = 15;
  /** 排除监控自身的抓取请求，否则低流量服务的耗时和错误率会被拉低。 */
  private static final String BUSINESS = "{$,uri!~\"/actuator.*\"";
  /** 这些瞬时值平时就会波动，不参与“明显升高”的判断。 */
  private static final Set<String> FLUCTUATING = Set.of("up", "instances", "pool_active", "pool_max");

  private static final String HTTP = "http_server_requests_seconds";
  private static final String CLIENT = "http_client_requests_seconds";
  private static final String HOLD = "hikaricp_connections_usage_seconds";

  private static final List<Definition> CATALOG = List.of(
    gauge("up", "实例状态（最差的一个）", "0/1", "min", "up{$}", s -> 1, Split.INSTANCE),
    gauge("instances", "实例数", "个", "count", "up{$}", null),
    gauge("recent_starts", "30 分钟内启动的实例", "个", "sum", "(time() - process_start_time_seconds{$}) < bool 1800", null),
    gauge("request_rate", "请求速率", "req/s", "sum", "rate(" + HTTP + "_count" + BUSINESS + "}[$w])", null),
    ratio(
      "error_ratio",
      "HTTP 5xx 比例",
      "rate(" + HTTP + "_count" + BUSINESS + ",status=~\"5..\"}[$w])",
      "rate(" + HTTP + "_count" + BUSINESS + "}[$w])",
      LiveSettings.Slo::errorRatio,
      Split.ENDPOINT,
      Split.INSTANCE
    ),
    mean("mean_latency_ms", "平均响应时间", HTTP, BUSINESS, LiveSettings.Slo::meanLatencyMs, Split.ENDPOINT, Split.INSTANCE),
    gauge("pool_active", "数据库活跃连接", "个", "max", "hikaricp_connections_active{$}", null),
    gauge("pool_max", "数据库连接池上限", "个", "max", "hikaricp_connections_max{$}", null),
    gauge(
      "pool_disconnected",
      "连不上数据库的连接池",
      "个",
      "sum",
      // 一个连接都没有，同时还有线程在等：不是空闲，而是建不起连接。
      "(hikaricp_connections{$} == bool 0) * (max_over_time(hikaricp_connections_pending{$}[$w]) > bool 0)",
      s -> 1,
      Split.POOL
    ),
    gauge("pool_pending", "等待连接的线程", "个", "max", "max_over_time(hikaricp_connections_pending{$}[$w])", s -> 1, Split.POOL),
    gauge("pool_timeouts", "获取连接超时次数", "次", "sum", "increase(hikaricp_connections_timeout_total{$}[$w])", s -> 1, Split.POOL),
    mean("connection_hold_ms", "单次占用连接时间", HOLD, "{$", LiveSettings.Slo::connectionHoldMs, Split.POOL),
    gauge(
      "pool_unreturned",
      "长时间没有归还的连接",
      "个",
      // 与 pool_max 一样取单个连接池；几个实例各有一两个没有归还，加起来不等于泄漏。
      "max",
      // 占用时间在归还时才计入，所以平均活跃数减去每秒归还的占用时间，就是一直没有归还的连接数。
      "clamp_min(avg_over_time(hikaricp_connections_active{$}[$w]) - rate(" + HOLD + "_sum{$}[$w]), 0)",
      null
    ),
    mean("downstream_mean_ms", "下游平均耗时", CLIENT, "{$", LiveSettings.Slo::downstreamMeanMs, Split.DOWNSTREAM, Split.INSTANCE),
    ratio(
      "downstream_error_ratio",
      "下游失败比例",
      "rate(" + CLIENT + "_count{$,outcome=~\"SERVER_ERROR|UNKNOWN\"}[$w])",
      "rate(" + CLIENT + "_count{$}[$w])",
      LiveSettings.Slo::downstreamErrorRatio,
      Split.DOWNSTREAM,
      Split.INSTANCE
    ),
    gauge(
      "cpu_usage",
      "CPU 使用率",
      "ratio",
      "max",
      // 整台机器（容器里是整个容器）的使用率：同一台机器上的其他进程占满 CPU，本服务一样会变慢。
      "avg_over_time(system_cpu_usage{$}[$g])",
      LiveSettings.Slo::cpuUsageRatio,
      Split.INSTANCE
    ),
    gauge("process_cpu", "其中本服务占用的 CPU", "ratio", "max", "avg_over_time(process_cpu_usage{$}[$g])", null),
    gauge("heap_after_gc", "GC 后堆占用", "ratio", "max", "jvm_memory_usage_after_gc{$}", LiveSettings.Slo::heapAfterGcRatio, Split.INSTANCE),
    gauge("gc_overhead", "GC 占用 CPU 比例", "ratio", "max", "jvm_gc_overhead{$}", s -> 0.2, Split.INSTANCE)
  );

  private static Definition gauge(
    String id,
    String title,
    String unit,
    String aggregate,
    String expression,
    ToDoubleFunction<LiveSettings.Slo> threshold,
    Split... splits
  ) {
    return new Definition(id, title, unit, aggregate, expression, null, 1, threshold, List.of(splits));
  }

  private static Definition ratio(
    String id,
    String title,
    String part,
    String whole,
    ToDoubleFunction<LiveSettings.Slo> threshold,
    Split... splits
  ) {
    return new Definition(id, title, "ratio", "sum", part, whole, 1, threshold, List.of(splits));
  }

  private static Definition mean(
    String id,
    String title,
    String metric,
    String selector,
    ToDoubleFunction<LiveSettings.Slo> threshold,
    Split... splits
  ) {
    String sum = "rate(" + metric + "_sum" + selector + "}[$w])";
    String count = "rate(" + metric + "_count" + selector + "}[$w])";
    return new Definition(id, title, "ms", "sum", sum, count, 1000, threshold, List.of(splits));
  }

  private final PrometheusService prometheus;
  private final Map<String, Snapshot> recent = new ConcurrentHashMap<>();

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
    requireRead(prometheus.instant("vector(1)"));
  }

  /** 供页面展示现状：短时间内重复读取共用一份结果，避免多个页面同时刷新给 Prometheus 增加压力。 */
  public Snapshot recent(LiveSettings.Service service) {
    return recent.compute(service.name(), (name, last) ->
      last != null && last.collectedAt().plusSeconds(CACHE_SECONDS).isAfter(Instant.now()) ? last : snapshot(service)
    );
  }

  public Snapshot snapshot(LiveSettings.Service service) {
    var signals = CATALOG.stream().map(item -> read(item, service)).toList();
    var breaches = ids(signals, State.BREACH);
    var rising = signals.stream().filter(SignalReader::rising).map(Signal::id).toList();
    return new Snapshot(
      service.name(),
      Instant.now(),
      signals,
      breaches,
      ids(signals, State.NO_DATA),
      rising,
      breaches.isEmpty() ? List.of() : hotspots(service, signals, breaches, rising)
    );
  }

  public Trend trend(LiveSettings.Service service, String id, int minutes) {
    var item = CATALOG.stream()
      .filter(d -> d.id().equals(id))
      .findFirst()
      .orElseThrow(() -> new IllegalArgumentException("signal 必须是：" + String.join(", ", ids())));
    if (!Set.of(15, 30, 60).contains(minutes)) throw new IllegalArgumentException("minutes 只能为 15、30 或 60");
    // 每次取 31 个点：间隔最大 2 分钟，不超过统计窗口，不会漏掉尖峰，也不占用太多模型上下文。
    int step = minutes * 2;
    long end = Instant.now().getEpochSecond();
    long start = end - minutes * 60L;
    var points = points(requireRead(prometheus.range(bind(item.overall(), service), start, end, step)), start, end, step);
    return new Trend(service.name(), item.id(), item.title(), item.unit(), minutes, points);
  }

  /** 有阈值的信号，加上启动次数和请求速率，今天与昨天各 48 个点。 */
  List<Daily> daily(LiveSettings.Service service) {
    int step = DAILY_STEP_MINUTES * 60;
    long now = Instant.now().getEpochSecond();
    var result = new ArrayList<Daily>();
    for (var item : CATALOG) {
      if (item.threshold() == null && !Set.of("recent_starts", "request_rate").contains(item.id())) continue;
      // 停机可能只有几分钟，落在两个取样时刻之间就看不到，所以取这段时间的平均。
      String overall = item.id().equals("up") ? "min(avg_over_time(up{$}[$w]))" : item.overall();
      String expression = bind(overall, service, DAILY_STEP_MINUTES + "m", DAILY_STEP_MINUTES + "m");
      var days = Stream.of(now - 86400, now)
        .map(end -> points(requireRead(prometheus.range(expression, end - 86400 + step, end, step)), end - 86400 + step, end, step))
        .toList();
      Double threshold = item.threshold() == null ? null : item.threshold().applyAsDouble(service.slo());
      result.add(new Daily(item.id(), item.title(), item.unit(), threshold, values(days.getFirst()), values(days.getLast())));
    }
    return result;
  }

  private static List<Double> values(List<TrendPoint> points) {
    return points.stream().map(TrendPoint::value).collect(Collectors.toCollection(ArrayList::new));
  }

  /** 按固定间隔排列。Prometheus 不返回没有数据的时刻，这里补成 null，否则停机的那段时间会被连成一条平稳的线。 */
  private static List<TrendPoint> points(PrometheusClient.Result result, long start, long end, int step) {
    if (result.series().isEmpty()) return List.of();
    var values = new HashMap<Long, Double>();
    result.series().getFirst().points().forEach(p -> values.put((long) p.timestamp(), round(p.value())));
    var points = new ArrayList<TrendPoint>();
    for (long time = start; time <= end; time += step) points.add(new TrendPoint(Instant.ofEpochSecond(time), values.get(time)));
    return List.copyOf(points);
  }

  /** 用一次范围查询取回现在与 1 小时前两个点。 */
  private Signal read(Definition item, LiveSettings.Service service) {
    long now = Instant.now().getEpochSecond();
    var result = requireRead(
      prometheus.range(bind(item.overall(), service), now - EARLIER_SECONDS, now, EARLIER_SECONDS)
    );
    Double value = null;
    Double earlier = null;
    if (!result.series().isEmpty()) for (var point : result.series().getFirst().points()) {
      if (point.timestamp() == now) value = round(point.value());
      else earlier = round(point.value());
    }
    Double threshold = item.threshold() == null ? null : item.threshold().applyAsDouble(service.slo());
    return new Signal(item.id(), item.title(), item.unit(), value, threshold, judge(item, value, threshold), earlier);
  }

  private static State judge(Definition item, Double value, Double threshold) {
    if (value == null) return State.NO_DATA;
    if (threshold == null) return State.INFO;
    boolean breach = item.id().equals("up") ? value < threshold : value >= threshold;
    return breach ? State.BREACH : State.OK;
  }

  /** 至少是 1 小时前的 3 倍，并且已经达到阈值的四分之一，避免把 1 ms 到 3 ms 这样的变化当成异常。 */
  private static boolean rising(Signal s) {
    if (s.value() == null || s.earlier() == null || s.state() == State.BREACH || FLUCTUATING.contains(s.id())) return false;
    double floor = s.threshold() == null ? 1 : s.threshold() / 4;
    return s.value() >= floor && s.value() >= 3 * s.earlier();
  }

  /** 拆分越界和明显升高的信号；错误率和耗时都没有越界时，附上耗时最多的接口，帮助判断影响面。 */
  private List<Hotspot> hotspots(LiveSettings.Service service, List<Signal> signals, List<String> breaches, List<String> rising) {
    boolean located = breaches.contains("error_ratio") || breaches.contains("mean_latency_ms");
    boolean single = signals.stream().anyMatch(s -> s.id().equals("instances") && s.value() != null && s.value() <= 1);
    var result = new ArrayList<Hotspot>();
    for (var item : CATALOG) {
      boolean abnormal = breaches.contains(item.id()) || rising.contains(item.id());
      if (!abnormal && (located || !item.id().equals("mean_latency_ms"))) continue;
      for (var split : item.splits()) {
        // 只有一个实例时，再按实例拆分请求没有意义。
        if (split == Split.INSTANCE && single && item.splits().size() > 1) continue;
        result.addAll(split(item, split, service));
      }
    }
    return List.copyOf(result);
  }

  private List<Hotspot> split(Definition item, Split split, LiveSettings.Service service) {
    var volume = new HashMap<String, Double>();
    if (item.whole() != null) {
      var counts = requireRead(prometheus.instant(bind(item.volume(split), service)));
      counts.series().forEach(s -> volume.put(name(s, split), s.points().getFirst().value()));
    }
    var order = Comparator.comparingDouble((Hotspot h) ->
      h.value() * (h.perSecond() == null ? 1 : h.perSecond())
    );
    var all = requireRead(prometheus.instant(bind(item.hotspots(split), service)))
      .series()
      .stream()
      .filter(s -> s.points().getFirst().value() != null)
      .map(s ->
        new Hotspot(
          item.id(),
          split.title,
          name(s, split),
          round(s.points().getFirst().value()),
          round(volume.get(name(s, split)))
        )
      )
      .sorted(order.reversed())
      .toList();
    // 只保留自身也越界的来源；整体越界但没有单个来源越界时，留下影响最大的一个。
    double threshold = item.threshold().applyAsDouble(service.slo());
    var over = all.stream().filter(h -> judge(item, h.value(), threshold) == State.BREACH).toList();
    return over.isEmpty() ? all.stream().limit(1).toList() : over;
  }

  private static String name(PrometheusClient.Series series, Split split) {
    return split.labels
      .stream()
      .map(label -> series.labels().getOrDefault(label, ""))
      .filter(text -> !text.isEmpty())
      .collect(Collectors.joining(" "));
  }

  /** 数据源不可用时立即停止，避免把“读不到”误报成“没有异常”，也避免逐条等待超时。 */
  private static PrometheusClient.Result requireRead(PrometheusClient.Result result) {
    if (result.status().equals("ERROR")) throw new IllegalStateException(result.message());
    return result;
  }

  private static List<String> ids(List<Signal> signals, State state) {
    return signals
      .stream()
      .filter(s -> s.state() == state)
      .map(Signal::id)
      .toList();
  }

  private static String bind(String expression, LiveSettings.Service service) {
    return bind(expression, service, WINDOW, GAUGE_WINDOW);
  }

  private static String bind(String expression, LiveSettings.Service service, String window, String gaugeWindow) {
    // PromQL 字符串与 JSON 一样用反斜杠转义，先转义反斜杠再转义引号。
    String job = service.job().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    return expression.replace("$w", window).replace("$g", gaugeWindow).replace("$", "job=\"" + job + "\"");
  }

  private static Double round(Double value) {
    return value == null ? null : Math.round(value * 10000) / 10000.0;
  }
}
