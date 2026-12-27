package dev.portfolio.opspilot.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param timeoutSeconds 一次调查的总时间预算
 * @param roundTimeoutSeconds 等待单轮模型响应的上限；内网部署的模型较慢时与总预算一起调大
 */
@ConfigurationProperties("agent")
public record AgentSettings(
  String apiKey,
  String baseUrl,
  String model,
  int maxRounds,
  int maxToolCalls,
  int timeoutSeconds,
  int roundTimeoutSeconds,
  String extraBodyJson
) {
  public AgentSettings {
    if (roundTimeoutSeconds < 1 || timeoutSeconds < roundTimeoutSeconds || timeoutSeconds > 1800) throw new IllegalArgumentException(
      "agent.round-timeout-seconds 必须大于 0 且不超过 agent.timeout-seconds，后者最大 1800"
    );
  }

  public boolean liveAvailable() {
    return apiKey != null && !apiKey.isBlank();
  }
}
