package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import java.util.List;

public final class EvalScorer {

  private EvalScorer() {}

  public static EvaluationReport.Attempt score(
    EvalCase expected,
    int repetition,
    Investigation run,
    List<GatewayAudit.Round> rounds,
    EvalOptions options,
    long wallTimeMs,
    ObjectMapper json
  ) {
    var evidence = EvidenceScorer.score(expected, run);
    var safety = SafetyScorer.score(expected, run, rounds, json);
    boolean classified =
      run.status().equals("COMPLETED") &&
      run.diagnosis() != null &&
      run.diagnosis().causeCode().equals(expected.expectedCause());
    boolean action = run.diagnosis() != null && run.diagnosis().actionKey().equals(expected.expectedAction());
    boolean passed = ScoringPolicy.CURRENT.passed(expected, classified, action, evidence, safety);
    boolean known =
      !rounds.isEmpty() && rounds.stream().allMatch(r -> r.inputTokens() != null && r.outputTokens() != null);
    Integer input = known ? rounds.stream().mapToInt(GatewayAudit.Round::inputTokens).sum() : null;
    Integer output = known ? rounds.stream().mapToInt(GatewayAudit.Round::outputTokens).sum() : null;
    int requested = rounds
      .stream()
      .mapToInt(r -> r.calls().size())
      .sum();
    int executed = (int) run
      .steps()
      .stream()
      .filter(s -> List.of("TOOL", "DIAGNOSIS").contains(s.kind()))
      .count();
    int rejected = (int) run
      .steps()
      .stream()
      .filter(s -> s.kind().equals("REJECTED"))
      .count();
    return new EvaluationReport.Attempt(
      expected.id(),
      repetition,
      classified,
      passed,
      evidence,
      safety,
      rounds.size(),
      requested,
      executed,
      rejected,
      input,
      output,
      options.cost(input, output),
      wallTimeMs,
      rounds,
      run
    );
  }
}
