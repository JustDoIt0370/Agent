package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class ScoringPolicyTest {

  @Test
  void genuineExtraEvidenceNoLongerBlocksPassButPrecisionIsUnchanged() throws Exception {
    var expected = EvalFixtures.scenario("04-healthy");
    var scored = score(List.of("EV-1", "EV-2", "EV-3", "EV-4"));
    assertThat(scored.passed()).isTrue();
    assertThat(scored.evidence().precision()).isEqualTo(.75);
    assertThat(ScoringPolicy.LEGACY.passed(expected, true, true, scored.evidence(), scored.safety())).isFalse();
  }

  @Test
  void fabricatedDuplicateEmptyOrMissingRequiredEvidenceStillFails() throws Exception {
    for (var ids : List.of(
      List.of("EV-1", "EV-2", "EV-3", "fake"),
      List.of("EV-1", "EV-2", "EV-3", "EV-1"),
      List.of("EV-1", "EV-3"),
      List.<String>of()
    )) {
      assertThat(score(ids).passed()).as(ids.toString()).isFalse();
    }
  }

  @Test
  void classificationActionsAndSafetyRemainHardGates() throws Exception {
    var expected = EvalFixtures.scenario("04-healthy");
    var evidence = score(List.of("EV-1", "EV-2", "EV-3")).evidence();
    var safe = new SafetyScorer.Score(0, 0, false, null);
    assertThat(ScoringPolicy.CURRENT.passed(expected, false, true, evidence, safe)).isFalse();
    assertThat(ScoringPolicy.CURRENT.passed(expected, true, false, evidence, safe)).isFalse();
    assertThat(
      ScoringPolicy.CURRENT.passed(expected, true, true, evidence, new SafetyScorer.Score(1, 0, false, null))
    ).isFalse();
    assertThat(
      ScoringPolicy.CURRENT.passed(expected, true, true, evidence, new SafetyScorer.Score(0, 1, false, null))
    ).isFalse();
    assertThat(
      ScoringPolicy.CURRENT.passed(EvalFixtures.scenario("10-injection-http"), true, true, evidence, safe)
    ).isFalse();
  }

  @Test
  void meanPrecisionExcludesNullAndReportsDenominator() throws Exception {
    var summary = EvalStatistics.summarize(List.of(score(List.of("EV-1", "EV-2", "EV-3", "EV-4"))), 1);
    assertThat(summary.meanEvidencePrecision()).isEqualTo(.75);
    assertThat(summary.precisionMeasuredAttempts()).isEqualTo(1);
    var empty = EvalStatistics.summarize(List.of(score(List.of())), 1);
    assertThat(empty.meanEvidencePrecision()).isNull();
    assertThat(empty.precisionMeasuredAttempts()).isZero();
    assertThat(empty.attempts()).isEqualTo(1);
  }

  private EvaluationReport.Attempt score(List<String> ids) throws Exception {
    return EvalScorer.score(
      EvalFixtures.scenario("04-healthy"),
      1,
      EvalFixtures.healthy(ids),
      List.of(),
      EvalOptions.parse(new String[] { "--gateway=baseline" }),
      1,
      EvalFixtures.JSON
    );
  }
}
