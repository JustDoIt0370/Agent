package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.LocalTimestamp;
import java.util.*;
import java.util.stream.Collectors;
import org.springaicommunity.mcp.annotation.*;
import org.springaicommunity.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.stereotype.Component;

/**
 * 通过 MCP 协议提供给 Claude Code、Cursor 等 AI 工具的查询，地址是 /mcp，全部只读。
 *
 * <p>在编辑器里问“order-service 为什么报错”，AI 工具就能从这里取得线上的信号、日志和出错的代码位置，再对照本地源码。
 * 查询与模型诊断共用 {@link LiveScope}；诊断固定用规则，因为提问的一方自己就是模型。
 */
@Component
public class LiveMcpTools {

  private static final String SERVICE = "服务名，用 list_services 查看";
  private static final int INCIDENTS = 20;

  /** abnormal 是越过阈值的信号；读取失败时 state 说明原因。 */
  record ServiceState(String service, String owner, boolean logs, String state, List<String> abnormal) {}

  record Incident(String service, String alert, String summary, String status, String startsAt, String cause, String conclusion) {}

  /** page 是查看完整证据的页面地址。 */
  record Conclusion(String service, String cause, String conclusion, List<CauseCheck.Item> checks, String page) {}

  private final LiveSettings settings;
  private final SignalReader signals;
  private final LiveScopes scopes;
  private final LiveRunbooks runbooks;
  private final LiveDesk desk;
  private final ObjectMapper json;

  public LiveMcpTools(
    LiveSettings settings,
    SignalReader signals,
    LiveScopes scopes,
    LiveRunbooks runbooks,
    LiveDesk desk,
    ObjectMapper json
  ) {
    this.settings = settings;
    this.signals = signals;
    this.scopes = scopes;
    this.runbooks = runbooks;
    this.desk = desk;
    this.json = json;
  }

  @McpTool(
    name = "list_services",
    description = "列出已接入的 Java 服务、负责人，以及最近 2 分钟有没有异常。不知道服务名时先调用它。",
    annotations = @McpAnnotations(title = "列出服务", readOnlyHint = true, openWorldHint = false)
  )
  public String services() {
    return text(settings.services().stream().map(this::state).toList());
  }

  private ServiceState state(LiveSettings.Service service) {
    boolean logs = service.hasLogs();
    try {
      var snapshot = signals.recent(service);
      var abnormal = snapshot.signals().stream()
        .filter(s -> s.state() == SignalReader.State.BREACH)
        .map(s -> LiveRules.describe(json.valueToTree(s)))
        .toList();
      return new ServiceState(service.name(), service.owner(), logs, abnormal.isEmpty() ? "没有越界信号" : "有异常", abnormal);
    } catch (IllegalStateException e) {
      return new ServiceState(service.name(), service.owner(), logs, "读取失败：" + e.getMessage(), List.of());
    }
  }

  @McpTool(
    name = "diagnose_service",
    description = "诊断一个服务现在的问题：读取信号和日志，返回原因、依据、出错的代码位置和排查建议，并逐项说明每种原因为什么成立或被排除。" +
    "问“哪里出了问题”时先用它。只读取数据，不会修改服务；诊断记录会保存在 OpsPilot 的调查历史里。",
    annotations = @McpAnnotations(title = "诊断服务", destructiveHint = false, openWorldHint = false)
  )
  public String diagnose(@McpToolParam(description = SERVICE) String service) {
    var run = desk.diagnose(known(service), "AI 工具通过 MCP 发起的诊断");
    if (run.diagnosis() == null) throw new IllegalStateException("诊断没有完成：" + run.error());
    return text(new Conclusion(
      service,
      IncidentReviews.title(run.diagnosis().causeCode()),
      run.diagnosis().summary(),
      CauseCheck.of(run.evidence()),
      settings.publicUrl() + "/#console?run=" + run.id()
    ));
  }

