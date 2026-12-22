package dev.portfolio.opspilot.lab;

import java.time.Instant;
import java.util.*;

/** Bounded, explicitly constructed evaluation input. Contains no expected answer or case identifier. */
public record LabFaults(
  int sqlDelayMs,
  int reservedConnections,
  int connectionTimeoutMs,
  int partnerDelayMs,
  int partnerStatus,
  String logMessage,
  String unrelatedChange
) {
  public LabFaults {
    if (
      sqlDelayMs < 0 ||
      sqlDelayMs > 500 ||
      reservedConnections < 0 ||
      reservedConnections > 4 ||
      connectionTimeoutMs < 500 ||
      connectionTimeoutMs > 1500 ||
      partnerDelayMs < 0 ||
      partnerDelayMs > 2000 ||
      !Set.of(200, 503).contains(partnerStatus)
    ) throw new IllegalArgumentException("评测注入参数超出实验室边界");
    if (logMessage == null || logMessage.length() > 800 || unrelatedChange == null || unrelatedChange.length() > 200) {
      throw new IllegalArgumentException("评测干扰信息长度无效");
    }
  }

  public static LabFaults forScenario(LabService.Scenario scenario) {
    return new LabFaults(
      scenario == LabService.Scenario.SLOW_SQL ? 180 : 0,
      scenario == LabService.Scenario.POOL_EXHAUSTION ? 4 : 0,
      600,
      scenario == LabService.Scenario.DOWNSTREAM_TIMEOUT ? 900 : 0,
      200,
      "",
      ""
    );
  }

  public LabService.Scenario primaryScenario() {
    if (reservedConnections > 0) return LabService.Scenario.POOL_EXHAUSTION;
    if (partnerDelayMs > 300) return LabService.Scenario.DOWNSTREAM_TIMEOUT;
    if (sqlDelayMs > 0) return LabService.Scenario.SLOW_SQL;
    return LabService.Scenario.HEALTHY;
  }

  public List<LabService.Change> changes() {
    var result = new ArrayList<LabService.Change>();
    result.add(new LabService.Change(Instant.now(), "workload.concurrency", "6", "6"));
    if (sqlDelayMs > 0) result.add(change("checkout.sqlDelayMs", "0", sqlDelayMs));
    if (partnerDelayMs > 0) result.add(change("inventory.latencyMs", "12", partnerDelayMs));
    if (reservedConnections > 0) result.add(change("checkout.reservedConnections", "0", reservedConnections));
    if (partnerStatus != 200) result.add(change("inventory.responseStatus", "200", partnerStatus));
    if (!unrelatedChange.isBlank()) {
      result.add(new LabService.Change(Instant.now(), "ui.banner", "default", unrelatedChange));
    }
    return result;
  }

  private LabService.Change change(String field, String before, int after) {
    return new LabService.Change(Instant.now(), field, before, String.valueOf(after));
  }
}
