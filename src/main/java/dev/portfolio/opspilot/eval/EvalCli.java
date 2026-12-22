package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.OpsPilotApplication;
import java.util.*;
import org.springframework.boot.*;

public final class EvalCli {

  private EvalCli() {}

  public static void run(String[] args) throws Exception {
    var options = EvalOptions.parse(args);
    var app = new SpringApplication(OpsPilotApplication.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    var isolated = new ArrayList<>(
      List.of(
        "--spring.datasource.url=jdbc:h2:mem:eval_" + UUID.randomUUID(),
        "--telemetry.prometheus.base-url=",
        "--telemetry.prometheus.queries-file="
      )
    );
    if (options.gateway().equals("baseline")) isolated.add("--agent.api-key=");
    try (var context = app.run(isolated.toArray(String[]::new))) {
      var json = context.getBean(ObjectMapper.class);
      var dataset = CaseCatalog.load(json, options.dataset());
      var report = context.getBean(EvalRunner.class).run(dataset, options);
      var files = ReportWriter.write(report, options.output(), json);
      System.out.println("Evaluation JSON: " + files.json().toAbsolutePath());
      System.out.println("Evaluation Markdown: " + files.markdown().toAbsolutePath());
      System.out.printf(
        Locale.ROOT,
        "pass@1=%.6f pass^k=%.6f passed=%d/%d%n",
        report.summary().passAt1(),
        report.summary().passPowerK(),
        report.summary().passed(),
        report.summary().attempts()
      );
      if (report.cleanupError() != null) throw new IllegalStateException(report.cleanupError());
    }
  }
}
