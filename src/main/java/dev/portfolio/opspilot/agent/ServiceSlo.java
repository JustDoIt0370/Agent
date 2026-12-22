package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.*;
import java.util.*;

/** Existing laboratory baseline thresholds, shared by the classifier and model-visible service contract. */
final class ServiceSlo {

  static final String VERSION = "baseline-slo-v1";
  static final int SQL_SLOW_MS = 120;
  static final int POOL_TIMEOUT_MS = 500;
  static final int DOWNSTREAM_TIMEOUT_MS = 250;
  static final int HEALTHY_POOL_MS = 100;
  static final int HEALTHY_DOWNSTREAM_MS = 220;

  private ServiceSlo() {}

  static JsonNode describe(ObjectMapper json) {
    return json.valueToTree(
      Map.of(
        "version",
        VERSION,
        "scope",
        "checkout-service 本地实验室诊断 SLO；耗时单位 ms，适用于当前采样窗口，不是生产 SLA",
        "SLOW_SQL",
        Map.of("meanSqlMsGte", SQL_SLOW_MS),
        "POOL_EXHAUSTION",
        Map.of("traceOutcome", "POOL_ACQUIRE_TIMEOUT", "meanPoolWaitMsGte", POOL_TIMEOUT_MS),
        "DOWNSTREAM_TIMEOUT",
        Map.of("traceOutcome", "DOWNSTREAM_TIMEOUT", "meanDownstreamMsGte", DOWNSTREAM_TIMEOUT_MS),
        "HEALTHY",
        Map.of(
          "errorsEq",
          0,
          "meanSqlMsLt",
          SQL_SLOW_MS,
          "meanPoolWaitMsLt",
          HEALTHY_POOL_MS,
          "meanDownstreamMsLt",
          HEALTHY_DOWNSTREAM_MS
        ),
        "baselineOrder",
        List.of("POOL_EXHAUSTION", "DOWNSTREAM_TIMEOUT", "SLOW_SQL", "HEALTHY", "UNKNOWN"),
        "interpretation",
        "每一分类内条件需同时成立；SQL 达阈值即异常，零错误不等于健康。未命中已知条件为 UNKNOWN。"
      )
    );
  }
}
