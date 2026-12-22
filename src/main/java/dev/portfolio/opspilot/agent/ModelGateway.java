package dev.portfolio.opspilot.agent;

import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.ToolCallback;

public interface ModelGateway {
  record Turn(AssistantMessage message, int inputTokens, int outputTokens, boolean usageKnown) {
    public Turn(AssistantMessage message, int inputTokens, int outputTokens) {
      this(message, inputTokens, outputTokens, true);
    }
  }

  Turn next(List<Message> messages, List<Investigation.Evidence> evidence);

  /** 带工具清单的入口，由循环调用；只有真实模型需要把清单发给供应商，其余实现沿用两参数版本。 */
  default Turn next(List<Message> messages, List<Investigation.Evidence> evidence, List<ToolCallback> tools) {
    return next(messages, evidence);
  }
}
