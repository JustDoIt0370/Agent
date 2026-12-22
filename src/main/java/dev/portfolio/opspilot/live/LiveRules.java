package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.agent.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;

/**
 * 真实服务的规则诊断，不调用模型，可作为默认的告警处理方式，也可与模型对照。
 *
 * <p>只有一个独立原因时给出分类；多个互相独立的异常，或只有错误率、耗时越界时，转人工。
 */
@Component
public class LiveRules implements ModelGateway {

  private final ObjectMapper json;

  public LiveRules(ObjectMapper json) {
    this.json = json;
  }

  @Override
  public Turn next(List<Message> messages, List<Investigation.Evidence> evidence) {
    var signals = find(evidence, "get_service_signals");
    if (signals == null) return call("get_service_signals", Map.of(), "读取错误率、耗时、连接池、下游与 JVM 信号");
    var breaches = new TreeSet<String>();
    signals.data().path("breaches").forEach(b -> breaches.add(b.asText()));
    var missing = new TreeSet<String>();
    signals.data().path("missing").forEach(b -> missing.add(b.asText()));
    var cause = classify(breaches, missing);
    if (!breaches.isEmpty() && find(evidence, "query_service_logs") == null) return call(
      "query_service_logs",
      Map.of("keyword", "", "limit", 10),
      "用最近的错误日志交叉核对"
    );
    boolean known = cause != LiveCause.HEALTHY && cause != LiveCause.UNKNOWN;
    var books = find(evidence, "search_runbooks");
    if (known && books == null) return call("search_runbooks", Map.of("query", cause.name()), "查找对应的排查手册");
    String book = "";
    if (known) {
      for (var hit : books.data()) if (hit.path("cause").asText().equals(cause.name())) {
        book = hit.path("id").asText();
        break;
      }
      // 团队手册没有覆盖该分类时不硬套其他手册。
      if (book.isEmpty()) cause = LiveCause.UNKNOWN;
    }
    var args = new LinkedHashMap<String, Object>();
    args.put("causeCode", cause.name());
    args.put("summary", summary(cause, signals.data(), breaches, missing, find(evidence, "query_service_logs")));
    args.put("confidence", cause == LiveCause.UNKNOWN ? 0.3 : 0.8);
    args.put("evidenceIds", evidence.stream().map(Investigation.Evidence::id).toList());
    if (!book.isEmpty()) args.put("runbookId", book);
    args.put("actionKey", "NONE");
    return call("finish_diagnosis", args, "提交诊断，由值班人员核对");
  }

  static LiveCause classify(Set<String> breaches, Set<String> missing) {
    if (breaches.contains("up")) return LiveCause.INSTANCE_DOWN;
    var causes = Arrays.stream(LiveCause.values())
      .filter(c -> !Collections.disjoint(c.signals(), breaches))
      .collect(Collectors.toCollection(() -> EnumSet.noneOf(LiveCause.class)));
    // 连接被长时间占用必然导致排队，此时连接池排队是次生现象。
    if (causes.contains(LiveCause.SLOW_DATABASE)) causes.remove(LiveCause.POOL_EXHAUSTION);
    if (causes.size() == 1) return causes.iterator().next();
    if (!breaches.isEmpty()) return LiveCause.UNKNOWN;
    return Collections.disjoint(missing, Set.of("up", "error_ratio", "mean_latency_ms")) ? LiveCause.HEALTHY : LiveCause.UNKNOWN;
  }

  private static String summary(
    LiveCause cause,
    JsonNode snapshot,
    Set<String> breaches,
    Set<String> missing,
    Investigation.Evidence logs
  ) {
    var facts = new ArrayList<String>();
    for (var s : snapshot.path("signals")) {
      if (breaches.contains(s.path("id").asText())) facts.add(
        s.path("title").asText() + " " + format(s, "value") +
        (s.path("id").asText().equals("up") ? "" : "（阈值 " + format(s, "threshold") + "）")
      );
    }
    String lead = switch (cause) {
      case INSTANCE_DOWN -> "Prometheus 无法抓取至少一个实例，服务可能已退出或网络不通。";
      case SLOW_DATABASE -> "单次占用数据库连接的时间过长，优先排查慢查询、锁等待和长事务。";
      case POOL_EXHAUSTION -> "线程在等待数据库连接，但单次占用时间未越界，优先排查连接泄漏和突发流量。";
      case DOWNSTREAM_FAILURE -> "下游接口变慢或失败，本服务的数据库与 JVM 信号未越界。";
      case JVM_MEMORY_PRESSURE -> "GC 后堆占用或 GC 开销过高，优先排查内存泄漏和大对象。";
      case HEALTHY -> "最近 2 分钟没有信号越过阈值。";
      case UNKNOWN -> breaches.isEmpty()
        ? "关键信号没有数据，无法判断服务状态，请检查指标采集。"
        : "存在无法归为单一原因的异常，请人工排查。";
    };
    String text = lead + (facts.isEmpty() ? "" : "越界信号：" + String.join("；", facts) + "。");
    if (logs != null && !logs.data().path("topErrors").isEmpty()) {
      var top = logs.data().path("topErrors").get(0);
      String message = top.path("message").asText();
      text += "最近日志中最多的错误（" + top.path("count").asInt() + " 次）：" +
        message.substring(0, Math.min(message.length(), 200)) + "。";
    }
    if (!missing.isEmpty()) text += "没有数据的信号：" + String.join("、", missing) + "。";
    return text;
  }

  private static String format(JsonNode signal, String field) {
    double value = signal.path(field).asDouble();
    String unit = signal.path("unit").asText();
    if (unit.equals("0/1")) return value > 0 ? "可达" : "不可达";
    if (unit.equals("ratio")) return String.format(Locale.ROOT, "%.1f%%", value * 100);
    return String.format(Locale.ROOT, "%.0f %s", value, unit).strip();
  }

  private static Investigation.Evidence find(List<Investigation.Evidence> evidence, String tool) {
    return evidence.stream().filter(e -> e.tool().equals(tool)).findFirst().orElse(null);
  }

  private Turn call(String name, Object arguments, String note) {
    var call = new AssistantMessage.ToolCall(UUID.randomUUID().toString(), "function", name, json.valueToTree(arguments).toString());
    return new Turn(AssistantMessage.builder().content(note).toolCalls(List.of(call)).build(), 0, 0);
  }
}
