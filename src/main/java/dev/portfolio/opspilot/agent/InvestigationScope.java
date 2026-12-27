package dev.portfolio.opspilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;

/**
 * 一次调查的边界：可以用哪些只读工具、怎样取证、什么样的结论算合格。每次调查一个实例。
 *
 * <p>{@link AgentLoop} 只负责轮次、预算和消息协议，不关心数据来自哪里。目前有两种实现：
 * <ul>
 *   <li>{@link LabScope}：自带的故障实验室。</li>
 *   <li>{@code live.LiveScope}：真实服务，数据来自 Prometheus 与应用日志。</li>
 * </ul>
 */
public interface InvestigationScope {
  /** 提示词版本，随调查留档。 */
  String promptVersion();

  String systemPrompt();

  String userMessage(String question);

  List<ToolCallback> tools();

  /** 等待取证条件就绪；条件不满足时抛出异常并结束调查。 */
  default void awaitReady() throws InterruptedException {}

  /** 每轮和每次工具调用前后检查：调查对象是否仍然有效。 */
  default void requireActive() {}

  /** 每次调查必做的查询：由程序直接执行，结果附在问题后面，模型不必为此多花一轮；不计入轮次和工具预算。 */
  default List<AssistantMessage.ToolCall> openingCalls() {
    return List.of();
  }

  /** 单次工具结果返回给模型的最大字符数；完整结果始终留档。 */
  default int outputLimit() {
    return ToolOutput.LIMIT;
  }

  JsonNode execute(String tool, JsonNode args, List<Investigation.Evidence> evidence);

  /** 校验 finish_diagnosis 的参数；不合格时抛出 IllegalArgumentException，原因会回传给模型。 */
  Investigation.Diagnosis validateDiagnosis(JsonNode args, List<Investigation.Evidence> evidence);
}
