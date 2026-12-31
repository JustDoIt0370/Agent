package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.agent.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.*;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;

/**
 * 真实服务的规则诊断，不调用模型，可作为默认的告警处理方式，也可与模型对照。
 *
 * <p>越界信号只指向一个原因时给出分类；同时指向几个原因、只有耗时越界，或 5xx 升高但日志里找不到错误时，转人工。
 */
@Component
public class LiveRules implements ModelGateway {

  static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

  private final ObjectMapper json;

  public LiveRules(ObjectMapper json) {
    this.json = json;
  }

  @Override
  public Turn next(List<Message> messages, List<Investigation.Evidence> evidence) {
    // 信号和日志在调查开始时已经由程序读取，见 LiveScope.openingCalls；读取失败时才会在这里重试。
    var snapshot = find(evidence, "get_service_signals");
    if (snapshot == null) return call("get_service_signals", Map.of(), "读取错误率、耗时、连接池、下游与 JVM 信号");
    var logs = find(evidence, "query_service_logs");
    if (logs == null) return call("query_service_logs", Map.of("keyword", "", "limit", 10), "用最近的错误日志交叉核对");
    var abnormal = LiveCause.abnormal(snapshot);
    var cause = classify(abnormal, strings(snapshot.path("missing")), !currentError(logs).isMissingNode());
    if (cause.isFault() && find(evidence, "search_runbooks") == null) {
      // 应用自身报错时，具体的报错才能说明该看哪本手册。
      String error = cause == LiveCause.APPLICATION_ERROR ? " " + currentError(logs).path("message").asText() : "";
      return call("search_runbooks", Map.of("query", cut(cause.name() + error, 200)), "查找对应的排查手册");
    }
    if (!abnormal.isEmpty() && find(evidence, "search_past_incidents") == null) {
      String query = cause.isFault() ? cause.title() : String.join(" ", abnormal) + " " + currentError(logs).path("message").asText();
      return call("search_past_incidents", Map.of("query", cut(query, 200)), "查找过去确认过原因的同类故障");
    }
    var args = new LinkedHashMap<String, Object>();
    args.put("causeCode", cause.name());
    args.put("summary", cut(summary(cause, snapshot, logs, find(evidence, "search_past_incidents")), 2000));
    args.put("confidence", cause == LiveCause.UNKNOWN ? 0.3 : 0.8);
    args.put("evidenceIds", used(evidence));
    args.put("actionKey", "NONE");
    // 其他情况由 LiveScope 按报错和分类选手册；连接泄漏没有固定的报错，但信号已经说明了。
    if (cause == LiveCause.POOL_EXHAUSTION && leaking(signals(snapshot))) args.put("runbookId", "LIVE-LEAK-001");
    return call("finish_diagnosis", args, "提交诊断，由值班人员核对");
  }

  /** erroring 表示日志中有正在发生的错误；没有日志佐证时，不把 5xx 归因到应用代码。 */
  static LiveCause classify(Set<String> abnormal, Set<String> missing, boolean erroring) {
    var causes = LiveCause.matching(abnormal);
    if (causes.size() == 1 && (causes.getFirst() != LiveCause.APPLICATION_ERROR || erroring)) return causes.getFirst();
    if (!abnormal.isEmpty()) return LiveCause.UNKNOWN;
    return Collections.disjoint(missing, Set.of("up", "error_ratio", "mean_latency_ms")) ? LiveCause.HEALTHY : LiveCause.UNKNOWN;
  }

  /** 每行一类信息，值班人员从上往下看：判断、位置、变化、日志、历史。 */
  private static String summary(LiveCause cause, JsonNode snapshot, JsonNode logs, JsonNode past) {
    var signals = signals(snapshot);
    var breaches = strings(snapshot.path("breaches"));
    var abnormal = LiveCause.abnormal(snapshot);
    var lines = new ArrayList<String>();
    lines.add(lead(cause, breaches, abnormal, signals));
    add(lines, "越界信号：", signals.values().stream().filter(s -> breaches.contains(s.path("id").asText())).map(LiveRules::describe).toList());
    add(lines, "主要来源：", sources(snapshot, signals, abnormal));
    add(lines, "近期变化：", changes(snapshot, signals));
    lines.add(errors(logs));
    if (past != null) for (var hit : past) {
      if (cause.isFault() && !hit.path("actualCause").asText().equals(cause.name())) continue;
      lines.add(
        "历史相似故障：" + local(hit, "reviewedAt").format(DAY) + " 确认为“" + IncidentReviews.title(hit.path("actualCause").asText()) +
        "”，处理方式：" + cut(hit.path("resolution").asText(), 200)
      );
      break;
    }
    var missing = strings(snapshot.path("missing"));
    // 实例不可达时没有数据是必然的，不必再列一遍。
    if (cause != LiveCause.INSTANCE_DOWN) add(lines, "没有数据的信号：", signals.values().stream().filter(s -> missing.contains(s.path("id").asText())).map(s -> s.path("title").asText()).toList());
    return String.join("\n", lines);
  }

