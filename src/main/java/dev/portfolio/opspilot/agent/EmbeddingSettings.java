package dev.portfolio.opspilot.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 向量模型的配置，前缀 {@code embedding}；不填 model 时检索只用关键词。
 *
 * @param baseUrl 不填时，地址和密钥都沿用对话模型的
 * @param minSimilarity 相似度低于它就当作不相关。不同模型的数值差别很大，换模型后用 {@code --eval-search} 重新确定
 */
@ConfigurationProperties("embedding")
public record EmbeddingSettings(String baseUrl, String apiKey, String model, double minSimilarity) {
  public EmbeddingSettings {
    baseUrl = baseUrl == null ? "" : baseUrl.strip();
    apiKey = apiKey == null ? "" : apiKey.strip();
    model = model == null ? "" : model.strip();
    if (minSimilarity < 0 || minSimilarity > 1) throw new IllegalArgumentException("embedding.min-similarity 必须介于 0–1");
  }

  /** 填了自己的地址就必须用自己的密钥：对话模型的密钥不能发给另一家服务。 */
  EmbeddingSettings orSameAs(AgentSettings agent) {
    if (model.isEmpty() || !baseUrl.isEmpty()) return this;
    if (!agent.liveAvailable()) throw new IllegalArgumentException("填写了 EMBEDDING_MODEL，还需要 EMBEDDING_BASE_URL，或者先配置对话模型");
    return new EmbeddingSettings(agent.baseUrl(), agent.apiKey(), model, minSimilarity);
  }

  public boolean configured() {
    return !model.isEmpty();
  }
}
