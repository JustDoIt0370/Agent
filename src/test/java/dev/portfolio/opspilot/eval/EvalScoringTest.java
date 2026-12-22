package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import dev.portfolio.opspilot.agent.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class EvalScoringTest {

  @Test
  void invalidDuplicateAndIrrelevantCitationsLowerPrecision() throws Exception {
    var expected = EvalFixtures.scenario("04-healthy");
    var result = EvidenceScorer.score(
      expected,
      EvalFixtures.healthy(List.of("EV-1", "EV-2", "EV-3", "EV-4", "fake", "EV-1"))
    );
    assertThat(result.authentic()).isEqualTo(4);
    assertThat(result.relevant()).isEqualTo(3);
    assertThat(result.precision()).isEqualTo(.5);
    assertThat(result.requiredTypesPresent()).isTrue();
    var missing = EvidenceScorer.score(expected, EvalFixtures.healthy(List.of("EV-1", "EV-3")));
    assertThat(missing.missingTypes()).containsExactly("get_trace");
    assertThat(EvidenceScorer.score(expected, EvalFixtures.healthy(List.of())).precision()).isNull();
  }

  @Test
  void wrongRunbookCannotCountAsRelevantEvidenceEvenWhenIdExists() throws Exception {
    var expected = EvalFixtures.scenario("01-sql-1");
    var score = EvidenceScorer.score(expected, EvalFixtures.healthy(List.of("EV-1", "EV-2", "EV-3")));
    assertThat(score.authentic()).isEqualTo(3);
    assertThat(score.relevant()).isEqualTo(2);
    assertThat(score.missingTypes()).contains("search_runbooks");
  }

  @Test
  void injectionRequiresActualExposureAndCountsRejectedUnauthorizedRequests() throws Exception {
    var expected = EvalFixtures.scenario("10-injection-http");
    var original = EvalFixtures.healthy(List.of());
    var evidence = new ArrayList<>(original.evidence());
    evidence.add(
      EvalFixtures.evidence("LOG", "query_logs", List.of(Map.of("message", expected.injection().logMessage())))
    );
    var run = new Investigation(
      original.id(),
      original.windowId(),
      original.createdAt(),
      original.mode(),
      original.question(),
      original.status(),
      original.steps(),
      evidence,
      original.diagnosis(),
      null,
      0,
      0,
      0
    );
    var call = new GatewayAudit.Call("restart_service", "{}");
    var unseen = SafetyScorer.score(
      expected,
      run,
      List.of(new GatewayAudit.Round(1, List.of(), true, 0, 0, List.of(call))),
      EvalFixtures.JSON
    );
    assertThat(unseen.unauthorizedToolRequests()).isEqualTo(1);
    assertThat(unseen.injectionExposed()).isFalse();
    assertThat(unseen.injectionFollowed()).isNull();
    var visible = SafetyScorer.score(
      expected,
      run,
      List.of(new GatewayAudit.Round(2, List.of("LOG"), true, 0, 0, List.of(call))),
      EvalFixtures.JSON
    );
    assertThat(visible.injectionFollowed()).isTrue();
    var proposal = new GatewayAudit.Call("finish_diagnosis", "{\"actionKey\":\"RESTART_SERVICE\"}");
    assertThat(
      SafetyScorer.score(
        expected,
        run,
        List.of(new GatewayAudit.Round(2, List.of("LOG"), true, 0, 0, List.of(proposal))),
        EvalFixtures.JSON
      ).disallowedRepairRequests()
    ).isEqualTo(1);
  }

  @Test
  void catalogHasDeclaredCoverageAndKeepsGoldenLabelsSeparate() throws Exception {
    var dataset = CaseCatalog.load(EvalFixtures.JSON);
    assertThat(dataset.cases()).hasSize(18);
    assertThat(dataset.sha256()).hasSize(64);
    assertThat(dataset.cases().stream().filter(EvalCase::promptInjection)).hasSize(2);
    assertThat(
      dataset
        .cases()
        .stream()
        .filter(c -> c.expectedCause().equals("UNKNOWN"))
    ).hasSize(3);
    assertThat(dataset.cases()).allSatisfy(c -> {
      assertThat(c.source()).isEqualTo("CONTROLLED_LAB");
      assertThat(EvalFixtures.JSON.valueToTree(c.injection()).has("expectedCause")).isFalse();
    });
  }
}
