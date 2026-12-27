package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** 代替钉钉、飞书和企业微信群机器人的本机服务，记录收到的消息。 */
final class RobotFixture implements AutoCloseable {

  record Received(Map<String, String> parameters, JsonNode body) {}

  final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
  /** 依次返回的 HTTP 状态码，用完后返回 200。 */
  final Queue<Integer> statuses = new ConcurrentLinkedQueue<>();
  volatile String reply = "{\"errcode\":0,\"errmsg\":\"ok\"}";
  private final HttpServer server;

  RobotFixture() throws Exception {
    var json = new ObjectMapper();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      var parameters = new HashMap<String, String>();
      for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
        var parts = pair.split("=", 2);
        parameters.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
      }
      received.add(new Received(parameters, json.readTree(exchange.getRequestBody())));
      byte[] body = reply.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(Objects.requireNonNullElse(statuses.poll(), 200), body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/send?access_token=robot-key";
  }

  Received next() throws InterruptedException {
    return Objects.requireNonNull(received.poll(5, TimeUnit.SECONDS), "没有收到消息");
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
