package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import dev.portfolio.opspilot.agent.Investigation;
import java.time.Instant;
import java.util.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class LiveUsageTest {

  private static Investigation.Step step(String kind, String code) {
    var audit = new Investigation.Audit(1, "", "{}", null, null, false, null, null, code, 0, false);
    return new Investigation.Step(1, kind, "", "get_service_signals", Instant.now(), 1, "", "", audit);
  }

  private static Investigation run(String target, String status, String error, Integer tokens, long duration, Investigation.Step... steps) {
    return new Investigation(
      UUID.randomUUID().toString(), target, Instant.now(), "MODEL", "", status, List.of(steps), List.of(), null, error, tokens, tokens, duration
    );
  }

  @Test
  void separatesModelFailuresFromAnswersTheRulesSupplied() {
    var store = LiveFixture.store();
    var usage = new LiveUsage(store);
    assertThat(usage.recent()).isEmpty();
    var runs = List.of(
      run("live:shop", "COMPLETED", null, 100, 1000, step("MODEL", ""), step("TOOL", ""), step("CACHE_HIT", ""), step("DIAGNOSIS", "")),
      // 结论被退回一次后改对了，仍然算自己完成。
      run("live:shop", "COMPLETED", null, 300, 3000, step("TOOL", ""), step("REJECTED", "INVALID_DIAGNOSIS"), step("DIAGNOSIS", "")),
      run("live:pay", "COMPLETED", "模型没有完成诊断：超时。以下结论由规则给出。", null, 60000, step("REJECTED", "INVALID_ARGUMENTS")),
      run("live:pay", "FAILED", "读取失败", 0, 10, step("REJECTED", "TOOL_ERROR")),
      // 还没有结束的和故障实验室的不算。
      run("live:pay", "RUNNING", null, 0, 0),
      run("window-1", "COMPLETED", null, 999, 999999)
    );
    for (var run : runs) store.save("run", run.id(), run);
    var result = usage.recent();
    assertThat(result).containsExactly(new LiveUsage.Usage("MODEL", 4, 2, 1, 1, 1000, 60000, 267L, 5, 2, 1));
    assertThat(usage.recent()).isSameAs(result);
  }

  @Test
  void percentileUsesTheNearestRank() {
    var hundred = LongStream.rangeClosed(1, 100).boxed().toList();
    assertThat(LiveUsage.percentile(hundred, 0.5)).isEqualTo(50);
    assertThat(LiveUsage.percentile(hundred, 0.95)).isEqualTo(95);
    assertThat(LiveUsage.percentile(List.of(7L), 0.95)).isEqualTo(7);
  }
}
