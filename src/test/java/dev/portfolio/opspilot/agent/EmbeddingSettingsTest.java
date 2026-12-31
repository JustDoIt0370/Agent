package dev.portfolio.opspilot.agent;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class EmbeddingSettingsTest {

  private final AgentSettings agent = new AgentSettings("chat-key", "https://chat.example", "chat", 8, 12, 60, 22, "");

  @Test
  void chatKeyIsNeverSentToAnotherProvider() {
    var same = new EmbeddingSettings("", "", "vector", 0.4).orSameAs(agent);
    assertThat(same.baseUrl()).isEqualTo("https://chat.example");
    assertThat(same.apiKey()).isEqualTo("chat-key");
    var other = new EmbeddingSettings("http://127.0.0.1:8401", "", "vector", 0.4).orSameAs(agent);
    assertThat(other.apiKey()).isEmpty();
    // 不用向量模型时，什么都不需要填。
    assertThat(new EmbeddingSettings(null, null, "", 0.4).orSameAs(agent).configured()).isFalse();
  }

  @Test
  void aModelWithoutAnyAddressFailsAtStartup() {
    var nothing = new AgentSettings("", "https://api.openai.com", "chat", 8, 12, 60, 22, "");
    assertThatThrownBy(() -> new EmbeddingSettings("", "", "vector", 0.4).orSameAs(nothing)).hasMessageContaining("EMBEDDING_BASE_URL");
    assertThatThrownBy(() -> new EmbeddingSettings("", "", "", 1.4)).hasMessageContaining("0–1");
  }
}
