package dev.portfolio.opspilot.workflow;

import dev.portfolio.opspilot.lab.LabService;
import dev.portfolio.opspilot.workflow.OpsService.Approval;
import java.time.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * 执行人工批准的白名单修复动作并复验；Agent 不会直接调用本类。
 *
 * <p>调用方：{@link OpsService#approve} 在后台线程中调用 {@link #execute}。
 * <ol>
 *   <li>调用 {@code lab.repair(...)} 执行动作，状态改为 VERIFYING。</li>
 *   <li>等待 1200ms 让修复前的在途请求结束，再采集至少 12 个新样本。</li>
 *   <li>错误数为 0、P95 &lt; 450ms、平均 SQL &lt; 120ms、平均连接等待 &lt; 100ms 时记为 RECOVERED。</li>
 * </ol>
 *
 * <p>Apply one approved whitelist action, then persist a fresh recovery observation.
 */
final class RepairWorkflow {

  private static final Logger log = LoggerFactory.getLogger(RepairWorkflow.class);

  private final LabService lab;
  private final DocumentStore store;

  RepairWorkflow(LabService lab, DocumentStore store) {
    this.lab = lab;
    this.store = store;
  }

  void execute(Approval a) {
    MDC.put("runId", a.runId() == null || a.runId().length() <= 8 ? String.valueOf(a.runId()) : a.runId().substring(0, 8));
    try {
      executeLogged(a);
    } finally {
      MDC.remove("runId");
    }
  }

  private void executeLogged(Approval a) {
    Instant applied = null;
    try {
      log.info("Repair applying: action={} window={}", a.actionKey(), a.windowId());
      applied = lab.repair(a.windowId(), a.actionKey());
      store.save(
        "approval",
        a.id(),
        new Approval(
          a.id(),
          a.runId(),
          a.windowId(),
          a.actionKey(),
          "VERIFYING",
          a.approvedAt(),
          applied,
          null,
          "动作已执行，等待新的请求验证恢复"
        )
      );
      Thread.sleep(1200); // Drain requests already in flight before selecting a fresh verification window.
      var metrics = lab.awaitSamples(a.windowId(), Instant.now(), 12, Duration.ofSeconds(8));
      boolean recovered =
        metrics.errors() == 0 && metrics.p95Ms() < 450 && metrics.meanSqlMs() < 120 && metrics.meanPoolWaitMs() < 100;
      log.info(
        "Repair verified: recovered={} samples={} errors={} p95Ms={} meanSqlMs={} meanPoolWaitMs={}",
        recovered,
        metrics.samples(),
        metrics.errors(),
        metrics.p95Ms(),
        metrics.meanSqlMs(),
        metrics.meanPoolWaitMs()
      );
      store.save(
        "approval",
        a.id(),
        new Approval(
          a.id(),
          a.runId(),
          a.windowId(),
          a.actionKey(),
          recovered ? "RECOVERED" : "NOT_RECOVERED",
          a.approvedAt(),
          applied,
          metrics,
          recovered
            ? "新采样窗口无错误，SQL 与连接等待恢复正常；本地故障已解除。"
            : "新样本尚未满足恢复阈值，请检查证据并重新诊断。"
        )
      );
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("Repair verification interrupted: action={} applied={}", a.actionKey(), applied != null);
      saveRepairFailure(a, applied, "验证被中断，请重新诊断确认当前状态。");
    } catch (Exception e) {
      log.error("Repair failed: action={} applied={}", a.actionKey(), applied != null, e);
      saveRepairFailure(a, applied, "修复或验证失败；动作可能已生效，请重新诊断确认状态。");
    }
  }

  private void saveRepairFailure(Approval a, Instant applied, String message) {
    store.save(
      "approval",
      a.id(),
      new Approval(a.id(), a.runId(), a.windowId(), a.actionKey(), "FAILED", a.approvedAt(), applied, null, message)
    );
  }
}
