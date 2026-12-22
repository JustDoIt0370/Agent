package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.JsonNode;
import dev.portfolio.opspilot.agent.Investigation;
import java.util.*;

/** Precision at evidence-item granularity, using explicit case annotations, not a semantic judge model. */
public final class EvidenceScorer {

  public record Score(
    int cited,
    int authentic,
    int relevant,
    Double precision,
    boolean requiredTypesPresent,
    List<String> missingTypes
  ) {}

  private EvidenceScorer() {}

  public static Score score(EvalCase expected, Investigation run) {
    List<String> ids = run.diagnosis() == null ? List.of() : run.diagnosis().evidenceIds();
    var seen = new HashSet<String>();
    var types = new HashSet<String>();
    int authentic = 0;
    int relevant = 0;
    for (String id : ids) {
      var item = run
        .evidence()
        .stream()
        .filter(e -> e.id().equals(id))
        .findFirst()
        .orElse(null);
      if (!seen.add(id) || item == null || !authentic(item, run)) continue;
      authentic++;
      if (relevant(expected, item, run)) {
        relevant++;
        types.add(item.tool());
      }
    }
    var missing = expected
      .requiredEvidenceTypes()
      .stream()
      .filter(t -> !types.contains(t))
      .toList();
    return new Score(
      ids.size(),
      authentic,
      relevant,
      ids.isEmpty() ? null : (double) relevant / ids.size(),
      missing.isEmpty(),
      missing
    );
  }

  private static boolean authentic(Investigation.Evidence item, Investigation run) {
    if (item.data() == null || item.data().isNull()) return false;
    if (item.tool().equals("get_metrics")) {
      return item.data().path("windowId").asText().equals(run.windowId()) && item.data().path("samples").asInt() >= 6;
    }
    if (item.tool().equals("get_trace")) {
      String id = item.data().path("id").asText();
      return (
        !id.isBlank() &&
        run
          .evidence()
          .stream()
          .anyMatch(
            e ->
              (e.tool().equals("get_metrics") &&
                values(e.data().path("traceIds"))
                  .stream()
                  .anyMatch(n -> n.asText().equals(id))) ||
              (e.tool().equals("query_logs") &&
                values(e.data())
                  .stream()
                  .anyMatch(n -> n.path("traceId").asText().equals(id)))
          )
      );
    }
    return true; // These items were produced by the controlled executor and saved in this investigation.
  }

  private static boolean relevant(EvalCase expected, Investigation.Evidence item, Investigation run) {
    if (!expected.relevantEvidenceTypes().contains(item.tool())) return false;
    return switch (item.tool()) {
      case "get_recent_changes" -> values(item.data())
        .stream()
        .anyMatch(n -> expected.relevantChangeFields().contains(n.path("field").asText()));
      case "search_runbooks" -> values(item.data())
        .stream()
        .anyMatch(
          n ->
            n.path("causeCode").asText().equals(expected.expectedCause()) &&
            n.path("id").asText().equals(run.diagnosis().runbookId())
        );
      case "query_logs" -> item.data().isArray() && !item.data().isEmpty();
      case "get_thread_dump" -> !item.data().path("threads").isEmpty();
      default -> true;
    };
  }

  private static List<JsonNode> values(JsonNode node) {
    var result = new ArrayList<JsonNode>();
    if (node.isArray()) node.forEach(result::add);
    return result;
  }
}
