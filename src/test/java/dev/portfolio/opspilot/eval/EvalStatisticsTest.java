package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class EvalStatisticsTest {

  @Test
  void reportsSingleAttemptRateAllRepeatSuccessAndVarianceWithoutDroppingFailures() {
    var results = List.of(
      attempt("a", 1, true),
      attempt("a", 2, true),
      attempt("a", 3, false),
      attempt("b", 1, false),
      attempt("b", 2, false),
      attempt("b", 3, false)
    );
    var stats = EvalStatistics.summarize(results, 3);
    assertThat(stats.passAt1()).isEqualTo(2.0 / 6);
    assertThat(stats.passPowerK()).isZero();
    assertThat(stats.meanWithinCaseVariance()).isCloseTo(1.0 / 9, within(1e-12));
    assertThat(stats.repeatPassRateSampleVariance()).isCloseTo(1.0 / 12, within(1e-12));
    assertThat(EvalStatistics.summarize(List.of(attempt("a", 1, true)), 1).repeatPassRateSampleVariance()).isNull();
    assertThatThrownBy(() -> EvalStatistics.summarize(results.subList(0, 5), 3)).isInstanceOf(
      IllegalArgumentException.class
    );
    assertThatThrownBy(() ->
      EvalStatistics.summarize(List.of(attempt("a", 1, true), attempt("a", 1, false)), 2)
    ).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void costsUseExplicitPricesAndNeverInventMissingUsage() {
    var options = EvalOptions.parse(new String[] {
      "--eval",
      "--gateway=model",
      "--input-price-per-million=2",
      "--output-price-per-million=6",
      "--currency=CNY",
    });
    assertThat(options.k()).isEqualTo(3);
    assertThat(options.cost(1_000_000, 500_000)).isEqualByComparingTo(new BigDecimal("5"));
    assertThat(options.cost(null, 0)).isNull();
    assertThat(EvalOptions.parse(new String[] { "--gateway=model" }).cost(10, 5)).isNull();
    assertThat(EvalOptions.parse(new String[] { "--eval" }).cost(null, null)).isEqualByComparingTo(BigDecimal.ZERO);
    assertThatThrownBy(() -> EvalOptions.parse(new String[] { "--gateway=auto" })).isInstanceOf(
      IllegalArgumentException.class
    );
    assertThatThrownBy(() -> EvalOptions.parse(new String[] { "--k=0" })).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> EvalOptions.parse(new String[] { "--input-price-per-million=2" })).isInstanceOf(
      IllegalArgumentException.class
    );
    assertThatThrownBy(() -> EvalOptions.parse(new String[] { "--k=1", "--k=2" })).isInstanceOf(
      IllegalArgumentException.class
    );
  }

  private EvaluationReport.Attempt attempt(String id, int repetition, boolean pass) {
    return new EvaluationReport.Attempt(
      id,
      repetition,
      pass,
      pass,
      null,
      null,
      0,
      0,
      0,
      0,
      null,
      null,
      null,
      0,
      List.of(),
      null
    );
  }
}
