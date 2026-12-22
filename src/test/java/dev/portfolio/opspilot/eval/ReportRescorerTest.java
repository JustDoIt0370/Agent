package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportRescorerTest {

  @TempDir
  Path output;

  @Test
  void suppliedReportsReproduceLegacyDecisionsAndKeepFailedRunsFailed() throws Exception {
    var paths = List.of(
      Path.of("docs/eval/report-2026-11-06T08-37-07.285829Z-aca128a0.json"),
      Path.of("docs/eval/report-2026-11-06T09-19-09.282217Z-54bab843.json")
    );
    var results = new ArrayList<ReportRescorer.Result>();
    for (int i = 0; i < paths.size(); i++) {
      byte[] before = Files.readAllBytes(paths.get(i));
      var original = EvalFixtures.JSON.readValue(before, EvaluationReport.class);
      var result = ReportRescorer.read("v" + (i + 1), paths.get(i), EvalFixtures.JSON);
      results.add(result);
      assertThat(result.legacy().passed()).isEqualTo(original.summary().passed());
      assertThat(result.current().passed()).isGreaterThanOrEqualTo(result.legacy().passed());
      assertThat(result.current().attempts()).isEqualTo(original.attempts().size());
      assertThat(result.current().meanEvidencePrecision()).isEqualTo(result.legacy().meanEvidencePrecision());
      assertThat(result.decisions()).allSatisfy(d -> assertThat(d.storedPassed()).isEqualTo(d.legacyPassed()));
      for (int index = 0; index < original.attempts().size(); index++) {
        if (!original.attempts().get(index).investigation().status().equals("COMPLETED")) {
          assertThat(result.decisions().get(index).currentPassed()).isFalse();
        }
      }
      assertThat(Files.readAllBytes(paths.get(i))).isEqualTo(before);
    }
    ComparisonWriter.write(results, output, EvalFixtures.JSON);
    assertThat(Files.readString(output.resolve("COMPARISON.md"))).contains("旧→新", "平均精确率", "未调用模型");
    assertThat(EvalFixtures.JSON.readTree(output.resolve("COMPARISON.json").toFile()).path("reports")).hasSize(2);
    assertThatThrownBy(() -> ComparisonWriter.write(results, output, EvalFixtures.JSON)).isInstanceOf(
      FileAlreadyExistsException.class
    );
  }

  @Test
  void inconsistentStoredPassFlagsAreRejectedInsteadOfSilentlyRewritten() throws Exception {
    var path = Path.of("docs/eval/report-2026-11-06T09-19-09.282217Z-54bab843.json");
    var tree = EvalFixtures.JSON.readTree(path.toFile());
    var first = (com.fasterxml.jackson.databind.node.ObjectNode) tree.path("attempts").get(0);
    first.put("passed", !first.path("passed").asBoolean());
    var report = EvalFixtures.JSON.treeToValue(tree, EvaluationReport.class);
    assertThatThrownBy(() -> ReportRescorer.rescore("v2", "fixture.json", "hash", report, EvalFixtures.JSON))
      .isInstanceOf(IllegalArgumentException.class)
      .hasMessageContaining("重算与原报告通过标记不一致");
  }

  @Test
  void offlineCliRejectsModelEvaluationFlagsBeforeReadingFiles() {
    assertThatThrownBy(() -> RescoreCli.run(new String[] { "--rescore", "--eval", "--gateway=model" }))
      .isInstanceOf(IllegalArgumentException.class)
      .hasMessageContaining("重评分只支持");
  }

  @Test
  void cliAddsV3UsingItsOwnPolicyAndAnnotations() throws Exception {
    RescoreCli.run(new String[] {
      "--rescore",
      "--v1=docs/eval/report-2026-11-06T08-37-07.285829Z-aca128a0.json",
      "--v2=docs/eval/report-2026-11-06T09-19-09.282217Z-54bab843.json",
      "--v3=docs/eval/report-2026-11-06T13-03-23.246326Z-1950d33e.json",
      "--output=" + output,
    });
    var reports = EvalFixtures.JSON.readTree(output.resolve("COMPARISON.json").toFile()).path("reports");
    assertThat(reports).hasSize(3);
    var third = reports.get(2);
    var source = EvalFixtures.JSON.readTree(
      Path.of("docs/eval/report-2026-11-06T13-03-23.246326Z-1950d33e.json").toFile()
    );
    assertThat(third.path("current").path("passed")).isEqualTo(source.path("summary").path("passed"));
    assertThat(third.path("datasetSha256")).isNotEqualTo(reports.get(0).path("datasetSha256"));
    assertThat(Files.readString(output.resolve("COMPARISON.md"))).contains("统一新口径", "v3 旧→新", "数据集哈希不同");
  }
}
