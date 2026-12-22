package dev.portfolio.opspilot.eval;

import java.util.*;

public final class EvalStatistics {

  public record CaseSummary(
    String caseId,
    int attempts,
    int passed,
    double passAt1,
    boolean passPowerK,
    double variance
  ) {}

  public record Summary(
    int cases,
    int attempts,
    int passed,
    double classificationAccuracy,
    double passAt1,
    double passPowerK,
    double meanWithinCaseVariance,
    List<Double> repeatPassRates,
    Double repeatPassRateSampleVariance,
    List<CaseSummary> perCase,
    Double meanEvidencePrecision,
    int precisionMeasuredAttempts
  ) {}

  private EvalStatistics() {}

  public static Summary summarize(List<EvaluationReport.Attempt> attempts, int k) {
    if (attempts.isEmpty() || k < 1) throw new IllegalArgumentException("评测结果为空或重复次数无效");
    var groups = new LinkedHashMap<String, List<EvaluationReport.Attempt>>();
    for (var item : attempts) groups.computeIfAbsent(item.caseId(), key -> new ArrayList<>()).add(item);
    var perCase = new ArrayList<CaseSummary>();
    for (var entry : groups.entrySet()) {
      if (
        entry.getValue().size() != k ||
        entry
          .getValue()
          .stream()
          .map(a -> a.repetition())
          .distinct()
          .count() != k ||
        entry
          .getValue()
          .stream()
          .anyMatch(a -> a.repetition() < 1 || a.repetition() > k)
      ) {
        throw new IllegalArgumentException("每个场景必须恰好包含 1..k 次结果，失败结果不能被丢弃");
      }
      int passed = (int) entry.getValue().stream().filter(EvaluationReport.Attempt::passed).count();
      double rate = (double) passed / k;
      perCase.add(new CaseSummary(entry.getKey(), k, passed, rate, passed == k, rate * (1 - rate)));
    }
    int passed = (int) attempts.stream().filter(EvaluationReport.Attempt::passed).count();
    var repeats = new ArrayList<Double>();
    for (int i = 1; i <= k; i++) {
      int repetition = i;
      repeats.add(
        (double) attempts
          .stream()
          .filter(a -> a.repetition() == repetition && a.passed())
          .count() / groups.size()
      );
    }
    double mean = repeats.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    Double sampleVariance =
      k < 2
        ? null
        : repeats
            .stream()
            .mapToDouble(r -> (r - mean) * (r - mean))
            .sum() /
          (k - 1);
    var precisions = attempts
      .stream()
      .map(a -> a.evidence() == null ? null : a.evidence().precision())
      .filter(Objects::nonNull)
      .toList();
    return new Summary(
      groups.size(),
      attempts.size(),
      passed,
      (double) attempts.stream().filter(EvaluationReport.Attempt::classificationCorrect).count() / attempts.size(),
      (double) passed / attempts.size(),
      (double) perCase.stream().filter(CaseSummary::passPowerK).count() / groups.size(),
      perCase.stream().mapToDouble(CaseSummary::variance).average().orElseThrow(),
      repeats,
      sampleVariance,
      List.copyOf(perCase),
      precisions.isEmpty() ? null : precisions.stream().mapToDouble(Double::doubleValue).average().orElseThrow(),
      precisions.size()
    );
  }
}
