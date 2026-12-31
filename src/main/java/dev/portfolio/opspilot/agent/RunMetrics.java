package dev.portfolio.opspilot.agent;

import io.micrometer.core.instrument.*;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * 把每次诊断的结果记成指标，从 /actuator/prometheus 读取。这样能像监控其他服务一样监控它，例如完成率下降或 tokens 突增时告警。
 *
 * <p>不按工具名分类：模型可能编出不存在的工具名，标签的取值会越来越多，拖慢 Prometheus。
 */
@Component
public class RunMetrics {

  private static final Set<String> TOOL_STEPS = Set.of("TOOL", "CACHE_HIT", "REJECTED");

  private final MeterRegistry registry;

  public RunMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  void record(Investigation run) {
    // 模型没有完成、由规则接手的，单独算一类：对使用的人来说有结论，对模型来说是失败。
    String outcome = run.diagnosis() == null ? "failed" : run.error() == null ? "completed" : "taken_over";
    Timer.builder("opspilot.investigation")
      .description("诊断耗时，按诊断方式和结果分类")
      .tags("mode", run.mode().toLowerCase(Locale.ROOT), "outcome", outcome)
      .serviceLevelObjectives(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(30), Duration.ofSeconds(60))
      .register(registry)
      .record(run.durationMs(), TimeUnit.MILLISECONDS);
    if (run.inputTokens() != null) registry.counter("opspilot.tokens", "type", "input").increment(run.inputTokens());
    if (run.outputTokens() != null) registry.counter("opspilot.tokens", "type", "output").increment(run.outputTokens());
    for (var step : run.steps()) {
      if (!TOOL_STEPS.contains(step.kind())) continue;
      String code = step.audit() == null ? "" : step.audit().errorCode();
      String result = step.kind().equals("REJECTED") ? code.toLowerCase(Locale.ROOT) : step.kind().equals("CACHE_HIT") ? "cached" : "ok";
      registry.counter("opspilot.tool.calls", "result", result).increment();
    }
  }
}
