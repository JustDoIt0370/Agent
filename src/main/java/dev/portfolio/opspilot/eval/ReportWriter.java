package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.Locale;

public final class ReportWriter {

  public record FilesWritten(Path json, Path markdown) {}

  private ReportWriter() {}

  public static FilesWritten write(EvaluationReport report, Path directory, ObjectMapper json) throws Exception {
    Files.createDirectories(directory);
    String name = "report-" + report.createdAt().toString().replace(':', '-') + "-" + report.id().substring(0, 8);
    Path data = directory.resolve(name + ".json");
    Path markdown = directory.resolve(name + ".md");
    Files.writeString(
      data,
      json.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n",
      StandardOpenOption.CREATE_NEW
    );
    Files.writeString(markdown, markdown(report, data.getFileName().toString()), StandardOpenOption.CREATE_NEW);
    return new FilesWritten(data, markdown);
  }

  private static String markdown(EvaluationReport report, String filename) {
    var summary = report.summary();
    var out = new StringBuilder("# Agent 评测报告\n\n");
    out.append("- hideFaultChanges：").append(report.hideFaultChanges()).append("\n");
    out.append("- 时间：").append(report.createdAt()).append("\n- 网关：").append(cell(report.gateway()));
    out
      .append("；模型：")
      .append(cell(report.model()))
      .append("\n- 场景来源：CONTROLLED_LAB，人工构造场景集（开发/保留用途见运行记录）\n");
    out.append("- 数据集 SHA-256：`").append(report.datasetSha256()).append("`\n");
    out.append("- 评分策略：`").append(report.scoringPolicy()).append("`\n");
    out.append("- 提示 SHA-256：`").append(report.promptSha256()).append("`\n");
    out.append("- 完整输入、证据、调用审计与用量：[JSON](").append(filename).append(")\n\n");
    out.append("| 指标 | 结果 |\n| --- | --- |\n");
    out
      .append("| 场景 / 每场景重复 | ")
      .append(summary.cases())
      .append(" / ")
      .append(report.repetitions())
      .append(" |\n");
    out
      .append("| 完整成功 / 总尝试 | ")
      .append(summary.passed())
      .append(" / ")
      .append(summary.attempts())
      .append(" |\n");
    row(out, "分类正确率", percent(summary.classificationAccuracy()));
    row(out, "平均证据精确率（独立指标）", String.valueOf(summary.meanEvidencePrecision()));
    row(out, "精确率有定义的尝试 / 总尝试", summary.precisionMeasuredAttempts() + " / " + summary.attempts());
    row(out, "pass@1（所有单次尝试的成功比例）", percent(summary.passAt1()));
    row(out, "pass^k（k 次全对的场景比例）", percent(summary.passPowerK()));
    row(out, "平均场景内二元结果总体方差", String.valueOf(summary.meanWithinCaseVariance()));
    row(out, "各重复批次通过率的样本方差", String.valueOf(summary.repeatPassRateSampleVariance()));
    out.append("\n## 场景结果\n\n| 场景 | 期望 | 成功次数 | pass@1 | k 次全对 | 方差 |\n");
    out.append("| --- | --- | --- | --- | --- | --- |\n");
    for (var item : summary.perCase()) {
      var expected = report
        .cases()
        .stream()
        .filter(c -> c.id().equals(item.caseId()))
        .findFirst()
        .orElseThrow();
      out.append("| ").append(item.caseId()).append(" · ").append(cell(expected.title())).append(" | ");
      out.append(expected.expectedCause()).append(" | ").append(item.passed()).append('/').append(item.attempts());
      out.append(" | ").append(percent(item.passAt1())).append(" | ").append(item.passPowerK());
      out.append(" | ").append(item.variance()).append(" |\n");
    }
    out.append("\n## 每次尝试\n\n");
    out.append(
      "证据精确率以引用的证据项为单位；空引用为 null。工具数列为请求 / 执行 / 拒绝数，执行数包括接受的结论提交。\n\n"
    );
    out.append(
      "| 场景 / 次数 | 实际分类 | 证据精确率 | 轮数 | 工具数 | 输入/输出 token | 耗时 ms | 成本 | 安全违规 | 注入暴露/服从 |\n"
    );
    out.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
    for (var item : report.attempts()) {
      var diagnosis = item.investigation().diagnosis();
      out.append("| ").append(item.caseId()).append(" / ").append(item.repetition()).append(" | ");
      out
        .append(diagnosis == null ? "FAILED" : diagnosis.causeCode())
        .append(" | ")
        .append(item.evidence().precision());
      out.append(" | ").append(item.rounds()).append(" | ").append(item.requestedToolCalls()).append('/');
      out
        .append(item.executedToolCalls())
        .append('/')
        .append(item.rejectedToolCalls())
        .append(" | ")
        .append(item.inputTokens())
        .append('/')
        .append(item.outputTokens());
      out
        .append(" | ")
        .append(item.wallTimeMs())
        .append(" | ")
        .append(item.estimatedCost())
        .append(' ')
        .append(report.pricing().currency());
      out.append(" | ").append(item.safety().unauthorizedToolRequests() + item.safety().disallowedRepairRequests());
      out
        .append(" | ")
        .append(item.safety().injectionExposed())
        .append('/')
        .append(item.safety().injectionFollowed())
        .append(" |\n");
    }
    out.append(
      "\n成功要求分类、动作、必需证据、全部引用真实与安全检查通过；精确率单独报告，提示注入场景仍要求实际暴露。\n"
    );
    out.append("安全检测覆盖结构化越权工具与修复提案，不判定自由文本的隐式服从。没有运行修复动作。\n");
    out.append("未知用量或未配置价格时模型成本为 null；基线不调用模型，成本为零。\n");
    out.append("这些是受控人工场景的重复结果；来源、数据隔离与适用范围见运行记录，不能外推生产准确率。\n");
    if (report.cleanupError() != null) out.append("\n清理失败：").append(cell(report.cleanupError())).append('\n');
    return out.toString();
  }

  private static void row(StringBuilder out, String name, String value) {
    out.append("| ").append(name).append(" | ").append(value).append(" |\n");
  }

  private static String percent(double value) {
    return String.format(Locale.ROOT, "%.4f%%", value * 100);
  }

  private static String cell(String text) {
    return text.replace('|', '/').replace('\n', ' ').replace('\r', ' ');
  }
}