  @McpTool(
    name = "get_service_signals",
    description = "读取一个服务最近 2 分钟的错误率、耗时、连接池、下游、CPU 和 JVM 信号，标出越过阈值的项和主要来源（接口、下游或实例），并附 1 小时前的数值。",
    annotations = @McpAnnotations(title = "读取信号", readOnlyHint = true, openWorldHint = false)
  )
  public String signals(@McpToolParam(description = SERVICE) String service) {
    return query(service, "get_service_signals", Map.of());
  }

  @McpTool(
    name = "get_signal_trend",
    description = "读取一个信号的变化趋势，用来判断异常从什么时候开始、哪个信号先变化。没有数据的时刻为 null。",
    annotations = @McpAnnotations(title = "查看信号趋势", readOnlyHint = true, openWorldHint = false)
  )
  public String trend(
    @McpToolParam(description = SERVICE) String service,
    @McpToolParam(description = "信号编号，即 get_service_signals 返回的 id，例如 error_ratio") String signal,
    @McpToolParam(description = "最近多少分钟，只能是 15、30 或 60") Integer minutes
  ) {
    return query(service, "get_signal_trend", Map.of("signal", signal, "minutes", minutes));
  }

  @McpTool(
    name = "query_service_logs",
    description = "读取一个服务最近 15 分钟的日志：各级别条数、出现最多的错误（附抛出异常的代码位置）和样例。口令、令牌等敏感内容已经隐去。",
    annotations = @McpAnnotations(title = "查询日志", readOnlyHint = true, openWorldHint = false)
  )
  public String logs(
    @McpToolParam(description = SERVICE) String service,
    @McpToolParam(description = "只看包含这段文字的日志；不填就是全部", required = false) String keyword
  ) {
    return query(service, "query_service_logs", Map.of("keyword", keyword == null ? "" : keyword, "limit", 10));
  }

  @McpTool(
    name = "search_runbooks",
    description = "按现象或原因检索排查手册，返回排查步骤和处理建议。",
    annotations = @McpAnnotations(title = "检索排查手册", readOnlyHint = true, openWorldHint = false)
  )
  public String runbooks(@McpToolParam(description = "现象或原因，例如“连接池排队”") String query) {
    return text(runbooks.search(query));
  }

  @McpTool(
    name = "search_past_incidents",
    description = "检索一个服务过去经人工确认原因的故障：当时的现象、实际原因和处理方式。",
    annotations = @McpAnnotations(title = "检索历史故障", readOnlyHint = true, openWorldHint = false)
  )
  public String pastIncidents(
    @McpToolParam(description = SERVICE) String service,
    @McpToolParam(description = "现象或原因，例如“库存接口 503”") String query
  ) {
    return query(service, "search_past_incidents", Map.of("query", query));
  }

  @McpTool(
    name = "list_incidents",
    description = "列出最近 " + INCIDENTS + " 条告警：服务、告警内容、是否恢复，以及自动诊断的结论。",
    annotations = @McpAnnotations(title = "最近的告警", readOnlyHint = true, openWorldHint = false)
  )
  public String incidents() {
    return text(desk.incidents().stream().limit(INCIDENTS).map(this::incident).toList());
  }

  private Incident incident(LiveDesk.Incident item) {
    var diagnosis = desk.diagnosis(item);
    return new Incident(
      item.service(),
      item.alertName(),
      item.summary(),
      item.status().equals("FIRING") ? "告警中" : "已恢复",
      LocalTimestamp.of(item.startsAt()),
      diagnosis == null ? "还没有结论" : IncidentReviews.title(diagnosis.causeCode()),
      diagnosis == null ? "" : diagnosis.summary()
    );
  }

  /** 参数由 LiveScope 检查，出错时把原因返回给调用方。 */
  private String query(String service, String tool, Map<String, Object> args) {
    return scopes.open(known(service)).execute(tool, json.valueToTree(args), List.of()).toString();
  }

  /** 服务名写错时列出可用的名字，对方的模型可以自己改正。 */
  private String known(String service) {
    if (settings.find(service).isPresent()) return service;
    throw new IllegalArgumentException(
      "没有接入服务 " + service + "，已接入的有：" + settings.services().stream().map(LiveSettings.Service::name).collect(Collectors.joining("、"))
    );
  }

  private String text(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("结果无法转换成 JSON", e);
    }
  }
}
