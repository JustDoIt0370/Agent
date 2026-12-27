package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.runtime.ResourceShutdown;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 每日巡检：比较每个服务最近 24 小时与前一天，找出没有告警、但已经异常或正在变差的信号，汇总成一条群消息。
 *
 * <p>不调用模型。两天各取同样的时段比较，白天和夜间的流量差异不会造成误报。
 */
@Service
public class LiveInspector {

  private static final Logger log = LoggerFactory.getLogger(LiveInspector.class);
  private static final Duration DAY = Duration.ofDays(1);
  /** 半天以上的数据才能代表这一天，否则不与前一天比较。 */
  private static final int ENOUGH = 24;
  private static final int MAX_FINDINGS = 5;

  /** 按严重程度排列。 */
  public enum Level {
    BAD,
    WATCH,
    NO_DATA,
    GOOD,
  }

  public record Finding(Level level, String text) {}

  public record ServiceReport(String service, String owner, Level level, List<Finding> findings) {}

  /** @param unconfirmed 过去 24 小时由告警触发、还没有人确认实际原因的诊断数 */
  public record Report(String id, Instant createdAt, List<ServiceReport> services, int unconfirmed) {}

  private final LiveSettings settings;
  private final SignalReader signals;
  private final LiveDesk desk;
  private final IncidentReviews reviews;
  private final Notifier notifier;
  private final DocumentStore store;
  private final ScheduledThreadPoolExecutor jobs = new ScheduledThreadPoolExecutor(1, ResourceShutdown.threads("inspection"));
  private volatile Future<?> running;

  public LiveInspector(
    LiveSettings settings,
    SignalReader signals,
    LiveDesk desk,
    IncidentReviews reviews,
    Notifier notifier,
    DocumentStore store
  ) {
    this.settings = settings;
    this.signals = signals;
    this.desk = desk;
    this.reviews = reviews;
    this.notifier = notifier;
    this.store = store;
  }

  /** 每次只安排下一次，夏令时切换和运行时长都不会让时间偏移。 */
  @PostConstruct
  void schedule() {
    settings.inspection().ifPresent(time -> jobs.schedule(this::daily, untilNext(time, ZonedDateTime.now()).toMillis(), TimeUnit.MILLISECONDS));
  }

  static Duration untilNext(LocalTime time, ZonedDateTime now) {
    var next = now.with(time);
    if (!next.isAfter(now)) next = now.plusDays(1).with(time);
    return Duration.between(now, next);
  }

  private void daily() {
    try {
      if (signals.configured() && !settings.services().isEmpty()) notifier.inspected(inspect());
    } catch (RuntimeException e) {
      log.error("Daily inspection failed", e);
    } finally {
      schedule();
    }
  }

  /** 由页面手动开始，只更新页面，不发群。 */
  public synchronized void start() {
    if (!signals.configured()) throw new IllegalStateException("请先配置 PROMETHEUS_BASE_URL 并重启");
    if (settings.services().isEmpty()) throw new IllegalStateException("还没有接入服务");
    if (running()) throw new IllegalStateException("巡检正在进行，请稍候");
    running = jobs.submit(() -> {
      try {
        inspect();
      } catch (RuntimeException e) {
        log.error("Inspection failed", e);
      }
    });
  }

  public boolean running() {
    return running != null && !running.isDone();
  }

  public Optional<Report> latest() {
    return store.list("inspection", Report.class).stream().findFirst();
  }

  Report inspect() {
    var since = Instant.now().minus(DAY);
    var alerts = desk.incidents().stream().filter(i -> i.lastSeenAt().isAfter(since)).toList();
    var services = settings
      .services()
      .stream()
      .map(s -> inspect(s, alerts.stream().anyMatch(a -> a.service().equals(s.name()))))
      .sorted(Comparator.comparing(ServiceReport::level))
      .toList();
    int unconfirmed = (int) alerts
      .stream()
      .map(LiveDesk.Incident::runId)
      .filter(Objects::nonNull)
      .distinct()
      .filter(id -> reviews.find(id).isEmpty())
      .count();
    var report = new Report(UUID.randomUUID().toString(), Instant.now(), services, unconfirmed);
    store.save("inspection", report.id(), report);
    return report;
  }

