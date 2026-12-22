package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.agent.*;
import java.time.Instant;
import java.util.*;
import org.springframework.ai.chat.messages.AssistantMessage;

final class EvalFixtures {

  static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

  private EvalFixtures() {}

  static EvalCase scenario(String id) throws Exception {
    return CaseCatalog.load(JSON)
      .cases()
      .stream()
      .filter(c -> c.id().equals(id))
      .findFirst()
      .orElseThrow();
  }

  static Investigation healthy(List<String> citations) {
    var evidence = List.of(
      evidence("EV-1", "get_metrics", Map.of("windowId", "window", "samples", 6, "traceIds", List.of("trace"))),
      evidence("EV-2", "get_trace", Map.of("id", "trace", "outcome", "OK")),
      evidence("EV-3", "search_runbooks", List.of(Map.of("id", "RB-HEALTH-001", "causeCode", "HEALTHY"))),
      evidence("EV-4", "get_recent_changes", List.of(Map.of("field", "ui.banner")))
    );
    return new Investigation(
      "id",
      "window",
      Instant.now(),
      "BASELINE",
      "test",
      "COMPLETED",
      List.of(),
      evidence,
      new Investigation.Diagnosis("HEALTHY", "fixture", .9, citations, "RB-HEALTH-001", "NONE"),
      null,
      0,
      0,
      10
    );
  }

  static Investigation.Evidence evidence(String id, String tool, Object data) {
    return new Investigation.Evidence(id, tool, Instant.now(), JSON.valueToTree(data));
  }

  static ModelGateway.Turn call(String name, Object args) {
    return new ModelGateway.Turn(
      AssistantMessage.builder()
        .content("scripted fixture")
        .toolCalls(
          List.of(
            new AssistantMessage.ToolCall(
              "mock-" + UUID.randomUUID(),
              "function",
              name,
              JSON.valueToTree(args).toString()
            )
          )
        )
        .build(),
      10,
      5
    );
  }

  static List<MockGateway.Step> healthyScript() {
    return List.of(
      (m, e) -> call("get_metrics", Map.of()),
      (m, e) -> call("get_trace", Map.of("traceId", e.getFirst().data().path("traceIds").get(0).asText())),
      (m, e) -> call("search_runbooks", Map.of("query", "HEALTHY")),
      (m, e) ->
        call(
          "finish_diagnosis",
          Map.of(
            "causeCode",
            "HEALTHY",
            "summary",
            "scripted healthy diagnosis",
            "confidence",
            .9,
            "evidenceIds",
            e.stream().map(Investigation.Evidence::id).toList(),
            "runbookId",
            "RB-HEALTH-001",
            "actionKey",
            "NONE"
          )
        )
    );
  }
}
