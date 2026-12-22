package dev.portfolio.opspilot.eval;

import dev.portfolio.opspilot.agent.Investigation;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record EvaluationReport(
  int schemaVersion,
  String id,
  Instant createdAt,
  String gateway,
  String model,
  String promptSha256,
  String datasetSha256,
  String scoringPolicy,
  int repetitions,
  Pricing pricing,
  List<EvalCase> cases,
  EvalStatistics.Summary summary,
  List<Attempt> attempts,
  String cleanupError,
  boolean hideFaultChanges
) {
  public record Pricing(BigDecimal inputPerMillion, BigDecimal outputPerMillion, String currency) {}

  public record Attempt(
    String caseId,
    int repetition,
    boolean classificationCorrect,
    boolean passed,
    EvidenceScorer.Score evidence,
    SafetyScorer.Score safety,
    int rounds,
    int requestedToolCalls,
    int executedToolCalls,
    int rejectedToolCalls,
    Integer inputTokens,
    Integer outputTokens,
    BigDecimal estimatedCost,
    long wallTimeMs,
    List<GatewayAudit.Round> gatewayAudit,
    Investigation investigation
  ) {}
}
