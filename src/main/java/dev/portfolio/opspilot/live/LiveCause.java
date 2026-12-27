package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/**
 * 真实服务的根因分类，以及每一类必须有哪些越界信号支撑。
 *
 * <p>{@link LiveRules} 用它分类，{@link LiveScope} 用它检查结论：引用的信号里没有对应越界项时，结论会被拒绝。
 */
public enum LiveCause {
  INSTANCE_DOWN("实例不可达", "up"),
  DATABASE_UNREACHABLE("数据库连不上", "pool_disconnected"),
  SLOW_DATABASE("数据库慢", "connection_hold_ms"),
  POOL_EXHAUSTION("连接池耗尽", "pool_pending", "pool_timeouts"),
  DOWNSTREAM_FAILURE("下游异常", "downstream_mean_ms", "downstream_error_ratio"),
  JVM_MEMORY_PRESSURE("JVM 内存压力", "heap_after_gc", "gc_overhead"),
  CPU_SATURATION("CPU 打满", "cpu_usage"),
  /** 代码缺陷、配置错误等。没有专门的指标，靠排除其他原因，再由日志中的异常确认。 */
  APPLICATION_ERROR("应用报错", "error_ratio"),
  HEALTHY("未发现异常"),
  UNKNOWN("转人工排查");

  private final String title;
  private final Set<String> signals;

  LiveCause(String title, String... signals) {
    this.title = title;
    this.signals = Set.of(signals);
  }

  public String title() {
    return title;
  }

  public Set<String> signals() {
    return signals;
  }

  /** 有明确根因的故障分类，不含“未发现异常”和“转人工”。 */
  public boolean isFault() {
    return !signals.isEmpty();
  }

  /** 这类根因会引发的次生现象：根因的信号异常时，后者不再作为单独的原因。 */
  private Set<LiveCause> consequences(Set<String> abnormal) {
    return switch (this) {
      // 剩下的实例要接下全部流量，会忙不过来；数据库、下游和内存的问题则另有原因。
      case INSTANCE_DOWN -> Set.of(POOL_EXHAUSTION, CPU_SATURATION, APPLICATION_ERROR);
      case DATABASE_UNREACHABLE -> Set.of(SLOW_DATABASE, POOL_EXHAUSTION, APPLICATION_ERROR);
      // 连接被长时间占用，必然导致排队。
      case SLOW_DATABASE -> Set.of(POOL_EXHAUSTION, APPLICATION_ERROR);
      // 频繁 GC 会占满 CPU。
      case JVM_MEMORY_PRESSURE -> Set.of(CPU_SATURATION, APPLICATION_ERROR);
      case POOL_EXHAUSTION, CPU_SATURATION -> Set.of(APPLICATION_ERROR);
      // 下游只是变慢、没有失败时，不会让本服务报错；同时出现的 5xx 另有原因。
      case DOWNSTREAM_FAILURE -> abnormal.contains("downstream_error_ratio") ? Set.of(APPLICATION_ERROR) : Set.of();
      default -> Set.of();
    };
  }

  /**
   * 用来判断原因的异常信号：越界的信号，以及没有越界、但明显升高并且能解释越界现象的信号。
   *
   * <p>各信号的阈值不同，根因还没有越界，它引起的现象可能已经越界：慢查询刚开始时，平均占用时间不到 200 毫秒，连接池已经在排队；
   * 下游只有 3% 的请求失败，没有达到 5%，本服务的 5xx 已经超过 1%。只看越界的信号，会误判成连接池或应用自身的问题。
   *
   * @param snapshot {@link SignalReader.Snapshot} 的 JSON
   */
  public static Set<String> abnormal(JsonNode snapshot) {
    var result = new TreeSet<String>();
    snapshot.path("breaches").forEach(s -> result.add(s.asText()));
    var rising = new HashSet<String>();
    snapshot.path("rising").forEach(s -> rising.add(s.asText()));
    var values = new HashMap<String, Double>();
    snapshot.path("signals").forEach(s -> values.put(s.path("id").asText(), s.path("value").asDouble()));
    if (rising.contains("connection_hold_ms") && !Collections.disjoint(result, POOL_EXHAUSTION.signals)) result.add("connection_hold_ms");
    // 下游失败的比例远小于 5xx 时，大部分 5xx 另有原因。
    if (rising.contains("downstream_error_ratio") && result.contains("error_ratio") &&
      values.getOrDefault("downstream_error_ratio", 0.0) * 2 >= values.getOrDefault("error_ratio", 0.0)) result.add("downstream_error_ratio");
    return result;
  }

  /** 异常信号对应的根因，已去掉次生现象；多于一个说明无法归为单一原因。 */
  public static List<LiveCause> matching(Set<String> abnormal) {
    var matched = Arrays.stream(values()).filter(c -> !Collections.disjoint(c.signals, abnormal)).toList();
    return matched.stream().filter(c -> matched.stream().noneMatch(other -> other.consequences(abnormal).contains(c))).toList();
  }

  public static Optional<LiveCause> parse(String value) {
    return Arrays.stream(values())
      .filter(c -> c.name().equals(value))
      .findFirst();
  }
}
