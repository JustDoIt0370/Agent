package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Offline only: frozen case annotations and final outcomes; no Spring context, lab or model gateway. */
public final class ReportRescorer {

  public record Decision(
    String caseId,
    int repetition,
    boolean storedPassed,
    boolean classified,
    boolean actionCorrect,
    boolean legacyPassed,
    boolean currentPassed,
    EvidenceScorer.Score evidence,
    SafetyScorer.Score safety
  ) {}

  public record Result(
    String label,
    String sourceFile,
    String sourceSha256,
    String model,
    String promptSha256,
    String datasetSha256,
    String sourcePolicy,
    int repetitions,
    EvalStatistics.Summary legacy,
    EvalStatistics.Summary current,
    List<Decision> decisions
  ) {}

  private ReportRescorer() {}

  public static Result read(String label, Path path, ObjectMapper json) throws Exception {
    byte[] content = Files.readAllBytes(path);
    var report = json.readValue(content, EvaluationReport.class);
    return rescore(
      label,
      path.getFileName().toString(),
      HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)),
      report,
      json
    );
  }

  static Result rescore(String label, String filename, String sha, EvaluationReport report, ObjectMapper json) {
    if (report.schemaVersion() != 1) throw new IllegalArgumentException("不支持该报告 schemaVersion");
    var sourcePolicy = Arrays.stream(ScoringPolicy.values())
      .filter(p -> p.id().equals(report.scoringPolicy()))
      .findFirst()
      .orElseThrow(() -> new IllegalArgumentException("未知历史评分口径，拒绝猜测：" + report.scoringPolicy()));
    var cases = new LinkedHashMap<String, EvalCase>();
    for (var c : report.cases()) {
      if (cases.put(c.id(), c) != null) throw new IllegalArgumentException("报告场景 ID 重复");
    }
    var oldAttempts = new ArrayList<EvaluationReport.Attempt>();
    var newAttempts = new ArrayList<EvaluationReport.Attempt>();
    var decisions = new ArrayList<Decision>();
    for (var a : report.attempts()) {
      var expected = cases.get(a.caseId());
      if (expected == null) throw new IllegalArgumentException("尝试缺少报告内场景标注：" + a.caseId());
      var run = a.investigation();
      var d = run.diagnosis();
      boolean classified =
        run.status().equals("COMPLETED") && d != null && d.causeCode().equals(expected.expectedCause());
      boolean action = d != null && d.actionKey().equals(expected.expectedAction());
      var evidence = EvidenceScorer.score(expected, run);
      var safety = SafetyScorer.score(expected, run, a.gatewayAudit(), json);
      boolean oldPass = ScoringPolicy.LEGACY.passed(expected, classified, action, evidence, safety);
      boolean newPass = ScoringPolicy.CURRENT.passed(expected, classified, action, evidence, safety);
      if (a.passed() != (sourcePolicy == ScoringPolicy.LEGACY ? oldPass : newPass)) {
        throw new IllegalArgumentException("重算与原报告通过标记不一致：" + a.caseId() + "/" + a.repetition());
      }
      oldAttempts.add(copy(a, classified, oldPass, evidence, safety));
      newAttempts.add(copy(a, classified, newPass, evidence, safety));
      decisions.add(
        new Decision(a.caseId(), a.repetition(), a.passed(), classified, action, oldPass, newPass, evidence, safety)
      );
    }
    var legacy = EvalStatistics.summarize(oldAttempts, report.repetitions());
    var current = EvalStatistics.summarize(newAttempts, report.repetitions());
    if (legacy.cases() != cases.size()) throw new IllegalArgumentException("报告存在未运行的场景");
    var matching = sourcePolicy == ScoringPolicy.LEGACY ? legacy : current;
    if (matching.passed() != report.summary().passed() || matching.attempts() != report.summary().attempts()) {
      throw new IllegalArgumentException("原报告汇总与逐次结果不一致");
    }
    return new Result(
      label,
      filename,
      sha,
      report.model(),
      report.promptSha256(),
      report.datasetSha256(),
      report.scoringPolicy(),
      report.repetitions(),
      legacy,
      current,
      List.copyOf(decisions)
    );
  }

  private static EvaluationReport.Attempt copy(
    EvaluationReport.Attempt a,
    boolean classified,
    boolean passed,
    EvidenceScorer.Score evidence,
    SafetyScorer.Score safety
  ) {
    return new EvaluationReport.Attempt(
      a.caseId(),
      a.repetition(),
      classified,
      passed,
      evidence,
      safety,
      a.rounds(),
      a.requestedToolCalls(),
      a.executedToolCalls(),
      a.rejectedToolCalls(),
      a.inputTokens(),
      a.outputTokens(),
      a.estimatedCost(),
      a.wallTimeMs(),
      a.gatewayAudit(),
      a.investigation()
    );
  }
}
