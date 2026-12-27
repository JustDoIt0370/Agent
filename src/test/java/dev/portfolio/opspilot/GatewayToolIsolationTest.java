package dev.portfolio.opspilot;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.portfolio.opspilot.agent.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

class GatewayToolIsolationTest {

  @Test
  void sendsCoreToolsWithoutAutomaticExecution() throws Exception {
    var json = new ObjectMapper();
    var requests = new CopyOnWriteArrayList<JsonNode>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/chat/completions", exchange -> {
      try {
        var body = json.readTree(exchange.getRequestBody());
        requests.add(body);
        String name = body.path("tools").get(0).path("function").path("name").asText();
        String arguments = "{}";
        var response = Map.of(
          "id",
          "test-call",
          "object",
          "chat.completion",
          "created",
          1,
          "model",
          "test-model",
          "choices",
          List.of(
            Map.of(
              "index",
              0,
              "message",
              Map.of(
                "role",
                "assistant",
                "content",
                "",
                "tool_calls",
                List.of(
                  Map.of("id", "call-1", "type", "function", "function", Map.of("name", name, "arguments", arguments))
                )
              ),
              "finish_reason",
              "tool_calls"
            )
          ),
          "usage",
          Map.of("prompt_tokens", 10, "completion_tokens", 5, "total_tokens", 15)
        );
        var responseBody = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(response);
        if (requests.size() > 1) responseBody.remove("usage");
        byte[] bytes = json.writeValueAsBytes(responseBody);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      } finally {
        exchange.close();
      }
    });
    server.start();
    try {
      var settings = new AgentSettings(
        "fixture-key",
        "http://127.0.0.1:" + server.getAddress().getPort(),
        "test-model",
        8,
        12,
        60,
        22,
        "{\"enable_thinking\":false}"
      );
      try (var gateway = new SpringAiGateway(settings, json)) {
        var messages = List.<org.springframework.ai.chat.messages.Message>of(new UserMessage("protocol fixture"));
        assertThat(gateway.next(messages, List.of()).usageKnown()).isTrue();
        var lab = requests.getLast();
        assertThat(lab.path("tools")).hasSize(ToolCatalog.TOOLS.size());
        assertThat(lab.path("max_tokens").asInt()).isEqualTo(1800);
        assertThat(lab.path("enable_thinking").asBoolean(true)).isFalse();
        assertThat(requests).hasSize(1);
        assertThat(gateway.next(messages, List.of()).usageKnown()).isFalse();
      }
    } finally {
      server.stop(0);
    }
  }
}
