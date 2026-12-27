package dev.portfolio.opspilot.telemetry;

import com.fasterxml.jackson.databind.*;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Float-sample query adapter. No remote write, admin API, redirects, or caller-provided URL. */
public class PrometheusClient implements AutoCloseable {

  public record Point(double timestamp, Double value, String raw) {}

  public record Series(Map<String, String> labels, List<Point> points) {}

  public record Result(String status, List<Series> series, List<String> warnings, boolean truncated, String message) {}

  private final ObjectMapper json;
  private final Endpoint endpoint;
  private final HttpClient client = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(3))
    .followRedirects(HttpClient.Redirect.NEVER)
    .build();

  public PrometheusClient(ObjectMapper json, String base, String token) {
    this.json = json;
    this.endpoint = new Endpoint("Prometheus", base, token);
  }

  public boolean configured() {
    return endpoint.configured();
  }

  public String host() {
    return configured() ? URI.create(endpoint.base()).getHost() : "";
  }

  public Result query(String expression, long start, long end, int step, boolean range) {
    if (!configured()) throw new IllegalStateException("尚未配置 PROMETHEUS_BASE_URL");
    String parameters =
      "query=" +
      URLEncoder.encode(expression, StandardCharsets.UTF_8) +
      "&timeout=4s&limit=21" +
      (range ? "&start=" + start + "&end=" + end + "&step=" + step : "&time=" + end);
    var request = endpoint.get("/api/v1/" + (range ? "query_range" : "query") + "?" + parameters).timeout(Duration.ofSeconds(5));
    try {
      var response = client.send(request.build(), info -> new BoundedBody(1024 * 1024));
      if (response.statusCode() != 200) return error(
        "Prometheus 返回 HTTP " + response.statusCode() + "；请检查地址、认证及查询配置"
      );
      var root = json.readTree(response.body());
      if (root == null || !root.path("status").asText().equals("success")) return error("Prometheus 未返回成功结果");
      var data = root.path("data");
      if (
        !data
          .path("resultType")
          .asText()
          .equals(range ? "matrix" : "vector") ||
        !data.path("result").isArray()
      ) return error("当前仅支持 float vector/matrix 结果；不支持 scalar、string 或原生 histogram");
      var series = new ArrayList<Series>();
      boolean truncated = data.path("result").size() > 20;
      for (var item : data.path("result")) {
        if (series.size() == 20) break;
        var labels = new TreeMap<String, String>();
        if (!item.path("metric").isObject() || item.path("metric").size() > 40) return error(
          "Prometheus 标签格式无效或超出限制"
        );
        var fields = item.path("metric").fields();
        while (fields.hasNext()) {
          var field = fields.next();
          if (
            !field.getValue().isTextual() || field.getKey().length() > 128 || field.getValue().asText().length() > 512
          ) return error("Prometheus 标签超出限制");
          labels.put(field.getKey(), redact(field.getValue().asText()));
        }
        var values = range ? item.path("values") : json.createArrayNode().add(item.path("value"));
        if (item.has("histogram") || item.has("histograms") || !values.isArray()) return error(
          "结果包含不支持的原生 histogram 或无效采样"
        );
        var points = new ArrayList<Point>();
        if (values.size() > 61) truncated = true;
        for (var value : values) {
          if (points.size() == 61) break;
          if (
            !value.isArray() ||
            value.size() != 2 ||
            !value.get(0).isNumber() ||
            !Double.isFinite(value.get(0).asDouble()) ||
            !value.get(1).isTextual()
          ) return error("Prometheus 采样格式无效");
          var raw = value.get(1).asText();
          if (raw.length() > 100) return error("Prometheus 数值格式无效");
          double number;
          try {
            number = Double.parseDouble(raw.replace("+Inf", "Infinity").replace("-Inf", "-Infinity"));
          } catch (NumberFormatException e) {
            return error("Prometheus 数值格式无效");
          }
          points.add(new Point(value.get(0).asDouble(), Double.isFinite(number) ? number : null, raw));
        }
        series.add(new Series(Collections.unmodifiableMap(labels), List.copyOf(points)));
      }
      var warnings = new ArrayList<String>();
      for (String field : List.of("warnings", "infos")) {
        for (var warning : root.path(field)) {
          if (warnings.size() == 10) break;
          String text = redact(warning.asText());
          warnings.add(text.substring(0, Math.min(text.length(), 500)));
        }
      }
      if (
        series
          .stream()
          .flatMap(s -> s.points().stream())
          .anyMatch(p -> p.value() == null)
      ) warnings.add("含 NaN/Inf：图表按缺失值展示，不填零");
      return new Result(
        series.isEmpty() ? "EMPTY" : "SUCCESS",
        List.copyOf(series),
        List.copyOf(warnings),
        truncated,
        series.isEmpty() ? "未返回时间序列；缺少指标不代表服务健康" : "读取成功"
      );
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return error("查询被中断");
    } catch (HttpTimeoutException e) {
      return error("查询超过 5 秒等待预算");
    } catch (Exception e) {
      return error("无法读取 Prometheus：网络、响应格式或响应大小异常，原始错误不返回页面");
    }
  }

  private String redact(String value) {
    return endpoint.token().isEmpty() ? value : value.replace(endpoint.token(), "[redacted]");
  }

  private static Result error(String message) {
    return new Result("ERROR", List.of(), List.of(), false, message);
  }

  @Override
  public void close() {
    ResourceShutdown.stop(client);
  }
}
