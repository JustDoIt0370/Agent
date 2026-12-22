package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 模拟 Prometheus HTTP 接口：按表达式中的特征返回数值，未设置的信号返回空结果。 */
final class LiveFixture implements AutoCloseable {

  /** 每个信号在表达式中的唯一特征。 */
  private static final Map<String, String> MARKERS = Map.ofEntries(
    Map.entry("up", "min(up{"),
    Map.entry("error_ratio", "status=~\"5..\""),
    Map.entry("mean_latency_ms", "http_server_requests_seconds_sum"),
    Map.entry("pool_pending", "hikaricp_connections_pending"),
    Map.entry("pool_timeouts", "hikaricp_connections_timeout_total"),
    Map.entry("connection_hold_ms", "hikaricp_connections_usage_seconds_sum"),
    Map.entry("downstream_mean_ms", "http_client_requests_seconds_sum"),
    Map.entry("downstream_error_ratio", "outcome=~"),
    Map.entry("heap_after_gc", "jvm_memory_usage_after_gc"),
    Map.entry("gc_overhead", "jvm_gc_overhead")
  );

  final HttpServer server;
  final Map<String, Double> values = new ConcurrentHashMap<>();
  final List<String> queries = Collections.synchronizedList(new ArrayList<>());
  volatile boolean broken;

  LiveFixture() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/v1/query", exchange -> {
      String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
      queries.add(query);
      String result = MARKERS.entrySet()
        .stream()
        .filter(e -> query.contains(e.getValue()) && values.containsKey(e.getKey()))
        .findFirst()
        .map(e -> "{\"metric\":{},\"value\":[1,\"" + values.get(e.getKey()) + "\"]}")
        .orElse("");
      byte[] body = ("{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[" + result + "]}}").getBytes(
        StandardCharsets.UTF_8
      );
      exchange.sendResponseHeaders(broken ? 503 : 200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    healthy();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void healthy() {
    values.clear();
    MARKERS.keySet().forEach(k -> values.put(k, k.equals("up") ? 1.0 : 0.0));
  }

  static LiveSettings settings(LiveSettings.Service... services) {
    return new LiveSettings(List.of(services), "", "", "", null);
  }

  static LiveSettings.Service service(String logFile) {
    return new LiveSettings.Service("shop", "shop-job", logFile, "", null);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
