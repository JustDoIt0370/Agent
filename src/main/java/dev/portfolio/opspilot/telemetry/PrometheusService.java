package dev.portfolio.opspilot.telemetry;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class PrometheusService {

  public record Query(String id, String title, String unit, String expression) {}

  public record Snapshot(
    String id,
    Instant createdAt,
    String source,
    String sourceHost,
    String queryId,
    String title,
    String unit,
    String expression,
    String job,
    long start,
    long end,
    int step,
    String status,
    PrometheusClient.Result instant,
    PrometheusClient.Result range
  ) {}

  private final ObjectMapper json;
  private final DocumentStore store;
  private final PrometheusClient client;
  private final List<Query> queries;
  private final Semaphore lock = new Semaphore(1);

  public PrometheusService(
    ObjectMapper json,
    DocumentStore store,
    @Value("${telemetry.prometheus.base-url:}") String base,
    @Value("${telemetry.prometheus.bearer-token:}") String token,
    @Value("${telemetry.prometheus.queries-file:}") String queriesFile
  ) {
    this.json = json;
    this.store = store;
    this.client = new PrometheusClient(json, base, token);
    try {
      byte[] bytes;
      if (queriesFile.isBlank()) {
        try (var input = getClass().getResourceAsStream("/prometheus-queries.json")) {
          bytes = input.readNBytes(32769);
        }
      } else {
        try (var input = Files.newInputStream(Path.of(queriesFile))) {
          bytes = input.readNBytes(32769);
        }
      }
      if (bytes.length > 32768) throw new IllegalArgumentException();
      queries = List.of(json.readValue(bytes, Query[].class));
      var ids = new HashSet<String>();
      if (queries.isEmpty() || queries.size() > 12) throw new IllegalArgumentException();
      for (var query : queries) {
        if (
          query.id() == null ||
          !query.id().matches("[a-z][a-z0-9_]{0,31}") ||
          !ids.add(query.id()) ||
          query.title() == null ||
          query.title().length() > 100 ||
          query.unit() == null ||
          query.unit().length() > 20 ||
          query.expression() == null ||
          query.expression().length() > 2000 ||
          !query.expression().contains("{{job}}")
        ) throw new IllegalArgumentException();
      }
    } catch (Exception e) {
      client.close();
      throw new IllegalArgumentException(
        "Prometheus 查询配置无效：需要不超过 12 项的 JSON 数组及 {{job}} 占位符，配置内容不输出"
      );
    }
  }

  public Map<String, Object> status() {
    return Map.of(
      "configured",
      client.configured(),
      "source",
      "PROMETHEUS",
      "endpointHost",
      client.host(),
      "queries",
      queries,
      "limits",
      Map.of("series", 20, "pointsPerSeries", 61, "timeoutSeconds", 5),
      "readOnly",
      true
    );
  }

  public boolean configured() {
    return client.configured();
  }

  /** 供真实服务诊断使用；表达式只来自代码内置的信号清单，不接受页面或模型输入。 */
  public PrometheusClient.Result instant(String expression) {
    long now = Instant.now().getEpochSecond();
    return client.query(expression, now, now, 15, false);
  }

  public PrometheusClient.Result range(String expression, int minutes) {
    long end = Instant.now().getEpochSecond();
    return client.query(expression, end - minutes * 60L, end, Math.max(15, minutes), true);
  }

  public Snapshot capture(String id, String job, int minutes) {
    if (!client.configured()) throw new IllegalStateException("请在 .env.local 中设置 PROMETHEUS_BASE_URL 并重启");
    if (
      job == null ||
      job.isBlank() ||
      job.length() > 128 ||
      job.chars().anyMatch(Character::isISOControl) ||
      !Set.of(5, 15, 30, 60).contains(minutes)
    ) throw new IllegalArgumentException("job 必须为 1–128 个字符；时间范围只能为 5、15、30 或 60 分钟");
    var query = queries
      .stream()
      .filter(q -> q.id().equals(id))
      .findFirst()
      .orElseThrow(() -> new IllegalArgumentException("查询不在本地配置清单中"));
    if (!lock.tryAcquire()) throw new IllegalStateException("正在采集外部指标，请等待完成");
    try {
      String expression = query.expression().replace("{{job}}", json.writeValueAsString(job));
      long end = Instant.now().getEpochSecond(),
        start = end - minutes * 60L;
      int step = Math.max(15, minutes);
      var instant = client.query(expression, start, end, step, false);
      var range = client.query(expression, start, end, step, true);
      String state =
        instant.status().equals("ERROR") && range.status().equals("ERROR")
          ? "FAILED"
          : instant.status().equals("ERROR") || range.status().equals("ERROR")
            ? "PARTIAL"
            : instant.status().equals("EMPTY") && range.status().equals("EMPTY")
              ? "NO_DATA"
              : "COMPLETE";
      var snapshot = new Snapshot(
        UUID.randomUUID().toString(),
        Instant.now(),
        "PROMETHEUS",
        client.host(),
        id,
        query.title(),
        query.unit(),
        expression,
        job,
        start,
        end,
        step,
        state,
        instant,
        range
      );
      store.save("telemetry", snapshot.id(), snapshot);
      return snapshot;
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalArgumentException("job 无法编码");
    } finally {
      lock.release();
    }
  }

  public Snapshot get(String id) {
    return store.get("telemetry", id, Snapshot.class);
  }

  public List<Map<String, Object>> history() {
    return store
      .list("telemetry", Snapshot.class)
      .stream()
      .map(s ->
        Map.<String, Object>of(
          "id",
          s.id(),
          "createdAt",
          s.createdAt(),
          "sourceHost",
          s.sourceHost(),
          "title",
          s.title(),
          "job",
          s.job(),
          "status",
          s.status()
        )
      )
      .toList();
  }

  @jakarta.annotation.PreDestroy
  public void close() {
    client.close();
  }
}
