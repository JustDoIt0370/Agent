package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.telemetry.PrometheusService;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 模拟 Prometheus HTTP 接口：按表达式中的特征返回数值，未设置的信号返回空结果。 */
final class LiveFixture implements AutoCloseable {

  /** 每个信号在表达式中的特征，按顺序匹配：前三个的指标也出现在后面的信号里。请求速率没有独有的指标名，单独判断。 */
  private static final List<Map.Entry<String, String>> MARKERS = List.of(
    Map.entry("pool_disconnected", "hikaricp_connections{"),
    Map.entry("pool_unreturned", "clamp_min("),
    Map.entry("instances", "count(up{"),
    Map.entry("up", "up{"),
    Map.entry("recent_starts", "process_start_time_seconds"),
    Map.entry("error_ratio", "status=~\"5..\""),
    Map.entry("mean_latency_ms", "http_server_requests_seconds_sum"),
    Map.entry("pool_active", "hikaricp_connections_active"),
    Map.entry("pool_max", "hikaricp_connections_max"),
    Map.entry("pool_pending", "hikaricp_connections_pending"),
    Map.entry("pool_timeouts", "hikaricp_connections_timeout_total"),
    Map.entry("connection_hold_ms", "hikaricp_connections_usage_seconds_sum"),
    Map.entry("downstream_mean_ms", "http_client_requests_seconds_sum"),
    Map.entry("downstream_error_ratio", "outcome=~"),
    Map.entry("cpu_usage", "system_cpu_usage"),
    Map.entry("process_cpu", "process_cpu_usage"),
    Map.entry("heap_after_gc", "jvm_memory_usage_after_gc"),
    Map.entry("gc_overhead", "jvm_gc_overhead")
  );
  private static final String RATE = "sum(rate(http_server_requests_seconds_count";
  private static final Pattern GROUP = Pattern.compile(" by \\(([^)]*)\\)");

  /** 一个来源的数值；labels 的键决定它属于哪种拆分。 */
  record Source(Map<String, String> labels, double value) {}

  static final double PER_SECOND = 2;

  static {
    // JDK 自带的 HTTP 服务默认合并小包，每次请求会多等约 40 毫秒。
    System.setProperty("sun.net.httpserver.nodelay", "true");
  }

  final HttpServer server;
  final Map<String, Double> values = new ConcurrentHashMap<>();
  /** 1 小时前的数值；没有设置就是当时没有数据。 */
  final Map<String, Double> earlier = new ConcurrentHashMap<>();
  final Map<String, List<Source>> sources = new ConcurrentHashMap<>();
  final List<String> queries = Collections.synchronizedList(new ArrayList<>());
  volatile boolean broken;

  LiveFixture() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/v1/", exchange -> {
      var parameters = parameters(exchange.getRequestURI().getRawQuery());
      boolean range = exchange.getRequestURI().getPath().endsWith("query_range");
      String expression = parameters.get("query");
      queries.add(expression);
      String result = range ? range(expression, parameters) : split(expression);
      byte[] body = ("{\"status\":\"success\",\"data\":{\"resultType\":\"" + (range ? "matrix" : "vector") + "\",\"result\":[" +
        result + "]}}").getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(broken ? 503 : 200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    healthy();
  }

  private String range(String expression, Map<String, String> parameters) {
    String id = signal(expression);
    var points = new ArrayList<String>();
    if (earlier.containsKey(id)) points.add("[" + parameters.get("start") + ",\"" + earlier.get(id) + "\"]");
    if (values.containsKey(id)) points.add("[" + parameters.get("end") + ",\"" + values.get(id) + "\"]");
    return points.isEmpty() ? "" : "{\"metric\":{},\"values\":[" + String.join(",", points) + "]}";
  }

  private String split(String expression) {
    var group = GROUP.matcher(expression);
    if (!group.find()) return "";
    var wanted = Set.of(group.group(1).split(","));
    // 请求量查询只有分母，没有相除。
    boolean volume = expression.startsWith("sum by") && !expression.contains("/ sum by");
    return sources
      .getOrDefault(signal(expression), List.of())
      .stream()
      .filter(s -> s.labels().keySet().equals(wanted))
      .map(s -> "{\"metric\":" + new ObjectMapper().valueToTree(s.labels()) + ",\"value\":[1,\"" + (volume ? PER_SECOND : s.value()) + "\"]}")
      .collect(Collectors.joining(","));
  }

  private static String signal(String expression) {
    return MARKERS.stream()
      .filter(e -> expression.contains(e.getValue()))
      .map(Map.Entry::getKey)
      .findFirst()
      .orElse(expression.startsWith(RATE) ? "request_rate" : "");
  }

  private static Map<String, String> parameters(String raw) {
    var result = new HashMap<String, String>();
    for (String pair : raw.split("&")) {
      var parts = pair.split("=", 2);
      result.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
    }
    return result;
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  SignalReader reader() {
    return new SignalReader(new PrometheusService(new ObjectMapper().findAndRegisterModules(), null, url(), "", ""));
  }

  void healthy() {
    values.clear();
    earlier.clear();
    sources.clear();
    MARKERS.forEach(m -> values.put(m.getKey(), 0.0));
    values.putAll(Map.of("up", 1.0, "instances", 1.0, "request_rate", 5.0));
  }

  /** 每次都是一个新的空数据库。 */
  static DocumentStore store() {
    var database = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
    return new DocumentStore(new JdbcTemplate(database), new ObjectMapper().findAndRegisterModules());
  }

  /** 没有配置向量模型，检索只用关键词。 */
  static Embeddings keywordsOnly() {
    return new Embeddings(new EmbeddingSettings("", "", "", 0), null);
  }

  static LiveSettings settings(LiveSettings.Service... services) {
    return new LiveSettings(List.of(services), "", "", "", null, null, "", "", null);
  }

  static LiveSettings.Service service(String logFile) {
    return new LiveSettings.Service("shop", "shop-job", logFile, "", "", null);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
