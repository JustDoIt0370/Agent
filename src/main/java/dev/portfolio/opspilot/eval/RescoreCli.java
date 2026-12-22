package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;

public final class RescoreCli {

  private RescoreCli() {}

  public static void run(String[] args) throws Exception {
    var options = new HashMap<String, String>();
    for (String arg : args) {
      if (arg.equals("--rescore")) continue;
      int equals = arg.indexOf('=');
      if (equals < 0 || !Set.of("--v1", "--v2", "--v3", "--output").contains(arg.substring(0, equals))) {
        throw new IllegalArgumentException("重评分只支持 --v1=报告 --v2=报告 [--v3=报告] --output=目录");
      }
      if (options.put(arg.substring(0, equals), arg.substring(equals + 1)) != null) {
        throw new IllegalArgumentException("重复选项：" + arg.substring(0, equals));
      }
    }
    if (!options.containsKey("--v1") || !options.containsKey("--v2")) {
      throw new IllegalArgumentException("请指定两份已有报告：--v1=路径 --v2=路径");
    }
    var json = new ObjectMapper().findAndRegisterModules();
    var first = ReportRescorer.read("v1", Path.of(options.get("--v1")), json);
    var second = ReportRescorer.read("v2", Path.of(options.get("--v2")), json);
    Path directory = Path.of(options.getOrDefault("--output", "docs/eval"));
    var results = new ArrayList<>(List.of(first, second));
    if (options.containsKey("--v3")) results.add(ReportRescorer.read("v3", Path.of(options.get("--v3")), json));
    ComparisonWriter.write(results, directory, json);
    System.out.println("Offline comparison: " + directory.resolve("COMPARISON.md").toAbsolutePath());
  }
}
