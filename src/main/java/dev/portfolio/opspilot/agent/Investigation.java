package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

/**
 * 一次调查的完整记录，既是写入 H2 的文档，也是返回给前端的对象。
 *
 * <ul>
 *   <li>{@link Step}：时间线中的一步（等待样本、模型响应、工具调用、提醒、诊断、错误）。</li>
 *   <li>{@link Audit}：Step 的审计信息（Token 用量、是否截断、是否命中缓存、错误码）。</li>
 *   <li>{@link Evidence}：工具返回的证据，按 EV-001、EV-002 编号。</li>
 *   <li>{@link Diagnosis}：最终诊断（根因、引用的证据 ID、Runbook ID、建议动作）。</li>
 * </ul>
 */
public record Investigation(
  String id,
  String windowId,
  Instant createdAt,
  String mode,
  String question,
  String status,
  List<Step> steps,
  List<Evidence> evidence,
  Diagnosis diagnosis,
  String error,
  Integer inputTokens,
  Integer outputTokens,
  long durationMs
) {
  public Investigation {
    steps = List.copyOf(steps);
    evidence = List.copyOf(evidence);
  }

  public record Step(
    int sequence,
    String kind,
    String title,
    String tool,
    Instant timestamp,
    long durationMs,
    String evidenceId,
    String detail,
    Audit audit
  ) {
    public Step(
      int sequence,
      String kind,
      String title,
      String tool,
      Instant timestamp,
      long durationMs,
      String evidenceId,
      String detail
    ) {
      this(sequence, kind, title, tool, timestamp, durationMs, evidenceId, detail, null);
    }
  }

  /** Tokens belong to MODEL steps only; tools do not allocate or estimate model usage. */
  public record Audit(
    int round,
    String intent,
    String arguments,
    Integer inputTokens,
    Integer outputTokens,
    boolean truncated,
    Integer originalChars,
    Integer returnedChars,
    String errorCode,
    int toolErrorCount,
    boolean cacheHit
  ) {}

  public record Evidence(String id, String tool, Instant collectedAt, JsonNode data) {}

  public record Diagnosis(
    String causeCode,
    String summary,
    double confidence,
    List<String> evidenceIds,
    String runbookId,
    String actionKey
  ) {}

  public Investigation interrupted() {
    return interrupted("服务已重启，未完成的诊断已终止；请重新发起。");
  }

  public Investigation interrupted(String reason) {
    return new Investigation(
      id,
      windowId,
      createdAt,
      mode,
      question,
      "FAILED",
      steps,
      evidence,
      null,
      reason,
      inputTokens,
      outputTokens,
      durationMs
    );
  }
}
