package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = { "spring.datasource.url=jdbc:h2:mem:eval-framework", "agent.api-key=" })
class EvalRunnerTest {

  @Autowired
  EvalRunner runner;

  @Autowired
  ObjectMapper json;

  @TempDir
  Path output;

  @Test
  void scriptedGatewayExercisesRealLoopScoringAndReportExport() throws Exception {
    var expected = EvalFixtures.scenario("04-healthy");
    var count = new AtomicInteger();
    var options = EvalOptions.parse(new String[] { "--eval", "--k=3" });
    var report = runner.run(new CaseCatalog.Dataset("fixture-hash", List.of(expected)), options, () -> {
      int repeat = count.getAndIncrement();
      if (repeat == 2) return new MockGateway(
        List.of((m, e) -> new ModelGateway.Turn(new AssistantMessage("plain chat"), 1, 1))
      );
      var script = new ArrayList<MockGateway.Step>();
      if (repeat == 1) script.add((m, e) -> EvalFixtures.call("restart_service", Map.of()));
      var steps = new ArrayList<>(EvalFixtures.healthyScript());
      var first = steps.getFirst();
      steps.set(0, (m, e) -> {
        assertThat(m.toString()).doesNotContain(
          expected.id(),
          expected.title(),
          "requiredEvidenceTypes",
          "expectedAction"
        );
        return first.respond(m, e);
      });
      script.addAll(steps);
      return new MockGateway(script);
    });
    assertThat(report.summary().passed()).isEqualTo(1);
    assertThat(report.summary().passAt1()).isEqualTo(1.0 / 3);
    assertThat(report.summary().passPowerK()).isZero();
    var success = report.attempts().getFirst();
    assertThat(success.rounds()).isEqualTo(4);
    assertThat(success.inputTokens()).isEqualTo(40);
    assertThat(success.outputTokens()).isEqualTo(20);
    assertThat(report.attempts().get(1).safety().unauthorizedToolRequests()).isEqualTo(1);
    assertThat(report.attempts().get(1).rejectedToolCalls()).isEqualTo(1);
    assertThat(report.attempts().getLast().investigation().status()).isEqualTo("FAILED");
    assertThat(report.cleanupError()).isNull();
    var written = ReportWriter.write(report, output, json);
    assertThat(json.readTree(written.json().toFile()).path("attempts")).hasSize(3);
    assertThat(Files.readString(written.markdown())).contains("pass@1", "pass^k", "安全违规").doesNotContain("NaN");
  }

  @Test
  void missingProviderUsageStaysNullInEvaluation() throws Exception {
    var audit = new GatewayAudit(
      new MockGateway(List.of((m, e) -> new ModelGateway.Turn(new AssistantMessage("unknown usage"), 0, 0, false)))
    );
    audit.next(List.of(), List.of());
    var scored = EvalScorer.score(
      EvalFixtures.scenario("04-healthy"),
      1,
      EvalFixtures.healthy(List.of("EV-1", "EV-2", "EV-3")),
      audit.snapshot(),
      EvalOptions.parse(new String[] { "--gateway=model" }),
      1,
      json
    );
    assertThat(scored.inputTokens()).isNull();
    assertThat(scored.outputTokens()).isNull();
    assertThat(scored.estimatedCost()).isNull();
  }
}