  private ServiceReport inspect(LiveSettings.Service service, boolean alerted) {
    List<Finding> findings;
    try {
      findings = examine(signals.daily(service), Set.copyOf(signals.recent(service).breaches()), alerted);
    } catch (IllegalStateException e) {
      findings = List.of(new Finding(Level.NO_DATA, "读取失败：" + e.getMessage()));
    }
    var level = findings.stream().map(Finding::level).min(Comparator.naturalOrder()).orElse(Level.GOOD);
    return new ServiceReport(service.name(), service.owner(), level, findings);
  }

  /**
   * @param breaches 此刻越界的信号；走势的每个点是 30 分钟的平均，看不出现在是否还在发生
   * @param alerted 过去 24 小时收到过这个服务的告警；没有收到时说明告警规则可能没有覆盖
   */
  static List<Finding> examine(List<SignalReader.Daily> signals, Set<String> breaches, boolean alerted) {
    if (signals.stream().filter(s -> s.id().equals("up")).allMatch(s -> known(s.today()).isEmpty())) {
      return List.of(new Finding(Level.NO_DATA, "过去 24 小时没有数据，请检查 Prometheus 是否在抓取"));
    }
    var findings = new ArrayList<Finding>();
    blind(signals).ifPresent(findings::add);
    for (var s : signals) examine(s, breaches.contains(s.id()), alerted ? "" : "，期间没有收到告警").ifPresent(findings::add);
    return findings.stream().sorted(Comparator.comparing(Finding::level)).limit(MAX_FINDINGS).toList();
  }

  /** 错误率和耗时整天没有数据时，其他信号都正常也不能说服务正常；整天不可达时没有数据是必然的，不必再说一遍。 */
  private static Optional<Finding> blind(List<SignalReader.Daily> signals) {
    var measured = signals.stream().filter(s -> !known(s.today()).isEmpty()).map(SignalReader.Daily::id).toList();
    boolean down = signals.stream().filter(s -> s.id().equals("up")).flatMap(s -> known(s.today()).stream()).allMatch(v -> v == 0);
    if (down || measured.contains("error_ratio") || measured.contains("mean_latency_ms")) return Optional.empty();
    return Optional.of(new Finding(Level.NO_DATA, measured.contains("request_rate")
      ? "过去 24 小时没有收到请求，错误率和耗时无法判断"
      : "过去 24 小时没有错误率和耗时的数据，请检查服务是否暴露了 http_server_requests 指标"));
  }

  private static Optional<Finding> examine(SignalReader.Daily signal, boolean now, String silent) {
    var today = known(signal.today());
    if (today.isEmpty()) return Optional.empty();
    return switch (signal.id()) {
      case "recent_starts" -> starts(signal);
      case "request_rate" -> Optional.empty();
      case "up" -> {
        long down = Math.round(today.stream().mapToDouble(v -> (1 - v) * SignalReader.DAILY_STEP_MINUTES).sum());
        yield down < 1 && !now ? Optional.empty() : finding(now, "至少一个实例不可达，累计约 " + time(Math.max(1, down)) + silent);
      }
      // 半小时内只要有一次排队就会计入，太常见，不作为巡检结论；真正影响请求的是获取连接超时。
      case "pool_pending" -> Optional.empty();
      default -> trend(signal, today, now, silent);
    };
  }

  /** 每个点统计之前 30 分钟内启动的实例，相加就是一天的启动次数。 */
  private static Optional<Finding> starts(SignalReader.Daily signal) {
    long today = Math.round(known(signal.today()).stream().mapToDouble(v -> v).sum());
    long yesterday = Math.round(known(signal.yesterday()).stream().mapToDouble(v -> v).sum());
    if (today < 3 || today <= 2 * yesterday) return Optional.empty();
    return finding(false, "启动了 " + today + " 次实例，前一天 " + yesterday + " 次；如果不是发布，请检查是否在反复重启");
  }

