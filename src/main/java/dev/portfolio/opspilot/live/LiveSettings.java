package dev.portfolio.opspilot.live;

import java.time.LocalTime;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 真实服务接入配置，前缀 {@code live}，通常写在工作目录的 live-services.yml。
 *
 * <p>服务名、日志路径和阈值只能由部署者配置。页面、告警和模型都只能引用已配置的服务名，不能传入路径或查询语句。
 */
@ConfigurationProperties("live")
public record LiveSettings(
  List<Service> services,
  String runbookDir,
  String webhookToken,
  String alertMode,
  Integer cooldownMinutes,
  Integer settleSeconds,
  String inspectionTime,
  String publicUrl,
  Notification notification
) {
  /**
   * @param name 页面与告警中使用的服务名
   * @param job Prometheus 的 job 标签；为空时与 name 相同
   * @param logFile 应用日志文件
   * @param logQuery Loki 的日志查询，例如 {app="order"}；与 logFile 二选一，都为空时诊断不使用日志
   */
  public record Service(String name, String job, String logFile, String logQuery, String owner, Slo slo) {
    public Service {
      if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,49}")) throw new IllegalArgumentException(
        "live.services 的 name 只能包含字母、数字、点、下划线和连字符，长度 1–50"
      );
      job = job == null || job.isBlank() ? name : job;
      logFile = logFile == null ? "" : logFile.strip();
      logQuery = logQuery == null ? "" : logQuery.strip();
      if (!logFile.isEmpty() && !logQuery.isEmpty()) throw new IllegalArgumentException(
        "live.services 的 log-file 和 log-query 只能填一个"
      );
      if (!logQuery.isEmpty() && !logQuery.startsWith("{")) throw new IllegalArgumentException(
        "live.services 的 log-query 必须以标签选择器开头，例如 {app=\"order\"}"
      );
      owner = owner == null ? "" : owner;
      slo = slo == null ? new Slo(null, null, null, null, null, null, null) : slo;
    }

    public boolean hasLogs() {
      return !logFile.isEmpty() || !logQuery.isEmpty();
    }
  }

  /** 每个服务的异常阈值；未填写的使用默认值，应按服务的正常水平调整。 */
  public record Slo(
    Double errorRatio,
    Double meanLatencyMs,
    Double connectionHoldMs,
    Double downstreamMeanMs,
    Double downstreamErrorRatio,
    Double heapAfterGcRatio,
    Double cpuUsageRatio
  ) {
    public Slo {
      errorRatio = positive(errorRatio, 0.01);
      meanLatencyMs = positive(meanLatencyMs, 500);
      connectionHoldMs = positive(connectionHoldMs, 200);
      downstreamMeanMs = positive(downstreamMeanMs, 300);
      downstreamErrorRatio = positive(downstreamErrorRatio, 0.05);
      heapAfterGcRatio = positive(heapAfterGcRatio, 0.85);
      cpuUsageRatio = positive(cpuUsageRatio, 0.85);
    }

    private static Double positive(Double value, double fallback) {
      if (value == null) return fallback;
      if (!Double.isFinite(value) || value <= 0) throw new IllegalArgumentException("live.services 的 slo 阈值必须大于 0");
      return value;
    }
  }

  public enum Channel {
    DINGTALK("钉钉"),
    FEISHU("飞书"),
    WECOM("企业微信");

    private final String title;

    Channel(String title) {
      this.title = title;
    }

    public String title() {
      return title;
    }
  }

  /**
   * 诊断完成和告警恢复时推送到群机器人；不填 url 时不推送。
   *
   * @param secret 钉钉“加签”或飞书“签名校验”的密钥，没有启用时留空；企业微信没有此项
   */
  public record Notification(Channel channel, String url, String secret) {
    public Notification {
      url = url == null ? "" : url.strip();
      secret = secret == null ? "" : secret.strip();
      if (!url.isEmpty() && (channel == null || !safe(url))) throw new IllegalArgumentException(
        "live.notification 需要 channel（DINGTALK、FEISHU 或 WECOM）和 https 开头的 url；地址内容不输出"
      );
    }

    public boolean enabled() {
      return !url.isEmpty();
    }

    /** 机器人地址里带有凭证，除本机调试外必须使用 HTTPS。 */
    private static boolean safe(String url) {
      try {
        var uri = java.net.URI.create(url);
        boolean local = Set.of("127.0.0.1", "localhost").contains(uri.getHost());
        return uri.getHost() != null && ("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && local));
      } catch (IllegalArgumentException e) {
        return false;
      }
    }
  }

  public LiveSettings {
    services = services == null ? List.of() : List.copyOf(services);
    if (services.size() > 50) throw new IllegalArgumentException("live.services 最多配置 50 个服务");
    if (services.stream().map(Service::name).distinct().count() != services.size()) throw new IllegalArgumentException(
      "live.services 的 name 不能重复"
    );
    runbookDir = runbookDir == null ? "" : runbookDir.strip();
    webhookToken = webhookToken == null ? "" : webhookToken.strip();
    alertMode = alertMode == null || alertMode.isBlank() ? "BASELINE" : alertMode;
    if (!Set.of("BASELINE", "MODEL").contains(alertMode)) throw new IllegalArgumentException(
      "live.alert-mode 必须是 BASELINE 或 MODEL"
    );
    cooldownMinutes = cooldownMinutes == null ? 5 : cooldownMinutes;
    if (cooldownMinutes < 0 || cooldownMinutes > 1440) throw new IllegalArgumentException(
      "live.cooldown-minutes 必须介于 0–1440"
    );
    settleSeconds = settleSeconds == null ? 60 : settleSeconds;
    if (settleSeconds < 0 || settleSeconds > 600) throw new IllegalArgumentException("live.settle-seconds 必须介于 0–600");
    inspectionTime = inspectionTime == null ? "" : inspectionTime.strip();
    // YAML 会把没有加引号的 10:30 读成 60 进制整数 630，这里还原。
    if (inspectionTime.matches("\\d:\\d\\d")) inspectionTime = "0" + inspectionTime;
    if (inspectionTime.matches("\\d{1,4}")) inspectionTime = "%02d:%02d".formatted(
      Integer.parseInt(inspectionTime) / 60, Integer.parseInt(inspectionTime) % 60
    );
    if (!inspectionTime.isEmpty() && !inspectionTime.matches("([01]\\d|2[0-3]):[0-5]\\d")) throw new IllegalArgumentException(
      "live.inspection-time 必须是 24 小时制的时间，例如 09:00"
    );
    publicUrl = publicUrl == null ? "" : publicUrl.strip().replaceAll("/+$", "");
    if (!publicUrl.isEmpty() && !publicUrl.matches("https?://[^/\\s]+")) throw new IllegalArgumentException(
      "live.public-url 必须是 http(s)://域名[:端口]，不带路径"
    );
    notification = notification == null ? new Notification(null, "", "") : notification;
  }

  /** 每天自动巡检的时间；没有配置时为空。 */
  public Optional<LocalTime> inspection() {
    return inspectionTime.isEmpty() ? Optional.empty() : Optional.of(LocalTime.parse(inspectionTime));
  }

  public Optional<Service> find(String name) {
    return services
      .stream()
      .filter(s -> s.name().equals(name))
      .findFirst();
  }

  /** 告警通常带 service 或 job 标签，两者都可以匹配。 */
  public Optional<Service> match(Map<String, String> labels) {
    var byName = find(labels.getOrDefault("service", ""));
    if (byName.isPresent()) return byName;
    return services
      .stream()
      .filter(s -> s.job().equals(labels.get("job")))
      .findFirst();
  }
}