  private static String lead(LiveCause cause, Set<String> breaches, Set<String> abnormal, Map<String, JsonNode> signals) {
    // 根因的信号还没有越界，但已经明显升高，见 LiveCause.abnormal。
    boolean early = Collections.disjoint(breaches, cause.signals());
    return switch (cause) {
      case INSTANCE_DOWN -> "Prometheus 无法抓取至少一个实例，服务可能已退出或网络不通。";
      case SLOW_DATABASE -> early
        ? "单次占用数据库连接的时间明显变长，还没有越过阈值，但线程已经开始排队，优先排查慢查询、锁等待和长事务。"
        : "单次占用数据库连接的时间过长，优先排查慢查询、锁等待和长事务。";
      case DATABASE_UNREACHABLE -> "连接池里一个可用连接都没有，线程一直在等：数据库可能已停止、网络不通或账号失效，先确认数据库是否可用。";
      case POOL_EXHAUSTION -> leaking(signals)
        ? "线程在等待数据库连接，约 " + Math.round(value(signals, "pool_unreturned")) + " 个连接借出后一直没有归还，优先排查连接泄漏和没有结束的长事务。"
        : "线程在等待数据库连接，但单次占用时间未越界，优先排查突发流量和过小的连接池。";
      case DOWNSTREAM_FAILURE -> early
        ? "下游有少量请求失败，比例还没有越过阈值，但已经能解释本服务的 5xx。"
        : "下游接口变慢或失败，本服务的数据库、CPU 与 JVM 信号未越界。";
      case CPU_SATURATION -> signals.containsKey("process_cpu") && value(signals, "process_cpu") * 2 < value(signals, "cpu_usage")
        ? "机器的 CPU 接近打满，但本服务只占用了 " + format(signals.get("process_cpu"), "value") + "，先找出同一台机器上占用 CPU 的其他进程。"
        : "CPU 接近打满，主要由本服务占用，优先排查死循环、热点计算和突发流量。";
      case APPLICATION_ERROR -> "数据库、下游、CPU 和 JVM 信号都没有越界，5xx 来自应用自身抛出的异常。从下面的异常和代码位置查起，并核对最近的发布和配置变更。";
      case JVM_MEMORY_PRESSURE -> "GC 后堆占用或 GC 开销过高，优先排查内存泄漏和大对象。";
      case HEALTHY -> "最近 2 分钟没有信号越过阈值。";
      case UNKNOWN -> {
        var causes = LiveCause.matching(abnormal);
        if (causes.size() > 1) yield "同时出现几类异常：" +
          causes.stream().map(LiveCause::title).collect(Collectors.joining("、")) + "，看不出是谁引起的，请分别排查。";
        if (!breaches.isEmpty()) yield "有信号越界，但找不到对应的原因，请人工排查。";
        yield signals.containsKey("request_rate") && signals.get("request_rate").path("value").isNumber() && value(signals, "request_rate") == 0
          ? "最近 2 分钟没有收到请求，错误率和耗时无法计算。如果这个时段本来应该有流量，请检查网关、注册中心和上游服务。"
          : "关键信号没有数据，无法判断服务状态，请检查指标采集。";
      }
    };
  }

  /** 一半以上的连接借出后不归还，已经不是突发流量能解释的。 */
  private static boolean leaking(Map<String, JsonNode> signals) {
    long held = Math.round(value(signals, "pool_unreturned"));
    return held >= 1 && held * 2 >= value(signals, "pool_max");
  }

  private static Map<String, JsonNode> signals(JsonNode snapshot) {
    var result = new LinkedHashMap<String, JsonNode>();
    snapshot.path("signals").forEach(s -> result.put(s.path("id").asText(), s));
    return result;
  }

  private static double value(Map<String, JsonNode> signals, String id) {
    return signals.containsKey(id) ? signals.get(id).path("value").asDouble() : 0;
  }

  static String describe(JsonNode s) {
    if (s.path("id").asText().equals("up")) return s.path("value").asDouble() > 0 ? "实例都可达" : "至少一个实例不可达";
    String earlier = s.path("earlier").isNumber() ? "，1 小时前 " + format(s, "earlier") : "";
    return s.path("title").asText() + " " + format(s, "value") + "（阈值 " + format(s, "threshold") + earlier + "）";
  }

  /** 同一来源的多项异常合并成一条，最多列 3 个来源；完整列表在证据里。 */
  private static List<String> sources(JsonNode snapshot, Map<String, JsonNode> signals, Set<String> abnormal) {
    var merged = new LinkedHashMap<String, List<String>>();
    for (var h : snapshot.path("hotspots")) {
      String id = h.path("signal").asText();
      var signal = signals.get(id);
      if (signal == null || !abnormal.contains(id)) continue;
      String value = number(h.path("value").asDouble(), signal.path("unit").asText());
      merged
        .computeIfAbsent(h.path("by").asText() + " " + h.path("name").asText(), k -> new ArrayList<>())
        .add(id.equals("up") ? value : signal.path("title").asText() + " " + value);
    }
    return merged.entrySet().stream().limit(3).map(e -> e.getKey() + "（" + String.join("、", e.getValue()) + "）").toList();
  }

