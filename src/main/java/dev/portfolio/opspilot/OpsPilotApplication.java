package dev.portfolio.opspilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class OpsPilotApplication {

  public static void main(String[] args) throws Exception {
    if (java.util.Arrays.asList(args).contains("--rescore")) {
      dev.portfolio.opspilot.eval.RescoreCli.run(args);
      return;
    }
    if (java.util.Arrays.asList(args).contains("--eval")) {
      dev.portfolio.opspilot.eval.EvalCli.run(args);
      return;
    }
    if (java.util.Arrays.asList(args).contains("--eval-search")) {
      dev.portfolio.opspilot.live.SearchEval.run();
      return;
    }
    SpringApplication.run(OpsPilotApplication.class, args);
  }
}
