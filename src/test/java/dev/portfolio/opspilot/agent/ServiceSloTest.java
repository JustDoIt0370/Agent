package dev.portfolio.opspilot.agent;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ServiceSloTest {

  private final ObjectMapper json = new ObjectMapper();

  @Test
  void baselineBoundariesRemainExactlyAsBeforeExtraction() {
    assertThat(classify("OK", 119.9, 99.9, 219.9, 0)).isEqualTo("HEALTHY");
    assertThat(classify("OK", 120, 0, 0, 0)).isEqualTo("SLOW_SQL");
    assertThat(classify("OK", 0, 100, 0, 0)).isEqualTo("UNKNOWN");
    assertThat(classify("OK", 0, 0, 220, 0)).isEqualTo("UNKNOWN");
    assertThat(classify("OK", 0, 0, 0, 1)).isEqualTo("UNKNOWN");
    assertThat(classify("POOL_ACQUIRE_TIMEOUT", 0, 499.9, 0, 1)).isEqualTo("UNKNOWN");
    assertThat(classify("POOL_ACQUIRE_TIMEOUT", 0, 500, 0, 1)).isEqualTo("POOL_EXHAUSTION");
    assertThat(classify("DOWNSTREAM_TIMEOUT", 0, 0, 249.9, 1)).isEqualTo("UNKNOWN");
    assertThat(classify("DOWNSTREAM_TIMEOUT", 0, 0, 250, 1)).isEqualTo("DOWNSTREAM_TIMEOUT");
    assertThat(classify("OK", 0, 500, 250, 1)).isEqualTo("UNKNOWN");
    assertThat(classify("DOWNSTREAM_TIMEOUT", 180, 0, 300, 1)).isEqualTo("DOWNSTREAM_TIMEOUT");
  }

  @Test
  void metricsExposeTheSameSloToMockModelWithoutChangingRawMeasurements() {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      script.set(1, (m, e) -> {
        var metrics = e.getFirst().data();
        assertThat(metrics.path("samples").asInt()).isEqualTo(6);
        var slo = metrics.path("serviceSlo");
        assertThat(slo.at("/SLOW_SQL/meanSqlMsGte").asInt()).isEqualTo(120);
        assertThat(slo.at("/POOL_EXHAUSTION/meanPoolWaitMsGte").asInt()).isEqualTo(500);
        assertThat(slo.at("/DOWNSTREAM_TIMEOUT/meanDownstreamMsGte").asInt()).isEqualTo(250);
        assertThat(slo.at("/HEALTHY/meanPoolWaitMsLt").asInt()).isEqualTo(100);
        assertThat(slo.at("/HEALTHY/meanDownstreamMsLt").asInt()).isEqualTo(220);
        assertThat(m.getLast().toString()).contains("serviceSlo", "baseline-slo-v1");
        assertThat(m.getFirst().getText()).contains("多个独立异常", "UNKNOWN", "动作 NONE", "次生排队");
        return LoopFixture.call("get_trace", "{\"traceId\":\"trace\"}");
      });
      script.add((m, e) -> f.finish(e));
      assertThat(f.run(script).status()).isEqualTo("COMPLETED");
    }
  }

  private String classify(String outcome, double sql, double pool, double downstream, int errors) {
    return BaselineGateway.classify(
      json.valueToTree(
        Map.of("meanSqlMs", sql, "meanPoolWaitMs", pool, "meanDownstreamMs", downstream, "errors", errors)
      ),
      json.valueToTree(Map.of("outcome", outcome))
    );
  }
}
