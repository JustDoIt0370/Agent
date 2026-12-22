package dev.portfolio.opspilot.agent;

import java.util.List;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

public final class ToolCatalog {

  private ToolCatalog() {}

  public static final List<ToolCallback> TOOLS = List.of(
    definition(
      "get_thread_dump",
      "读取当前 JVM 的堆内存、线程状态、死锁检测和至多 20 个线程的有限栈帧。包含工作台与实验室；瞬时 WAITING 不等于死锁。排查线程或连接等待时使用。",
      "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"
    ),
    definition(
      "get_metrics",
      "查询当前授权故障窗口的真实请求指标、连接池状态和可查询 traceId。请首先调用。",
      "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"
    ),
    definition(
      "query_logs",
      "查询当前窗口最近的请求日志，返回实际错误代码及 traceId。",
      "{\"type\":\"object\",\"properties\":{\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":20}}," +
        "\"required\":[\"limit\"],\"additionalProperties\":false}"
    ),
    definition(
      "get_trace",
      "根据已观察到的 traceId 查询 JDBC、连接等待和下游 HTTP span。",
      "{\"type\":\"object\",\"properties\":{\"traceId\":{\"type\":\"string\"}},\"required\":[\"traceId\"],\"additionalProperties\":false}"
    ),
    definition(
      "get_recent_changes",
      "查询当前窗口的配置变更事实，变更本身不等于故障原因。",
      "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"
    ),
    definition(
      "search_runbooks",
      "按故障线索检索本地版本化 Runbook。返回排查步骤、动作及风险。",
      "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"maxLength\":200}}," +
        "\"required\":[\"query\"],\"additionalProperties\":false}"
    ),
    definition(
      "finish_diagnosis",
      "提交诊断，不执行修复。UNKNOWN/NONE 转人工只需真实指标和调用链证据，runbookId 可省略或填 NONE，不要求检索手册。其他分类仍需至少三项证据，含指标、日志或调用链及所选 Runbook。",
      """
      {"type":"object","properties":{
        "causeCode":{"type":"string","enum":["SLOW_SQL","POOL_EXHAUSTION","DOWNSTREAM_TIMEOUT","HEALTHY","UNKNOWN"]},
        "summary":{"type":"string","maxLength":2000},"confidence":{"type":"number","minimum":0,"maximum":1},
        "evidenceIds":{"type":"array","items":{"type":"string"},"minItems":2},
        "runbookId":{"type":"string"},
        "actionKey":{"type":"string","enum":["RESET_SQL_DELAY","RELEASE_POOL_HOLDERS","RESET_PARTNER_LATENCY","NONE"]}},
        "required":["causeCode","summary","confidence","evidenceIds","actionKey"],"additionalProperties":false}
      """
    )
  );

  /** 只有名称、说明和 schema 的工具声明；实际执行由 {@link InvestigationScope} 负责。 */
  public static ToolCallback definition(String name, String description, String schema) {
    var definition = ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
    return new ToolCallback() {
      @Override
      public ToolDefinition getToolDefinition() {
        return definition;
      }

      @Override
      public String call(String input) {
        throw new IllegalStateException("工具必须通过受控执行器调用");
      }
    };
  }
}
