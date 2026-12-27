package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;

/** 兼容 OpenAI 协议的模拟模型：按顺序返回预设的回复，并记录收到的请求。 */
final class ModelFixture implements AutoCloseable {

  final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  /** 依次返回的回复；用完后返回 HTTP 500。 */
  private final BlockingQueue<Map<String, Object>> replies = new LinkedBlockingQueue<>();
  /** 大于 0 时，回复之前一直等待，用来模拟较慢的模型。 */
  volatile CountDownLatch gate = new CountDownLatch(0);
  private final HttpServer server;

  ModelFixture() throws Exception {
    var json = new ObjectMapper();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
    server.createContext("/v1/chat/completions", exchange -> {
      requests.add(json.readTree(exchange.getRequestBody()));
      try {
        gate.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      var message = replies.poll();
      byte[] body = message == null ? new byte[0] : json.writeValueAsBytes(completion(message));
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(message == null ? 500 : 200, message == null ? -1 : body.length);
      if (message != null) exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
  }

  private static Map<String, Object> completion(Map<String, Object> message) {
    return Map.of(
      "id", "fixture", "object", "chat.completion", "created", 1, "model", "fixture",
      "choices", List.of(Map.of("index", 0, "message", message, "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")),
      "usage", Map.of("prompt_tokens", 100, "completion_tokens", 10, "total_tokens", 110)
    );
  }

  ModelFixture says(String text) {
    replies.add(Map.of("role", "assistant", "content", text));
    return this;
  }

  ModelFixture calls(String tool, String arguments) {
    var call = Map.of("id", "call-" + UUID.randomUUID(), "type", "function", "function", Map.of("name", tool, "arguments", arguments));
    replies.add(Map.of("role", "assistant", "content", "", "tool_calls", List.of(call)));
    return this;
  }

  void reset() {
    requests.clear();
    replies.clear();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
