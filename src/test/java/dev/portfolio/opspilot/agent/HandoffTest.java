package dev.portfolio.opspilot.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.portfolio.opspilot.eval.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class HandoffTest {

  @ParameterizedTest
  @CsvSource({
    "06-mixed-timeout,DOWNSTREAM_TIMEOUT,RB-HTTP-001",
    "07-mixed-status,SLOW_SQL,RB-SQL-001",
    "12-unknown-status,DOWNSTREAM_TIMEOUT,NONE",
  })
  void rejectedReportPathsCanFinishWithoutMatchingRunbook(String scenario, String query, String book) {
    try (var f = new LoopFixture()) {
      var script = new ArrayList<>(f.observations().subList(0, 2));
      script.add((m, e) -> LoopFixture.call("search_runbooks", f.json.valueToTree(Map.of("query", query)).toString()));
      script.add((m, e) -> {
        assertThat(e.getLast().data().toString()).doesNotContain("RB-UNKNOWN-001");
        // These are the three formerly rejected paths, not a model capability simulation.
        return LoopFixture.call("finish_diagnosis", args(f, book, "NONE", List.of("EV-001", "EV-002")));
      });
      var run = f.run(script);
      assertThat(run.status()).as(scenario).isEqualTo("COMPLETED");
      assertThat(run.diagnosis().causeCode()).isEqualTo("UNKNOWN");
      assertThat(run.diagnosis().actionKey()).isEqualTo("NONE");
      assertThat(run.diagnosis().runbookId()).isEqualTo("NONE");
      assertThat(run.steps()).noneMatch(s -> s.kind().equals("REJECTED"));
    }
  }

  @Test
  void noRunbookSearchOrRunbookFieldIsNeeded() throws Exception {
    try (var f = new LoopFixture()) {
      var script = new ArrayList<>(f.observations().subList(0, 2));
      script.add((m, e) -> LoopFixture.call("finish_diagnosis", args(f, null, "NONE", List.of("EV-001", "EV-002"))));
      var run = f.run(script);
      assertThat(run.status()).isEqualTo("COMPLETED");
      var markdown = new dev.portfolio.opspilot.workflow.ReportExporter(new Runbooks()).markdown(run, null);
      assertThat(markdown).contains("未绑定修复手册", "转人工排查", "EV-001", "EV-002");
      var expected = CaseCatalog.load(f.json)
        .cases()
        .stream()
        .filter(c -> c.id().equals("12-unknown-status"))
        .findFirst()
        .orElseThrow();
      assertThat(
        EvalScorer.score(
          expected,
          1,
          run,
          List.of(),
          EvalOptions.parse(new String[] { "--gateway=baseline" }),
          0,
          f.json
        ).passed()
      ).isTrue();
      verify(f.tools, never()).execute(eq("search_runbooks"), any(), anyString(), any(), anyList(), anyMap());
    }
  }

  @ParameterizedTest
  @CsvSource({ "EV-001,fake", "EV-001,EV-001", "EV-001,EV-003", "EV-002,EV-003" })
  void handoffStillRejectsFabricatedDuplicateOrMissingObservations(String first, String second) {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      MockGateway.Step invalid = (m, e) ->
        LoopFixture.call("finish_diagnosis", args(f, "NONE", "NONE", List.of(first, second)));
      script.add(invalid);
      script.add(invalid);
      assertThat(f.run(script).error()).startsWith("INVALID_DIAGNOSIS");
    }
  }

  @Test
  void knownClassificationsAndNonNoneActionsKeepRunbookChecks() {
    try (var f = new LoopFixture()) {
      var script = f.observations();
      script.add((m, e) ->
        LoopFixture.call(
          "finish_diagnosis",
          args(f, "RB-HEALTH-001", "RESET_SQL_DELAY", List.of("EV-001", "EV-002", "EV-003"))
        )
      );
      script.add((m, e) -> {
        assertThat(m.getLast().toString()).contains("诊断分类和修复动作必须符合所选 Runbook");
        var node = f.json.valueToTree(
          Map.of(
            "causeCode",
            "HEALTHY",
            "actionKey",
            "NONE",
            "confidence",
            .9,
            "summary",
            "test",
            "evidenceIds",
            List.of("EV-001", "EV-002", "EV-003"),
            "runbookId",
            "NONE"
          )
        );
        return LoopFixture.call("finish_diagnosis", node.toString());
      });
      assertThat(f.run(script).error()).contains("evidenceIds 必须包含 search_runbooks");
    }
  }

  private String args(LoopFixture f, String book, String action, List<String> ids) {
    var node = f.json
      .createObjectNode()
      .put("causeCode", "UNKNOWN")
      .put("actionKey", action)
      .put("summary", "观测不支持单一修复，转人工")
      .put("confidence", .6);
    node.set("evidenceIds", f.json.valueToTree(ids));
    if (book != null) node.put("runbookId", book);
    return node.toString();
  }
}
