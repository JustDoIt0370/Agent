package dev.portfolio.opspilot.live;

import static dev.portfolio.opspilot.live.LiveCause.*;
import static org.assertj.core.api.Assertions.*;

import java.util.Set;
import org.junit.jupiter.api.Test;

class LiveRulesTest {

  @Test
  void separatesRootCauseFromSecondaryQueueing() {
    assertThat(classify("pool_pending", "pool_timeouts")).isEqualTo(POOL_EXHAUSTION);
    assertThat(classify("pool_pending", "connection_hold_ms", "error_ratio")).isEqualTo(SLOW_DATABASE);
    assertThat(classify("downstream_error_ratio", "error_ratio")).isEqualTo(DOWNSTREAM_FAILURE);
    assertThat(classify("heap_after_gc")).isEqualTo(JVM_MEMORY_PRESSURE);
  }

  @Test
  void unreachableInstanceTakesPriority() {
    assertThat(classify("up", "error_ratio", "downstream_mean_ms")).isEqualTo(INSTANCE_DOWN);
  }

  @Test
  void refusesToGuessIndependentOrUnexplainedAnomalies() {
    assertThat(classify("connection_hold_ms", "downstream_error_ratio")).isEqualTo(UNKNOWN);
    assertThat(classify("error_ratio")).isEqualTo(UNKNOWN);
  }

  @Test
  void missingCoreSignalsAreNotHealthy() {
    assertThat(LiveRules.classify(Set.of(), Set.of("pool_pending"))).isEqualTo(HEALTHY);
    assertThat(LiveRules.classify(Set.of(), Set.of("error_ratio"))).isEqualTo(UNKNOWN);
  }

  private static LiveCause classify(String... breaches) {
    return LiveRules.classify(Set.of(breaches), Set.of());
  }
}
