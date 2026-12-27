package dev.portfolio.opspilot.agent;

import dev.portfolio.opspilot.runtime.ResourceShutdown;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.*;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 通过 Spring AI 调用兼容 OpenAI 协议的模型；MODEL 模式下由 {@link AgentLoop} 调用。
 *
 * <p>有意关闭的两处框架默认行为：
 * <ul>
 *   <li>{@code internalToolExecutionEnabled(false)}：工具由 AgentLoop 执行，以便统一校验并计入预算。</li>
 *   <li>{@code RetryTemplate maxAttempts(1)}：不做底层重试，避免重试耗时超出调查的总时间预算。</li>
 * </ul>
 */
@Component
public class SpringAiGateway implements ModelGateway, AutoCloseable {

  private final OpenAiChatModel model;
  private final HttpClient client;

  public SpringAiGateway(AgentSettings settings, com.fasterxml.jackson.databind.ObjectMapper json) {
    if (!settings.liveAvailable()) {
      model = null;
      client = null;
      return;
    }
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    var factory = new JdkClientHttpRequestFactory(client);
    // 至少 50 秒，留给连接检测；单轮等待上限更长时随之放宽。
    factory.setReadTimeout(Duration.ofSeconds(Math.max(50, settings.roundTimeoutSeconds())));
    var api = OpenAiApi.builder()
      .baseUrl(settings.baseUrl())
      .apiKey(settings.apiKey())
      .restClientBuilder(RestClient.builder().requestFactory(factory))
      .build();
    java.util.Map<String, Object> extra = java.util.Map.of();
    if (settings.extraBodyJson() != null && !settings.extraBodyJson().isBlank()) {
      try {
        if (
          settings.extraBodyJson().length() > 4096 || !json.readTree(settings.extraBodyJson()).isObject()
        ) throw new IllegalArgumentException();
        extra = json.readValue(
          settings.extraBodyJson(),
          new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {}
        );
        if (
          !java.util.Collections.disjoint(
            extra.keySet(),
            java.util.Set.of("model", "messages", "tools", "stream", "api_key")
          )
        ) throw new IllegalArgumentException();
      } catch (Exception e) {
        throw new IllegalArgumentException(
          "AGENT_EXTRA_BODY_JSON 必须是有效对象，且不能覆盖模型、消息、工具或密钥字段"
        );
      }
    }
    model = OpenAiChatModel.builder()
      .openAiApi(api)
      .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
      .defaultOptions(
        OpenAiChatOptions.builder()
          .model(settings.model())
          .temperature(0.1)
          .maxTokens(1800)
          .extraBody(extra)
          .internalToolExecutionEnabled(false)
          .build()
      )
      .build();
  }

  @Override
  public Turn next(List<Message> messages, List<Investigation.Evidence> evidence) {
    return next(messages, evidence, ToolCatalog.TOOLS);
  }

  @Override
  public Turn next(List<Message> messages, List<Investigation.Evidence> evidence, List<ToolCallback> tools) {
    if (model == null) throw new IllegalStateException("模型未配置，请设置 AGENT_API_KEY 后重启");
    var options = OpenAiChatOptions.builder().internalToolExecutionEnabled(false).toolCallbacks(tools);
    var response = model.call(new Prompt(messages, options.build()));
    if (response == null || response.getResult() == null) throw new IllegalStateException("模型返回空响应");
    var usage = response.getMetadata().getUsage();
    return new Turn(
      response.getResult().getOutput(),
      usage == null || usage.getPromptTokens() == null ? 0 : usage.getPromptTokens(),
      usage == null || usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens(),
      usage != null &&
        usage.getNativeUsage() instanceof OpenAiApi.Usage nativeUsage &&
        nativeUsage.promptTokens() != null &&
        nativeUsage.completionTokens() != null
    );
  }

  @jakarta.annotation.PreDestroy
  @Override
  public void close() {
    ResourceShutdown.stop(client);
  }
}