  private static Optional<Finding> trend(SignalReader.Daily signal, List<Double> today, boolean now, String silent) {
    double threshold = signal.threshold();
    double peak = Collections.max(today);
    long over = today.stream().filter(v -> v >= threshold).count();
    // 每个点是 30 分钟的平均，其中越界的可能只有几分钟，所以只能给出上限。
    if (over > 0) return finding(
      now,
      signal.title() + "越过阈值 " + show(threshold, signal) + "，累计不超过 " + time(over * SignalReader.DAILY_STEP_MINUTES) + "，最高 " +
      show(peak, signal) + silent
    );
    if (now) return finding(true, signal.title() + "刚刚越过阈值 " + show(threshold, signal));
    var rise = signal.id().equals("heap_after_gc") ? growth(signal) : Optional.<Finding>empty();
    if (rise.isPresent()) return rise;
    var yesterday = known(signal.yesterday());
    double usual = median(today);
    if (today.size() >= ENOUGH && yesterday.size() >= ENOUGH && usual >= threshold / 4 && usual >= 1.5 * median(yesterday)) return finding(
      false,
      signal.title() + "多数时间在 " + show(usual, signal) + "，前一天是 " + show(median(yesterday), signal) + "（阈值 " + show(threshold, signal) + "）"
    );
    return peak >= 0.8 * threshold
      ? finding(false, signal.title() + "最高到 " + show(peak, signal) + "，接近阈值 " + show(threshold, signal))
      : Optional.empty();
  }

  /** 内存泄漏的特征是持续上涨：用直线拟合，足够吻合、且三天内会到达阈值时才提示。 */
  private static Optional<Finding> growth(SignalReader.Daily signal) {
    var points = signal.today();
    var x = IntStream.range(0, points.size()).filter(i -> points.get(i) != null).boxed().toList();
    if (x.size() < ENOUGH / 2) return Optional.empty();
    double meanX = x.stream().mapToDouble(i -> i).average().orElse(0);
    double meanY = x.stream().mapToDouble(points::get).average().orElse(0);
    double xy = x.stream().mapToDouble(i -> (i - meanX) * (points.get(i) - meanY)).sum();
    double xx = x.stream().mapToDouble(i -> (i - meanX) * (i - meanX)).sum();
    double yy = x.stream().mapToDouble(i -> (points.get(i) - meanY) * (points.get(i) - meanY)).sum();
    double slope = xy / xx;
    double fit = yy == 0 ? 0 : xy * xy / (xx * yy);
    double current = last(signal);
    double hours = (signal.threshold() - current) / slope * SignalReader.DAILY_STEP_MINUTES / 60;
    if (slope <= 0 || fit < 0.7 || current < signal.threshold() / 2 || hours > 72) return Optional.empty();
    return finding(
      false,
      signal.title() + "持续上涨，现在 " + show(current, signal) + "，按今天的速度约 " + Math.max(1, Math.round(hours)) + " 小时后达到阈值 " +
      show(signal.threshold(), signal) + "，请排查内存泄漏"
    );
  }

  private static Optional<Finding> finding(boolean now, String text) {
    return Optional.of(new Finding(now ? Level.BAD : Level.WATCH, (now ? "正在发生：" : "") + text));
  }

  private static List<Double> known(List<Double> values) {
    return values.stream().filter(Objects::nonNull).toList();
  }

  private static double last(SignalReader.Daily signal) {
    return known(signal.today()).getLast();
  }

  private static double median(List<Double> values) {
    return values.stream().sorted().toList().get(values.size() / 2);
  }

  private static String time(long minutes) {
    return minutes < 60 ? minutes + " 分钟" : String.format(Locale.ROOT, minutes % 60 == 0 ? "%.0f 小时" : "%.1f 小时", minutes / 60.0);
  }

  private static String show(double value, SignalReader.Daily signal) {
    return LiveRules.number(value, signal.unit());
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(jobs);
  }
}
