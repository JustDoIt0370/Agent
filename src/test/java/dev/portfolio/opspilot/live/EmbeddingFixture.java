package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.portfolio.opspilot.agent.EmbeddingSettings;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** 兼容 OpenAI 协议的模拟向量模型：每个维度代表一个话题，提到其中任何一种说法，这一维就是 1。 */
final class EmbeddingFixture implements AutoCloseable {

  /** 每次请求包含的文字。 */
  final List<List<String>> requests = new CopyOnWriteArrayList<>();
  volatile boolean failing;
  private final List<List<String>> topics;
  private final HttpServer server;

  EmbeddingFixture(List<List<String>> topics) throws Exception {
    this.topics = topics;
    var json = new ObjectMapper();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/embeddings", exchange -> {
      var texts = new ArrayList<String>();
      json.readTree(exchange.getRequestBody()).path("input").forEach(t -> texts.add(t.asText()));
      requests.add(texts);
      var data = new ArrayList<Map<String, Object>>();
      for (int i = 0; i < texts.size(); i++) data.add(Map.of("object", "embedding", "index", i, "embedding", vector(texts.get(i))));
      byte[] body = json.writeValueAsBytes(
        Map.of("object", "list", "model", "fixture", "data", data, "usage", Map.of("prompt_tokens", 1, "total_tokens", 1))
      );
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(failing ? 500 : 200, failing ? -1 : body.length);
      if (!failing) exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
  }

  private float[] vector(String text) {
    var result = new float[topics.size() + 512];
    // 没有提到任何话题的文字各占一维，互相都不相似。
    result[topics.size() + Math.floorMod(text.hashCode(), 512)] = 0.1f;
    for (int i = 0; i < topics.size(); i++) if (topics.get(i).stream().anyMatch(text::contains)) result[i] = 1;
    return result;
  }

  EmbeddingSettings settings() {
    return new EmbeddingSettings("http://127.0.0.1:" + server.getAddress().getPort(), "", "fixture", 0.5);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
