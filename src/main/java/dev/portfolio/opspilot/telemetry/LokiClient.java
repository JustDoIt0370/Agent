package dev.portfolio.opspilot.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 从 Grafana Loki 读取一个服务最近的日志。查询语句只来自部署者的服务清单，不接受页面或模型输入。 */
@Component
public class LokiClient implements AutoCloseable {

  public record Line(Instant timestamp, String text) {}

  /**
   * @param streams 每条日志流（通常是一个实例）的日志，按时间先后排列；分开返回，不同实例的堆栈才不会混在一起
   * @param truncated 日志太多，只读到了较近的一部分
   */
  public record Logs(List<List<Line>> streams, boolean truncated) {}

  private static final int MAX_BYTES = 16 * 1024 * 1024;
  private static final int PAGE_BYTES = 4 * 1024 * 1024;
  /** Loki 默认每次最多返回 5000 条。 */
  private static final int PAGE_ENTRIES = 5000;
  private static final int PAGES = 8;
  private static final Duration BUDGET = Duration.ofSeconds(8);

  private final ObjectMapper json;
  private final Endpoint endpoint;
  private final String tenant;
  private final HttpClient client = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(3))
    .followRedirects(HttpClient.Redirect.NEVER)
    .build();

  public LokiClient(
    ObjectMapper json,
    @Value("${telemetry.loki.base-url:}") String base,
    @Value("${telemetry.loki.bearer-token:}") String token,
    @Value("${telemetry.loki.tenant:}") String tenant
  ) {
    this.json = json;
    this.endpoint = new Endpoint("Loki", base, token);
    this.tenant = tenant.strip();
  }

  /** 从最近的日志往前读，直到 since，或达到条数、大小、时间的上限。 */
  public Logs read(String query, Instant since, Instant until) throws IOException {
    if (!endpoint.configured()) throw new IOException("读取 Loki 日志需要先填写 LOKI_BASE_URL");
    var streams = new LinkedHashMap<String, List<Line>>();
    var deadline = Instant.now().plus(BUDGET);
    long end = nanos(until);
    int limit = 500;
    int bytes = 0;
    for (int page = 1; ; page++) {
      byte[] body = fetch(query, nanos(since), end, limit);
      long earliest = end;
      int count = 0;
      for (var stream : parse(body)) {
        var lines = streams.computeIfAbsent(stream.path("stream").toString(), key -> new ArrayList<>());
        for (var value : stream.path("values")) {
          long time = value.path(0).asLong();
          lines.add(new Line(Instant.ofEpochSecond(0, time), value.path(1).asText()));
          earliest = Math.min(earliest, time);
          count++;
        }
      }
      bytes += body.length;
      boolean complete = count < limit;
      if (complete || page == PAGES || bytes >= MAX_BYTES || Instant.now().isAfter(deadline)) {
        return new Logs(streams.values().stream().map(LokiClient::ordered).toList(), !complete);
      }
      // 一页可能在同一时刻的几条日志中间截断：去掉这一时刻的，下一页连同它一起重新读。整页都是同一时刻时读不全，直接往前。
      if (earliest < end - 1) {
        var cut = Instant.ofEpochSecond(0, earliest);
        streams.values().forEach(lines -> lines.removeIf(line -> line.timestamp().equals(cut)));
        end = earliest + 1;
      } else {
        end = earliest;
      }
      // 第一次少读一些，按每条日志的平均大小决定之后每次读多少。
      limit = Math.clamp((long) PAGE_BYTES * count / body.length, 100, PAGE_ENTRIES);
    }
  }

  /** 返回时最近的在前；同一条流可能被拆成几段返回，需要重新按时间排序，时间相同的保持写入顺序。 */
  private static List<Line> ordered(List<Line> newestFirst) {
    return newestFirst.reversed().stream().sorted(Comparator.comparing(Line::timestamp)).toList();
  }

  private byte[] fetch(String query, long start, long end, int limit) throws IOException {
    var request = endpoint
      .get(
        "/loki/api/v1/query_range?direction=backward&start=" + start + "&end=" + end + "&limit=" + limit +
        "&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
      )
      .timeout(Duration.ofSeconds(5))
      // Loki 3 会给每行日志标上级别并据此拆分日志流；让它只按原始标签返回，错误和它的堆栈才在同一条流里。
      .header("X-Loki-Response-Encoding-Flags", "categorize-labels");
    if (!tenant.isEmpty()) request.header("X-Scope-OrgID", tenant);
    HttpResponse<byte[]> response;
    try {
      response = client.send(request.build(), info -> new BoundedBody(MAX_BYTES));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("读取 Loki 日志被中断");
    } catch (HttpTimeoutException e) {
      throw new IOException("Loki 超过 5 秒没有返回日志");
    } catch (IOException e) {
      throw new IOException("无法读取 Loki 日志，请检查 LOKI_BASE_URL 和网络");
    }
    if (response.statusCode() != 200) throw new IOException(
      "Loki 返回 HTTP " + response.statusCode() + "，请检查地址、认证、租户和 log-query"
    );
    return response.body();
  }

  private JsonNode parse(byte[] body) throws IOException {
    try {
      var data = json.readTree(body).path("data");
      if (data.path("resultType").asText().equals("streams")) return data.path("result");
    } catch (IOException e) {
      // 不是 JSON，与类型不符时的处理相同。
    }
    throw new IOException("Loki 没有返回日志，请确认 log-query 是日志查询");
  }

  private static long nanos(Instant instant) {
    return instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
  }

  @Override
  public void close() {
    ResourceShutdown.stop(client);
  }
}
