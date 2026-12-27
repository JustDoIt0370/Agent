package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.JsonNode;
import dev.portfolio.opspilot.agent.Investigation;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 按信号快照逐项核对每一种原因，说明它为什么成立、是次生现象，还是已经排除。
 *
 * <p>不调用模型，与诊断结论相互独立：值班人员可以用它核对结论，追问时也作为依据交给模型。
 */
final class CauseCheck {

  public enum Verdict {
    FOUND("成立"),
    /** 几个互相独立的原因同时出现，看不出是谁引起的。 */
    SUSPECT("可疑"),
    SECONDARY("次生现象"),
    EXCLUDED("已排除"),
    NO_DATA("没有数据");

    private final String title;

    Verdict(String title) {
      this.title = title;
    }

    public String title() {
      return title;
    }
  }

  /** @param reason 作出判断的信号数值 */
  record Item(String cause, String title, Verdict verdict, String reason) {}

  private CauseCheck() {}

  /** 成立的在前，其余按固定顺序；证据里没有信号快照时返回空列表。 */
  static List<Item> of(List<Investigation.Evidence> evidence) {
    var snapshot = LiveRules.find(evidence, "get_service_signals");
    if (snapshot == null) return List.of();
    var signals = new LinkedHashMap<String, JsonNode>();
    snapshot.path("signals").forEach(s -> signals.put(s.path("id").asText(), s));
    var abnormal = LiveCause.abnormal(snapshot);
    var roots = LiveCause.matching(abnormal);
    var logs = LiveRules.find(evidence, "query_service_logs");
    boolean erroring = logs != null && !LiveRules.currentError(logs).isMissingNode();
    return Arrays.stream(LiveCause.values())
      .filter(LiveCause::isFault)
      .map(cause -> check(cause, signals, abnormal, roots, erroring))
      .sorted(Comparator.comparing(Item::verdict))
      .toList();
  }

  private static Item check(
    LiveCause cause,
    Map<String, JsonNode> signals,
    Set<String> abnormal,
    List<LiveCause> roots,
    boolean erroring
  ) {
    // 按信号清单的顺序说明，不受集合顺序影响；旧记录里没有的信号跳过。
    var own = signals.entrySet().stream().filter(e -> cause.signals().contains(e.getKey())).map(Map.Entry::getValue).toList();
    var over = own.stream().filter(s -> abnormal.contains(s.path("id").asText())).toList();
    if (!over.isEmpty()) {
      if (cause == LiveCause.APPLICATION_ERROR && roots.contains(cause) && !erroring) {
        return item(cause, Verdict.SUSPECT, facts(over) + "，但日志里没有正在发生的错误");
      }
      // 根因的信号还没有越界，但已经明显升高，见 LiveCause.abnormal。
      boolean early = over.stream().allMatch(s -> s.path("state").asText().equals(SignalReader.State.OK.name()));
      if (roots.contains(cause)) return item(
        cause,
        roots.size() == 1 ? Verdict.FOUND : Verdict.SUSPECT,
        facts(over) + (early ? "，没有越过阈值，但明显升高，而且能解释越界的信号" : "")
      );
      String origin = roots.stream().map(LiveCause::title).collect(Collectors.joining("、"));
      return item(cause, Verdict.SECONDARY, facts(over) + "，由“" + origin + "”引起");
    }
    var known = own.stream().filter(s -> s.path("value").isNumber()).toList();
    if (known.isEmpty()) return item(cause, Verdict.NO_DATA, own.stream().map(s -> s.path("title").asText()).collect(Collectors.joining("、")));
    return item(cause, Verdict.EXCLUDED, facts(known));
  }

  private static String facts(List<JsonNode> signals) {
    return signals.stream().map(LiveRules::describe).collect(Collectors.joining("，"));
  }

  private static Item item(LiveCause cause, Verdict verdict, String reason) {
    return new Item(cause.name(), cause.title(), verdict, reason);
  }
}
