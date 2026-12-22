package dev.portfolio.opspilot.live;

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
  Integer cooldownMinutes
) {
  /**
   * @param name 页面与告警中使用的服务名
   * @param job Prometheus 的 job 标签；为空时与 name 相同
   * @param logFile 应用日志文件；为空时诊断不使用日志
   */
  public record Service(String name, String job, String logFile, String owner, Slo slo) {
    public Service {
      if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,49}")) throw new IllegalArgumentException(
        "live.services 的 name 只能包含字母、数字、点、下划线和连字符，长度 1–50"
      );
      job = job == null || job.isBlank() ? name : job;
      logFile = logFile == null ? "" : logFile.strip();
      owner = owner == null ? "" : owner;
      slo = slo == null ? new Slo(null, null, null, null, null, null) : slo;
    }
  }

  /** 每个服务的异常阈值；未填写的使用默认值，应按服务的正常水平调整。 */
  public record Slo(
    Double errorRatio,
    Double meanLatencyMs,
    Double connectionHoldMs,
    Double downstreamMeanMs,
    Double downstreamErrorRatio,
    Double heapAfterGcRatio
  ) {
    public Slo {
      errorRatio = positive(errorRatio, 0.01);
      meanLatencyMs = positive(meanLatencyMs, 500);
      connectionHoldMs = positive(connectionHoldMs, 200);
      downstreamMeanMs = positive(downstreamMeanMs, 300);
      downstreamErrorRatio = positive(downstreamErrorRatio, 0.05);
      heapAfterGcRatio = positive(heapAfterGcRatio, 0.85);
    }

    private static Double positive(Double value, double fallback) {
      if (value == null) return fallback;
      if (!Double.isFinite(value) || value <= 0) throw new IllegalArgumentException("live.services 的 slo 阈值必须大于 0");
      return value;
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
