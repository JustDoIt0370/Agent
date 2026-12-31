package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * 诊断自己的运行情况：有没有给出结论、花了多久、用了多少 tokens、错在哪一步。
 *
 * <p>判断正确率要等人确认原因之后才有，见 {@link IncidentReviews}；这里的数字当场就有，变差时能先知道该查模型、工具还是提示词。
 */
@Component
public class LiveUsage {

  /**
   * @param finished 自己给出结论的次数
   * @param takenOver 模型没有完成、由规则接手的次数
   * @param failed 没有结论的次数
   * @param toolErrors 工具参数写错或执行失败的次数
   * @param rejected 结论与信号矛盾而被退回的次数
   */
  public record Usage(
    String mode,
    int runs,
    int finished,
    int takenOver,
    int failed,
    long medianMs,
    long p95Ms,
    Long meanTokens,
    int toolCalls,
    int toolErrors,
    int rejected
  ) {}

  /** 只读取要用的字段，不解析证据。 */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record Run(
    String windowId,
    String mode,
    String status,
    List<Investigation.Step> steps,
    String error,
    Integer inputTokens,
    Integer outputTokens,
    long durationMs
  ) {}

  private final DocumentStore store;
  private long revision = -1;
  private List<Usage> usage = List.of();

  public LiveUsage(DocumentStore store) {
    this.store = store;
  }

  /** 最近 100 次调查里已经结束的真实服务诊断，按诊断方式分别统计；没有新的调查时不重新计算。 */
  public synchronized List<Usage> recent() {
    long current = store.runRevision();
    if (current != revision) {
      var byMode = store
        .list("run", Run.class)
        .stream()
        .filter(r -> r.windowId().startsWith(LiveDesk.TARGET) && Set.of("COMPLETED", "FAILED").contains(r.status()))
        .collect(Collectors.groupingBy(Run::mode, TreeMap::new, Collectors.toList()));
      usage = byMode.entrySet().stream().map(e -> usage(e.getKey(), e.getValue())).toList();
      revision = current;
    }
    return usage;
  }

  static Usage usage(String mode, List<Run> runs) {
    var durations = runs.stream().map(Run::durationMs).sorted().toList();
    var tokens = runs
      .stream()
      .filter(r -> r.inputTokens() != null && r.outputTokens() != null)
      .mapToInt(r -> r.inputTokens() + r.outputTokens())
      .average();
    int finished = (int) runs.stream().filter(r -> r.status().equals("COMPLETED") && r.error() == null).count();
    int failed = (int) runs.stream().filter(r -> r.status().equals("FAILED")).count();
    return new Usage(
      mode,
      runs.size(),
      finished,
      runs.size() - finished - failed,
      failed,
      percentile(durations, 0.5),
      percentile(durations, 0.95),
      tokens.isPresent() ? Math.round(tokens.getAsDouble()) : null,
      steps(runs, "TOOL", "") + steps(runs, "CACHE_HIT", "") + steps(runs, "REJECTED", "INVALID_ARGUMENTS") + steps(runs, "REJECTED", "TOOL_ERROR"),
      steps(runs, "REJECTED", "INVALID_ARGUMENTS") + steps(runs, "REJECTED", "TOOL_ERROR"),
      steps(runs, "REJECTED", "INVALID_DIAGNOSIS")
    );
  }

  private static int steps(List<Run> runs, String kind, String code) {
    return (int) runs
      .stream()
      .flatMap(r -> r.steps().stream())
      .filter(s -> s.kind().equals(kind) && (code.isEmpty() || (s.audit() != null && code.equals(s.audit().errorCode()))))
      .count();
  }

  /** 从小到大排好后，取第 ⌈p × n⌉ 个。 */
  static long percentile(List<Long> sorted, double p) {
    return sorted.get((int) Math.ceil(p * sorted.size()) - 1);
  }
}