  private static List<String> changes(JsonNode snapshot, Map<String, JsonNode> signals) {
    var facts = new ArrayList<String>();
    var starts = signals.get("recent_starts");
    if (starts != null && starts.path("value").asDouble() > 0) facts.add(
      "有 " + format(starts, "value") + "实例在 30 分钟内启动过，请核对是否与发布或重启有关"
    );
    var instances = signals.get("instances");
    if (instances != null && instances.path("earlier").isNumber() && !instances.path("earlier").equals(instances.path("value"))) {
      facts.add("实例数从 " + format(instances, "earlier") + "变为 " + format(instances, "value"));
    }
    for (String id : strings(snapshot.path("rising"))) {
      if (id.equals("recent_starts") || !signals.containsKey(id)) continue;
      var s = signals.get(id);
      facts.add(s.path("title").asText() + " " + format(s, "value") + "，1 小时前 " + format(s, "earlier"));
    }
    return facts;
  }

  private static String errors(JsonNode logs) {
    // 没有配置、读不到或没有内容时要说明原因，不能写成“没有 ERROR”。
    if (logs.path("scannedLines").asInt() == 0) return "日志：" + logs.path("note").asText() + "。";
    var top = currentError(logs);
    if (top.isMissingNode()) return "日志：最近 2 分钟没有 ERROR。";
    String since = "";
    if (top.path("firstSeen").isTextual()) {
      var first = local(top, "firstSeen");
      var from = local(logs, "coveredFrom");
      var covered = Duration.between(from, ZonedDateTime.now());
      // 日志一开始就有的错误，看不出最早什么时候出现，也不能说中间没有停过。
      boolean whole = Duration.between(from, first).compareTo(covered.dividedBy(10)) < 0;
      since = whole ? "，" + Math.max(1, covered.toMinutes()) + " 分钟前就已出现" : "，" + first.format(CLOCK) + " 首次出现";
    }
    String location = top.path("location").asText("");
    return "最近 2 分钟最多的错误（" + top.path("recent").asInt() + " 次" + since + "）：" + cut(top.path("message").asText(), 300) +
      (location.isEmpty() ? "" : "\n代码位置：" + location);
  }

  /** 只取仍在发生的错误；15 分钟窗口里可能还有上一次故障留下的日志。 */
  static JsonNode currentError(JsonNode logs) {
    var top = logs.path("topErrors").path(0);
    return top.path("recent").asInt() > 0 ? top : com.fasterxml.jackson.databind.node.MissingNode.getInstance();
  }

  private static void add(List<String> lines, String label, List<String> facts) {
    if (!facts.isEmpty()) lines.add(label + String.join("；", facts) + "。");
  }

  private static ZonedDateTime local(JsonNode node, String field) {
    return Instant.parse(node.path(field).asText()).atZone(ZoneId.systemDefault());
  }

  private static String format(JsonNode signal, String field) {
    return number(signal.path(field).asDouble(), signal.path("unit").asText());
  }

  static String number(double value, String unit) {
    if (unit.equals("0/1")) return value > 0 ? "可达" : "不可达";
    if (unit.equals("ratio")) return String.format(Locale.ROOT, "%.1f%%", value * 100);
    return String.format(Locale.ROOT, value < 10 && value != Math.rint(value) ? "%.1f %s" : "%.0f %s", value, unit);
  }

  private static String cut(String text, int limit) {
    return text.length() <= limit ? text : text.substring(0, limit);
  }

  private static Set<String> strings(JsonNode array) {
    var result = new TreeSet<String>();
    array.forEach(n -> result.add(n.asText()));
    return result;
  }

  /** 规则只看每种查询的第一份结果；接手模型的调查时，模型多查的证据不算规则的依据。 */
  private static List<String> used(List<Investigation.Evidence> evidence) {
    return Stream.of("get_service_signals", "query_service_logs", "search_runbooks", "search_past_incidents")
      .flatMap(tool -> evidence.stream().filter(e -> e.tool().equals(tool)).limit(1))
      .map(Investigation.Evidence::id)
      .toList();
  }

  static JsonNode find(List<Investigation.Evidence> evidence, String tool) {
    return evidence.stream().filter(e -> e.tool().equals(tool)).findFirst().map(Investigation.Evidence::data).orElse(null);
  }

  private Turn call(String name, Object arguments, String note) {
    var call = new AssistantMessage.ToolCall(UUID.randomUUID().toString(), "function", name, json.valueToTree(arguments).toString());
    return new Turn(AssistantMessage.builder().content(note).toolCalls(List.of(call)).build(), 0, 0);
  }
}
