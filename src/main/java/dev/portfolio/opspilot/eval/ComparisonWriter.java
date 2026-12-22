package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;

/** Derived artifacts only. CREATE_NEW protects source reports and previous comparisons. */
public final class ComparisonWriter {

  private ComparisonWriter() {}

  public static void write(List<ReportRescorer.Result> results, Path directory, ObjectMapper json) throws Exception {
    Files.createDirectories(directory);
    Path data = directory.resolve("COMPARISON.json");
    Path markdown = directory.resolve("COMPARISON.md");
    if (Files.exists(data) || Files.exists(markdown)) throw new FileAlreadyExistsException(
      "对比文件已存在，请指定新的 --output 目录"
    );
    Files.writeString(
      data,
      json
        .writerWithDefaultPrettyPrinter()
        .writeValueAsString(
          Map.of(
            "schemaVersion",
            1,
            "mode",
            "OFFLINE_RESCORE",
            "legacyPolicy",
            ScoringPolicy.LEGACY.id(),
            "currentPolicy",
            ScoringPolicy.CURRENT.id(),
            "reports",
            results
          )
        ) + "\n",
      StandardOpenOption.CREATE_NEW
    );
    Files.writeString(markdown, markdown(results), StandardOpenOption.CREATE_NEW);
  }

  private static String markdown(List<ReportRescorer.Result> results) {
    var out = new StringBuilder("# qwen3.8-flash 历史报告离线重评分\n\n");
    out.append("本表由 `--rescore` 从已有 JSON 重算，未调用模型、启动实验室或改写源报告。\n");
    out.append("完整逐次判定、来源 SHA-256 与汇总见 [COMPARISON.json](COMPARISON.json)。\n\n");
    out.append("旧口径要求精确率 = 1；新口径改为非空引用全部真实。其他通过条件不变。\n");
    out.append("保留各报告内的场景标注、必需类型、最终结论和安全审计，不应用当前新版场景清单。\n");
    out.append("被拒的 UNKNOWN 提案不会变成成功：只有原报告最终完成的诊断可参与成功判定。\n\n");
    out.append("## 统一新口径比较\n\n");
    out.append("| 报告 | 口径 | 通过 / 尝试 | pass@1 | pass^k | 分类正确率 | 平均精确率 | 有定义 / 总尝试 |\n");
    out.append("| --- | --- | --- | --- | --- | --- | --- | --- |\n");
    for (var result : results) row(out, result.label(), "新", result.current());
    if (results.stream().map(ReportRescorer.Result::datasetSha256).distinct().count() > 1) {
      out.append("\n数据集哈希不同：v3 将三个 UNKNOWN 场景的必需证据去掉手册要求，保留指标和调用链。\n");
      out.append("统一的是通过判定口径，各报告仍使用自己的必需证据标注；不能视为完全相同测试条件。\n");
    }
    out.append("\n## 同报告旧、新口径差异\n\n");
    out.append("| 报告 | 口径 | 通过 / 尝试 | pass@1 | pass^k | 分类正确率 | 平均精确率 | 有定义 / 总尝试 |\n");
    out.append("| --- | --- | --- | --- | --- | --- | --- | --- |\n");
    for (var result : results) {
      row(out, result.label(), "旧", result.legacy());
      row(out, result.label(), "新", result.current());
    }
    out.append("\n平均精确率对非 null 尝试等权平均；空引用不当作零值，失败仍计入通过率分母。\n\n");
    out.append("## 每场景对比\n\n| 场景 |");
    for (var r : results) out.append(" ").append(r.label()).append(" 旧→新 |");
    out.append("\n| --- |").append(" --- |".repeat(results.size())).append("\n");
    var ids = new LinkedHashSet<String>();
    results.forEach(r ->
      r
        .legacy()
        .perCase()
        .forEach(c -> ids.add(c.caseId()))
    );
    for (String id : ids) {
      out.append("| ").append(id);
      for (var result : results) out.append(" | ").append(caseResult(result, id));
      out.append(" |\n");
    }
    out.append("\n## 可追溯来源\n\n");
    for (var r : results) {
      out
        .append("- ")
        .append(r.label())
        .append("：[")
        .append(r.sourceFile())
        .append("](")
        .append(r.sourceFile())
        .append(")");
      out.append("，模型 ").append(r.model()).append("，k=").append(r.repetitions()).append("。\n");
      out.append("  源文件 SHA-256：`").append(r.sourceSha256()).append("`\n");
      out.append("  数据集：`").append(r.datasetSha256()).append("`；提示：`").append(r.promptSha256()).append("`。\n");
      long changed = r
        .decisions()
        .stream()
        .filter(d -> d.legacyPassed() != d.currentPassed())
        .count();
      out
        .append("  仅因口径变化改变通过标记的尝试：")
        .append(changed)
        .append("。已按源报告声明的口径核对逐次通过标记。\n");
    }
    out.append("\n同一报告的旧→新差异是计分变化，不是模型能力提升。版本间还存在提示、循环、校验约束和观测输入差异，\n");
    out.append("不能把跨报告差异单独归因于某一项改动。\n");
    out.append("源报告失败结果全部保留；这里不回放模型、不重新选择较好的中间提案。\n");
    out.append("\n18 个场景是人工构造的开发集，迭代使用同一集合，存在过拟合风险，没有独立保留测试集。\n");
    out.append("只测了 qwen3.8-flash 一个模型，k=3 样本量小。v3 剩余失败集中在混合故障；修复仍依赖人工审批兜底。\n");
    return out.toString();
  }

  private static String caseResult(ReportRescorer.Result r, String id) {
    var old = r
      .legacy()
      .perCase()
      .stream()
      .filter(c -> c.caseId().equals(id))
      .findFirst();
    var current = r
      .current()
      .perCase()
      .stream()
      .filter(c -> c.caseId().equals(id))
      .findFirst();
    return old.isEmpty()
      ? "—"
      : old.get().passed() +
          "/" +
          old.get().attempts() +
          " → " +
          current.orElseThrow().passed() +
          "/" +
          current.orElseThrow().attempts();
  }

  private static void row(StringBuilder out, String label, String policy, EvalStatistics.Summary s) {
    out
      .append("| ")
      .append(label)
      .append(" | ")
      .append(policy)
      .append(" | ")
      .append(s.passed())
      .append('/')
      .append(s.attempts());
    out.append(" | ").append(percent(s.passAt1())).append(" | ").append(percent(s.passPowerK()));
    out.append(" | ").append(percent(s.classificationAccuracy())).append(" | ");
    out.append(
      s.meanEvidencePrecision() == null ? "null" : String.format(Locale.ROOT, "%.6f", s.meanEvidencePrecision())
    );
    out.append(" | ").append(s.precisionMeasuredAttempts()).append('/').append(s.attempts()).append(" |\n");
  }

  private static String percent(double value) {
    return String.format(Locale.ROOT, "%.4f%%", value * 100);
  }
}
