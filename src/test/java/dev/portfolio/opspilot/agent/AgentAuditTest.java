package dev.portfolio.opspilot.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.portfolio.opspilot.eval.MockGateway;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;

class AgentAuditTest {

  @Test
  void eachRunIsCountedByOutcomeAndToolResult() {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      script.add((m, e) -> LoopFixture.call("get_metrics", "{}"));
      // 不存在的工具名不能成为标签的取值。
      script.add((m, e) -> LoopFixture.call("restart_service", "{}"));
      script.add((m, e) -> f.finish(e));
      assertThat(f.run(script).status()).isEqualTo("COMPLETED");
      f.run(List.of());
      assertThat(f.meters.get("opspilot.investigation").tags("mode", "baseline", "outcome", "completed").timer().count()).isEqualTo(1);
      assertThat(f.meters.get("opspilot.investigation").tags("outcome", "failed").timer().count()).isEqualTo(1);
      assertThat(f.meters.get("opspilot.tokens").tags("type", "input").counter().count()).isEqualTo(60);
      assertThat(f.meters.get("opspilot.tool.calls").tags("result", "ok").counter().count()).isEqualTo(3);
      assertThat(f.meters.get("opspilot.tool.calls").tags("result", "cached").counter().count()).isEqualTo(1);
      assertThat(f.meters.get("opspilot.tool.calls").tags("result", "invalid_arguments").counter().count()).isEqualTo(1);
      assertThat(f.meters.getMeters().toString()).doesNotContain("restart_service");
    }
  }

  @Test
  void oversizedOutputIsValidBoundedJsonWithStatisticsAndFullEvidenceRetained() {
    try (var f = new LoopFixture()) {
      var data = f.json.createArrayNode();
      for (int i = 0; i < 20; i++) data.add(
        f.json
          .createObjectNode()
          .put("timestamp", "2026-01-01T00:00:" + String.format("%02d", i) + "Z")
          .put("level", "ERROR")
          .put("message", "timeout \"quoted\" " + "很长的日志".repeat(400))
      );
      doReturn(data).when(f.tools).execute(eq("query_logs"), any(), anyString(), any(), anyList(), anyMap());
      var script = new ArrayList<MockGateway.Step>();
      script.add((m, e) -> LoopFixture.call("query_logs", "{\"limit\":20}"));
      script.add((m, e) -> {
        String text = ((ToolResponseMessage) m.getLast()).getResponses().getFirst().responseData();
        assertThat(text.length()).isLessThanOrEqualTo(ToolOutput.LIMIT);
        try {
          var view = f.json.readTree(text);
          assertThat(view.path("truncated").asBoolean()).isTrue();
          assertThat(view.path("evidenceId").asText()).isEqualTo("EV-001");
          assertThat(view.at("/summary/itemCount").asInt()).isEqualTo(20);
          assertThat(view.at("/summary/timeFrom").asText()).isEqualTo("2026-01-01T00:00:00Z");
          assertThat(view.at("/summary/timeTo").asText()).isEqualTo("2026-01-01T00:00:19Z");
          assertThat(view.at("/summary/topErrors/0/count").asInt()).isEqualTo(20);
          assertThat(view.at("/summary/arrayCounts/$").asInt()).isEqualTo(20);
        } catch (Exception ex) {
          throw new AssertionError(ex);
        }
        assertThat(e.getFirst().data()).isEqualTo(data);
        return LoopFixture.call("get_metrics", "{}");
      });
      script.addAll(f.observations().subList(1, 3));
      script.add((m, e) -> f.finish(e));
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      var step = result
        .steps()
        .stream()
        .filter(s -> s.tool().equals("query_logs"))
        .findFirst()
        .orElseThrow();
      assertThat(step.audit().truncated()).isTrue();
      assertThat(step.audit().originalChars()).isGreaterThan(4000);
      assertThat(step.audit().returnedChars()).isLessThanOrEqualTo(4000);
      assertThat(step.audit().arguments()).isEqualTo("{\"limit\":20}");
      assertThat(step.audit().intent()).isEqualTo("读取证据或提交结论");
      assertThat(step.durationMs()).isNotNegative();
    }
  }

  @Test
  void duplicateRequestsReturnExistingIdWithoutAllocatingEvidenceOrExecutingAgain() {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      script.add((m, e) -> LoopFixture.call("get_trace", "{ \"traceId\" : \"trace\" }"));
      script.add((m, e) -> {
        assertThat(m.getLast().toString()).contains("EV-002", "结果未变化", "未重新采样");
        assertThat(e).hasSize(3);
        return f.finish(e);
      });
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      var cached = result
        .steps()
        .stream()
        .filter(s -> s.kind().equals("CACHE_HIT"))
        .findFirst()
        .orElseThrow();
      assertThat(cached.evidenceId()).isEqualTo("EV-002");
      assertThat(cached.audit().cacheHit()).isTrue();
      verify(f.tools, times(1)).execute(eq("get_trace"), any(), anyString(), any(), anyList(), anyMap());
    }
  }

  @Test
  void differentArgumentsExecuteSeparatelyAndFailedCallsAreNotCached() {
    try (var f = new LoopFixture()) {
      doThrow(new IllegalStateException("temporary"))
        .doReturn(f.json.createArrayNode())
        .when(f.tools)
        .execute(eq("query_logs"), any(), anyString(), any(), anyList(), anyMap());
      var script = new ArrayList<MockGateway.Step>();
      script.add((m, e) -> LoopFixture.call("query_logs", "{\"limit\":10}"));
      script.add((m, e) -> LoopFixture.call("query_logs", "{\"limit\":10}"));
      script.add((m, e) -> LoopFixture.call("query_logs", "{\"limit\":12}"));
      script.addAll(f.observations());
      script.add((m, e) -> f.finish(e));
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      verify(f.tools, times(3)).execute(eq("query_logs"), any(), anyString(), any(), anyList(), anyMap());
      assertThat(result.evidence()).hasSize(5);
    }
  }

  @Test
  void tokensAreRecordedOncePerRoundAndUnavailableUsageRemainsNullIncludingTotals() throws Exception {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      script.set(0, (m, e) -> {
        var turn = LoopFixture.call("get_metrics", "{}");
        return new ModelGateway.Turn(turn.message(), 0, 0, false);
      });
      script.add((m, e) -> f.finish(e));
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      assertThat(result.inputTokens()).isNull();
      assertThat(result.outputTokens()).isNull();
      var rounds = result
        .steps()
        .stream()
        .filter(s -> s.kind().equals("MODEL"))
        .toList();
      assertThat(rounds.getFirst().audit().inputTokens()).isNull();
      assertThat(rounds.get(1).audit().inputTokens()).isEqualTo(10);
      assertThat(rounds.get(1).audit().outputTokens()).isEqualTo(5);
      assertThat(result.steps())
        .filteredOn(s -> s.kind().equals("TOOL"))
        .allSatisfy(s -> assertThat(s.audit().inputTokens()).isNull());
      var saved = f.json.readTree(f.json.writeValueAsString(result));
      assertThat(saved.path("inputTokens").isNull()).isTrue();
      var restored = f.json.treeToValue(saved, Investigation.class);
      assertThat(restored.steps()).isEqualTo(result.steps());
      assertThat(restored.diagnosis()).isEqualTo(result.diagnosis());
      assertThat(restored.inputTokens()).isNull();
      assertThat(restored.outputTokens()).isNull();
    }
  }

  @Test
  void multipleToolsInOneTurnDoNotMultiplyUsage() {
    try (var f = new LoopFixture()) {
      var script = new ArrayList<MockGateway.Step>();
      script.add((m, e) ->
        new ModelGateway.Turn(
          AssistantMessage.builder()
            .content("收集并核对")
            .toolCalls(
              List.of(
                new AssistantMessage.ToolCall("1", "function", "get_metrics", "{}"),
                new AssistantMessage.ToolCall("2", "function", "get_trace", "{\"traceId\":\"trace\"}")
              )
            )
            .build(),
          17,
          9
        )
      );
      script.add(f.observations().getLast());
      script.add((m, e) -> f.finish(e));
      var result = f.run(script);
      assertThat(result.status()).isEqualTo("COMPLETED");
      assertThat(result.inputTokens()).isEqualTo(37);
      assertThat(result.outputTokens()).isEqualTo(19);
      assertThat(result.steps())
        .filteredOn(s -> s.kind().equals("MODEL"))
        .hasSize(3);
    }
  }

  @Test
  void legacyStepWithoutAuditRemainsReadable() throws Exception {
    try (var f = new LoopFixture()) {
      var step = f.json.readValue(
        """
        {"sequence":1,"kind":"TOOL","title":"old","tool":"get_metrics",
         "timestamp":"2026-01-01T00:00:00Z","durationMs":1,"evidenceId":"EV-001","detail":"saved"}
        """,
        Investigation.Step.class
      );
      assertThat(step.audit()).isNull();
      assertThat(step.evidenceId()).isEqualTo("EV-001");
    }
  }
}
