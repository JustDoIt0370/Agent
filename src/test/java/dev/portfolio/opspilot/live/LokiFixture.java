package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.portfolio.opspilot.telemetry.LokiClient;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/** 按 Loki 3 的行为模拟日志查询：只返回指定租户的日志，每次最多 5000 条，没有要求归类标签时按日志级别拆分日志流。 */
final class LokiFixture implements AutoCloseable {

  private record Line(String instance, long time, String text) {}

  private final HttpServer server;
  private final List<Line> lines = new ArrayList<>();
  final List<String> queries = Collections.synchronizedList(new ArrayList<>());

  LokiFixture() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/loki/api/v1/query_range", exchange -> {
      var headers = exchange.getRequestHeaders();
      var parameters = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(Collectors.toMap(pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
      queries.add(parameters.get("query"));
      boolean allowed = "shop".equals(headers.getFirst("X-Scope-OrgID")) && "Bearer loki-token".equals(headers.getFirst("Authorization"));
      byte[] body = allowed
        ? answer(parameters, "categorize-labels".equals(headers.getFirst("X-Loki-Response-Encoding-Flags")))
        : "no org id: loki-token".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(allowed ? 200 : 401, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
  }

  private byte[] answer(Map<String, String> parameters, boolean categorized) throws java.io.IOException {
    long start = Long.parseLong(parameters.get("start"));
    long end = Long.parseLong(parameters.get("end"));
    int limit = Integer.parseInt(parameters.get("limit"));
    if (limit > 5000 || !"backward".equals(parameters.get("direction"))) throw new IllegalArgumentException("limit or direction");
    var newest = lines
      .reversed()
      .stream()
      .filter(line -> line.time() >= start && line.time() < end)
      .sorted(Comparator.comparingLong(Line::time).reversed())
      .limit(limit)
      .toList();
    var streams = new LinkedHashMap<Map<String, String>, List<List<String>>>();
    for (var line : newest) {
      var labels = new TreeMap<>(Map.of("instance", line.instance()));
      if (!categorized) labels.put("detected_level", line.text().contains(" ERROR ") ? "error" : "unknown");
      streams.computeIfAbsent(labels, key -> new ArrayList<>()).add(List.of(Long.toString(line.time()), line.text()));
    }
    var result = streams.entrySet().stream().map(e -> Map.of("stream", e.getKey(), "values", e.getValue())).toList();
    return new ObjectMapper().writeValueAsBytes(Map.of("status", "success", "data", Map.of("resultType", "streams", "result", result)));
  }

  /** 逐行写入，就像没有配置多行合并的采集程序；同一批的时间依次加 1 纳秒。 */
  void push(String instance, Instant time, String text) {
    long nanos = time.getEpochSecond() * 1_000_000_000L + time.getNano();
    for (String line : text.split("\n")) lines.add(new Line(instance, nanos++, line));
  }

  /** 整段作为一条日志写入。 */
  void pushWhole(String instance, Instant time, String text) {
    lines.add(new Line(instance, time.getEpochSecond() * 1_000_000_000L + time.getNano(), text));
  }

  LokiClient client(String token) {
    return new LokiClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(), token, "shop");
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
