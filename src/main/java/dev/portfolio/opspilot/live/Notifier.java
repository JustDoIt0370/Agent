package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.runtime.ResourceShutdown;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 把诊断结论和恢复消息推送到钉钉、飞书或企业微信的群机器人；没有配置时什么也不做。
 *
 * <p>发送在单独的线程进行，失败只记录日志，不影响诊断。机器人地址带有凭证，任何日志和页面都不输出。
 */
@Component
public class Notifier {

  private static final Logger log = LoggerFactory.getLogger(Notifier.class);
  /** 企业微信限制 4096 字节，是三者中最小的，留出标题和链接的余量。 */
  private static final int MAX_BYTES = 3600;
  private static final int MAX_ALERTS = 5;

  /** 正文过长时截断，末尾的链接始终保留。 */
  private record Message(String title, List<String> lines, String link) {
    String text() {
      String body = limit(String.join("\n\n", lines));
      return link.isEmpty() ? body : body + "\n\n" + link;
    }
  }

  public record Delivery(boolean ok, String message, Instant at) {}

  private final LiveSettings settings;
  private final LiveRunbooks runbooks;
  private final ObjectMapper json;
  private final HttpClient http = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(3))
    .followRedirects(HttpClient.Redirect.NEVER)
    .build();
  private final ExecutorService sender = new ThreadPoolExecutor(
    1,
    1,
    0,
    TimeUnit.SECONDS,
    new ArrayBlockingQueue<>(50),
    ResourceShutdown.threads("notify"),
    new ThreadPoolExecutor.AbortPolicy()
  );
  private volatile Delivery last;

  public Notifier(LiveSettings settings, LiveRunbooks runbooks, ObjectMapper json) {
    this.settings = settings;
    this.runbooks = runbooks;
    this.json = json;
  }

  /** 供页面展示：是否启用、渠道和最近一次发送结果。 */
  public Map<String, Object> status() {
    var result = new LinkedHashMap<String, Object>();
    result.put("enabled", settings.notification().enabled());
    if (settings.notification().enabled()) result.put("channel", settings.notification().channel().title());
    if (last != null) result.put("last", last);
    return result;
  }

  /** alerts 是共用这次调查的全部告警；诊断完成之前就已恢复的会注明，值班人员不必再赶过去处理。 */
  void diagnosed(String service, List<LiveDesk.Incident> alerts, Investigation run) {
    var diagnosis = run.diagnosis();
    var lines = new ArrayList<String>();
    boolean recovered = alerts.stream().noneMatch(a -> a.status().equals("FIRING"));
    String names = alerts.stream().limit(MAX_ALERTS).map(Notifier::describe).collect(Collectors.joining("；"));
    lines.add("**告警**：" + names + (alerts.size() > MAX_ALERTS ? "；共 " + alerts.size() + " 条" : "") + (recovered ? "，已恢复" : ""));
    if (diagnosis == null) {
      lines.add("**自动诊断没有完成**：" + plain(run.error()));
    } else {
      if (run.error() != null) lines.add(plain(run.error()));
      boolean model = run.mode().equals("MODEL") && run.error() == null;
      lines.add("**" + (model ? "模型" : "规则") + "诊断**：" + plain(diagnosis.summary()).replace("\n", "\n\n"));
      runbooks.find(diagnosis.runbookId()).ifPresent(b -> lines.add("**排查手册**：" + b.id() + " " + b.title()));
    }
    String result = diagnosis == null ? "自动诊断没有完成" : IncidentReviews.title(diagnosis.causeCode());
    submit(new Message("[" + service + "] " + result, lines, link("查看证据和排查步骤", run.id())));
  }

  void recovered(String service, LiveDesk.Incident incident) {
    var end = incident.resolvedAt() == null ? Instant.now() : incident.resolvedAt();
    long minutes = Math.max(1, Duration.between(incident.startsAt(), end).toMinutes());
    var lines = List.of("**告警**：" + plain(incident.alertName()) + "，持续 " + minutes + " 分钟");
    String link = incident.runId() == null ? "" : link("查看诊断并确认实际原因", incident.runId());
    submit(new Message("[" + service + "] 告警已全部恢复", lines, link));
  }

  /** 每日巡检：需要关注的服务在前，正常的合并成一行。全部正常时也发，说明巡检仍在进行。 */
  void inspected(LiveInspector.Report report) {
    var attention = report.services().stream().filter(s -> s.level() != LiveInspector.Level.GOOD).toList();
    var good = report.services().stream().filter(s -> s.level() == LiveInspector.Level.GOOD).map(LiveInspector.ServiceReport::service).toList();
    var lines = new ArrayList<String>();
    for (var service : attention) {
      String findings = service.findings().stream().map(f -> "- " + plain(f.text())).collect(Collectors.joining("\n"));
      lines.add("**" + service.service() + "**" + (service.owner().isEmpty() ? "" : "（" + plain(service.owner()) + "）") + "\n\n" + findings);
    }
    if (!good.isEmpty()) lines.add((attention.isEmpty() ? "过去 24 小时都正常：" : "其余正常：") + String.join("、", good));
    if (report.unconfirmed() > 0) lines.add("还有 " + report.unconfirmed() + " 次诊断没有确认实际原因，确认后同类故障会引用。");
    String title = attention.isEmpty() ? report.services().size() + " 个服务都正常" : attention.size() + " 个服务需要关注";
    submit(new Message("[每日巡检] " + title, lines, page("打开服务值班", "live")));
  }

  /** 部署后用来检查配置，直接返回对方的处理结果。 */
  public Delivery test() {
    if (!settings.notification().enabled()) throw new IllegalStateException("尚未配置通知渠道");
    return send(new Message("[OpsPilot] 测试消息", List.of("通知渠道配置正确，之后的诊断结论会发送到这里。"), ""));
  }

  private void submit(Message message) {
    if (!settings.notification().enabled()) return;
    try {
      sender.submit(() -> send(message));
    } catch (RejectedExecutionException e) {
      log.warn("Notification dropped because the queue is full: title={}", message.title());
    }
  }

  private Delivery send(Message message) {
    Delivery result = attempt(message);
    // 只对网络故障和 5xx 重试一次；签名错误、频率超限等重试没有意义。
    if (result == null) result = attempt(message);
    if (result == null) result = new Delivery(false, "网络异常或对方服务不可用", Instant.now());
    if (!result.ok()) log.warn("Notification failed: title={} reason={}", message.title(), result.message());
    return last = result;
  }

  /** 返回 null 表示可以重试。 */
  private Delivery attempt(Message message) {
    try {
      var response = http.send(request(message), HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() >= 500) return null;
      if (response.statusCode() != 200) return new Delivery(false, "对方返回 HTTP " + response.statusCode(), Instant.now());
      return delivery(json.readTree(response.body()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Delivery(false, "发送被中断", Instant.now());
    } catch (IOException e) {
      return null;
    }
  }

  /** 钉钉和企业微信用 errcode，飞书用 code，0 表示成功；HTTP 200 不代表发送成功。 */
  private static Delivery delivery(JsonNode body) {
    String field = body.has("errcode") ? "errcode" : "code";
    if (body.path(field).asInt(-1) == 0) return new Delivery(true, "发送成功", Instant.now());
    String reason = body.path("errmsg").asText(body.path("msg").asText("响应格式无法识别"));
    return new Delivery(false, "对方拒绝：" + body.path(field).asText("") + " " + reason.substring(0, Math.min(reason.length(), 200)), Instant.now());
  }

  private HttpRequest request(Message message) {
    var target = settings.notification();
    String title = message.title();
    String body = message.text();
    long now = System.currentTimeMillis();
    var payload = new LinkedHashMap<String, Object>();
    String url = target.url();
    switch (target.channel()) {
      case DINGTALK -> {
        payload.put("msgtype", "markdown");
        payload.put("markdown", Map.of("title", title, "text", "### " + title + "\n\n" + body));
        // 钉钉：密钥作为 HMAC 的 key，签名放在地址参数里，时间单位是毫秒。
        if (!target.secret().isEmpty()) url += "&timestamp=" + now + "&sign=" +
          URLEncoder.encode(sign(target.secret(), now + "\n" + target.secret()), StandardCharsets.UTF_8);
      }
      case FEISHU -> {
        // 飞书：“时间 + 换行 + 密钥”作为 HMAC 的 key，内容为空，签名放在消息体里，时间单位是秒。
        if (!target.secret().isEmpty()) {
          String timestamp = String.valueOf(now / 1000);
          payload.put("timestamp", timestamp);
          payload.put("sign", sign(timestamp + "\n" + target.secret(), ""));
        }
        payload.put("msg_type", "interactive");
        payload.put("card", Map.of(
          "schema", "2.0",
          "header", Map.of("title", Map.of("tag", "plain_text", "content", title)),
          "body", Map.of("elements", List.of(Map.of("tag", "markdown", "content", body)))
        ));
      }
      case WECOM -> {
        payload.put("msgtype", "markdown");
        payload.put("markdown", Map.of("content", "### " + title + "\n\n" + body));
      }
    }
    return HttpRequest.newBuilder(URI.create(url))
      .timeout(Duration.ofSeconds(5))
      .header("Content-Type", "application/json; charset=utf-8")
      .POST(HttpRequest.BodyPublishers.ofString(json.valueToTree(payload).toString()))
      .build();
  }

  static String sign(String key, String data) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return Base64.getEncoder().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private String link(String label, String runId) {
    return page(label, "console?run=" + runId);
  }

  private String page(String label, String view) {
    return settings.publicUrl().isEmpty() ? "" : "[" + label + "](" + settings.publicUrl() + "/#" + view + ")";
  }

  private static String describe(LiveDesk.Incident alert) {
    String severity = alert.severity().isBlank() ? "" : "（" + alert.severity() + "）";
    return plain((alert.alertName() + severity + " " + alert.summary()).strip());
  }

  /** 告警和日志内容不可信：去掉可以构成链接或 @ 所有人的符号，再放进群消息。 */
  static String plain(String text) {
    return text.replace('<', '＜').replace('>', '＞').replace('[', '［').replace(']', '］');
  }

  private static String limit(String text) {
    int bytes = 0;
    for (int i = 0; i < text.length(); i++) {
      bytes += text.charAt(i) < 0x80 ? 1 : 3;
      if (bytes > MAX_BYTES) return text.substring(0, i) + "…";
    }
    return text;
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(sender);
    ResourceShutdown.stop(http);
  }
}
