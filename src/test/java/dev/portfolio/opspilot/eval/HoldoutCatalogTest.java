package dev.portfolio.opspilot.eval;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class HoldoutCatalogTest {

  @Test
  void holdoutSelectionIsSeparateAndInputsAreNotDevelopmentDuplicates() throws Exception {
    var development = CaseCatalog.load(EvalFixtures.JSON);
    var holdout = CaseCatalog.load(EvalFixtures.JSON, "holdout-v1");
    assertThat(development.cases()).hasSize(18);
    assertThat(holdout.cases()).hasSize(6);
    assertThat(holdout.sha256()).isNotEqualTo(development.sha256());
    assertThat(holdout.cases()).allSatisfy(c -> {
      assertThat(development.cases()).noneMatch(
        old -> old.id().equals(c.id()) || old.injection().equals(c.injection())
      );
    });
    assertThat(EvalOptions.parse(new String[] { "--dataset=holdout-v1", "--k=3" }).dataset()).isEqualTo("holdout-v1");
    assertThat(EvalOptions.parse(new String[] {}).dataset()).isEqualTo("development");
    assertThatThrownBy(() -> EvalOptions.parse(new String[] { "--dataset=missing" })).isInstanceOf(
      IllegalArgumentException.class
    );
  }
}
