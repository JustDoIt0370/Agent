package dev.portfolio.opspilot.workflow;

import dev.portfolio.opspilot.agent.*;
import org.springframework.stereotype.Component;

@Component
public class ReportExporter {

  private final Runbooks books;

  public ReportExporter(Runbooks books) {
    this.books = books;
  }

  public String markdown(Investigation run, OpsService.Approval approval) {
    var out = new StringBuilder("# OpsPilot 故障诊断报告\n\n");
    boolean live = run.windowId().startsWith("live:");
    section(
      out,
      "调查信息",
      run.id() +
        "\n窗口：" +
        run.windowId() +
        "\n时间：" +
        run.createdAt() +
        "\n模式：" +
        run.mode() +
        "\n状态：" +
        run.status() +
        "\n耗时：" +
        run.durationMs() +
        "ms\nTokens：" +
        (run.inputTokens() == null || run.outputTokens() == null ? "未提供" : run.inputTokens() + run.outputTokens())
    );
    section(out, "调查目标", run.question());
    if (run.diagnosis() != null) {
      var d = run.diagnosis();
      section(
        out,
        "诊断结论",
        d.causeCode() +
          "\n" +
          d.summary() +
          "\n证据支持度自评（非校准概率）：" +
          d.confidence() +
          "\n依据：" +
          String.join(", ", d.evidenceIds())
      );
      if (live) {
        section(out, "Runbook", d.runbookId() + "\n真实服务只读诊断，不执行修复；手册正文见 search_runbooks 证据。");
      } else if (d.causeCode().equals("UNKNOWN") && d.actionKey().equals("NONE")) {
        section(out, "Runbook", "未绑定修复手册；转人工排查，不执行修复。参考原始证据核对异常。");
      } else {
        var b = books.get(d.runbookId());
        section(
          out,
          "Runbook",
          b.id() +
            " / " +
            b.version() +
            "\n" +
            b.title() +
            "\n动作：" +
            b.actionLabel() +
            "\n风险：" +
            b.risk() +
            "\n回滚：" +
            b.rollback()
        );
      }
    }
    if (run.error() != null) section(out, "执行错误", run.error());
    for (var s : run.steps())
      section(
        out,
        "步骤 " + s.sequence(),
        s.timestamp() + " / " + s.tool() + " / " + s.title() + " / " + s.evidenceId() + " / " + s.durationMs() + "ms"
      );
    for (var e : run.evidence())
      section(out, e.id() + " / " + e.tool(), e.collectedAt() + "\n" + e.data().toPrettyString());
    section(out, "修复记录", approval == null ? "没有已记录的人工确认；导出报告不会执行修复。" : approval.toString());
    out.append(
      live
        ? "\n报告基于采集时刻的监控指标与日志，需由值班人员核对后处理。\n"
        : "\n报告基于本地受控实验室的有限观测，历史窗口不代表当前健康状态。\n"
    );
    return out.toString();
  }

  public String withHandoff(String report, HandoffNotes.Note note) {
    var out = new StringBuilder(report);
    section(out, "人工填写的值班交接", "版本 " + note.version() + " · " + note.updatedAt() + "\n" + note.text());
    return out.toString();
  }

  public String withContext(String report, String context) {
    var out = new StringBuilder(report);
    section(out, "运行配置留档", context);
    return out.toString();
  }

  private static void section(StringBuilder out, String title, String value) {
    String fence = "~~~~";
    while (value.contains(fence)) fence += "~";
    out
      .append("\n## ")
      .append(title)
      .append("\n\n")
      .append(fence)
      .append("text\n")
      .append(value)
      .append("\n")
      .append(fence)
      .append("\n");
  }
}
