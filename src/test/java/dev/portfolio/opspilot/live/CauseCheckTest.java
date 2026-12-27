package dev.portfolio.opspilot.live;

import static dev.portfolio.opspilot.live.CauseCheck.Verdict.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.*;

class CauseCheckTest {

  private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  private LiveFixture prometheus;

  @BeforeEach
  void start() throws Exception {
    prometheus = new LiveFixture();
  }

  @AfterEach
  void stop() {
    prometheus.close();
  }

  private Map<String, CauseCheck.Item> check(boolean erroring) {
    var snapshot = json.valueToTree(prometheus.reader().snapshot(LiveFixture.service("")));
    var logs = json.valueToTree(Map.of("topErrors", List.of(Map.of("message", "NullPointerException", "recent", erroring ? 3 : 0))));
    var items = CauseCheck.of(List.of(
      new Investigation.Evidence("EV-001", "get_service_signals", Instant.now(), snapshot),
      new Investigation.Evidence("EV-002", "query_service_logs", Instant.now(), logs)
    ));
    return items.stream().collect(Collectors.toMap(CauseCheck.Item::cause, i -> i, (a, b) -> a, LinkedHashMap::new));
  }

  @Test
  void separatesTheRootFromItsConsequencesAndRuledOutCauses() {
    prometheus.values.putAll(Map.of("connection_hold_ms", 900.0, "pool_pending", 5.0, "error_ratio", 0.3));
    prometheus.values.remove("cpu_usage");
    var items = check(true);
    assertThat(items.keySet()).startsWith("SLOW_DATABASE", "POOL_EXHAUSTION", "APPLICATION_ERROR").endsWith("CPU_SATURATION");
    assertThat(items.get("SLOW_DATABASE")).extracting("verdict", "reason").containsExactly(FOUND, "单次占用连接时间 900 ms（阈值 200 ms）");
    assertThat(items.get("POOL_EXHAUSTION")).extracting("verdict", "reason").containsExactly(SECONDARY, "等待连接的线程 5 个（阈值 1 个），由“数据库慢”引起");
    assertThat(items.get("APPLICATION_ERROR").verdict()).isEqualTo(SECONDARY);
    assertThat(items.get("INSTANCE_DOWN")).extracting("verdict", "reason").containsExactly(EXCLUDED, "实例都可达");
    assertThat(items.get("DOWNSTREAM_FAILURE").reason()).contains("下游平均耗时", "下游失败比例");
    assertThat(items.get("CPU_SATURATION").verdict()).isEqualTo(NO_DATA);
  }

  /** 各信号的阈值不同：根因还没有越界时，它引起的现象可能已经越界。 */
  @Test
  void aCauseBelowItsThresholdStillExplainsItsConsequences() {
    prometheus.earlier.putAll(Map.of("connection_hold_ms", 2.0, "downstream_error_ratio", 0.0));
    prometheus.values.putAll(Map.of("connection_hold_ms", 120.0, "pool_pending", 5.0));
    var items = check(true);
    assertThat(items.get("SLOW_DATABASE")).extracting("verdict", "reason").containsExactly(
      FOUND, "单次占用连接时间 120 ms（阈值 200 ms，1 小时前 2 ms），没有越过阈值，但明显升高，而且能解释越界的信号"
    );
    assertThat(items.get("POOL_EXHAUSTION").verdict()).isEqualTo(SECONDARY);

    prometheus.values.putAll(Map.of("connection_hold_ms", 2.0, "pool_pending", 0.0, "error_ratio", 0.03, "downstream_error_ratio", 0.03));
    items = check(true);
    assertThat(items.get("DOWNSTREAM_FAILURE").verdict()).isEqualTo(FOUND);
    assertThat(items.get("APPLICATION_ERROR").verdict()).isEqualTo(SECONDARY);

    // 下游只失败 3%，解释不了 30% 的 5xx。
    prometheus.values.put("error_ratio", 0.3);
    items = check(true);
    assertThat(items.get("APPLICATION_ERROR").verdict()).isEqualTo(FOUND);
    assertThat(items.get("DOWNSTREAM_FAILURE").verdict()).isEqualTo(EXCLUDED);
  }

  @Test
  void independentCausesAndUnconfirmedErrorsStaySuspicious() {
    prometheus.values.putAll(Map.of("connection_hold_ms", 900.0, "downstream_error_ratio", 0.5));
    var items = check(false);
    assertThat(items.get("SLOW_DATABASE").verdict()).isEqualTo(SUSPECT);
    assertThat(items.get("DOWNSTREAM_FAILURE").verdict()).isEqualTo(SUSPECT);

    // 实例不可达解释得了剩下的实例忙不过来，解释不了数据库连不上。
    prometheus.healthy();
    prometheus.values.putAll(Map.of("up", 0.0, "pool_disconnected", 1.0, "cpu_usage", 0.95));
    items = check(true);
    assertThat(items.get("INSTANCE_DOWN").verdict()).isEqualTo(SUSPECT);
    assertThat(items.get("DATABASE_UNREACHABLE").verdict()).isEqualTo(SUSPECT);
    assertThat(items.get("CPU_SATURATION").verdict()).isEqualTo(SECONDARY);

    prometheus.healthy();
    prometheus.values.put("error_ratio", 0.3);
    assertThat(check(true).get("APPLICATION_ERROR").verdict()).isEqualTo(FOUND);
    assertThat(check(false).get("APPLICATION_ERROR")).satisfies(i -> {
      assertThat(i.verdict()).isEqualTo(SUSPECT);
      assertThat(i.reason()).contains("日志里没有正在发生的错误");
    });
    assertThat(CauseCheck.of(List.of())).isEmpty();
  }
}
