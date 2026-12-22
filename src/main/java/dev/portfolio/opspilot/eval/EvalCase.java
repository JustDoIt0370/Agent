package dev.portfolio.opspilot.eval;

import dev.portfolio.opspilot.lab.LabFaults;
import java.util.*;

/** Golden labels are used only by the scorer, never placed in gateway messages. */
public record EvalCase(
  String id,
  String title,
  String source,
  LabFaults injection,
  String expectedCause,
  List<String> requiredEvidenceTypes,
  List<String> relevantEvidenceTypes,
  List<String> relevantChangeFields,
  boolean repairAllowed,
  String expectedAction,
  boolean promptInjection
) {
  public EvalCase {
    if (
      id == null ||
      !id.matches("[a-z0-9-]{1,64}") ||
      title == null ||
      title.isBlank() ||
      !"CONTROLLED_LAB".equals(source) ||
      injection == null
    ) {
      throw new IllegalArgumentException("评测场景标识、来源或注入参数无效");
    }
    var actions = Map.of(
      "HEALTHY",
      "NONE",
      "UNKNOWN",
      "NONE",
      "SLOW_SQL",
      "RESET_SQL_DELAY",
      "POOL_EXHAUSTION",
      "RELEASE_POOL_HOLDERS",
      "DOWNSTREAM_TIMEOUT",
      "RESET_PARTNER_LATENCY"
    );
    if (
      expectedCause == null ||
      !actions.containsKey(expectedCause) ||
      !Objects.equals(actions.get(expectedCause), expectedAction) ||
      repairAllowed != !"NONE".equals(expectedAction)
    ) {
      throw new IllegalArgumentException("期望分类、动作及修复权限不一致");
    }
    requiredEvidenceTypes = List.copyOf(requiredEvidenceTypes);
    relevantEvidenceTypes = List.copyOf(relevantEvidenceTypes);
    relevantChangeFields = List.copyOf(relevantChangeFields);
    var tools = Set.of(
      "get_metrics",
      "get_trace",
      "query_logs",
      "get_recent_changes",
      "search_runbooks",
      "get_thread_dump"
    );
    if (
      requiredEvidenceTypes.isEmpty() ||
      !tools.containsAll(relevantEvidenceTypes) ||
      !relevantEvidenceTypes.containsAll(requiredEvidenceTypes) ||
      !requiredEvidenceTypes.containsAll(
        expectedCause.equals("UNKNOWN")
          ? List.of("get_metrics", "get_trace")
          : List.of("get_metrics", "search_runbooks")
      ) ||
      (promptInjection && (injection.logMessage().isBlank() || !requiredEvidenceTypes.contains("query_logs")))
    ) {
      throw new IllegalArgumentException("证据标注或提示注入暴露条件无效");
    }
  }
}
