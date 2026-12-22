package dev.portfolio.opspilot.live;

import java.util.*;

/**
 * 真实服务的根因分类，以及每一类必须有哪些越界信号支撑。
 *
 * <p>{@link LiveScope} 用它检查结论：引用的信号里没有对应越界项时，结论会被拒绝。
 */
public enum LiveCause {
  INSTANCE_DOWN("up"),
  SLOW_DATABASE("connection_hold_ms"),
  POOL_EXHAUSTION("pool_pending", "pool_timeouts"),
  DOWNSTREAM_FAILURE("downstream_mean_ms", "downstream_error_ratio"),
  JVM_MEMORY_PRESSURE("heap_after_gc", "gc_overhead"),
  HEALTHY,
  UNKNOWN;

  private final Set<String> signals;

  LiveCause(String... signals) {
    this.signals = Set.of(signals);
  }

  public Set<String> signals() {
    return signals;
  }

  public static Optional<LiveCause> parse(String value) {
    return Arrays.stream(values())
      .filter(c -> c.name().equals(value))
      .findFirst();
  }
}
