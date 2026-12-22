package dev.portfolio.opspilot.eval;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;

public record EvalOptions(
  String gateway,
  int k,
  Path output,
  BigDecimal inputPrice,
  BigDecimal outputPrice,
  String currency,
  String dataset,
  boolean hideFaultChanges
) {
  public EvalOptions {
    if (!Set.of("development", "holdout-v1").contains(dataset)) throw new IllegalArgumentException("未知场景集");
    if (!Set.of("baseline", "model").contains(gateway) || k < 1 || k > 20 || output == null) {
      throw new IllegalArgumentException("gateway 必须是 baseline/model，k 必须介于 1–20");
    }
    if (
      (inputPrice == null) != (outputPrice == null) ||
      (inputPrice != null && (inputPrice.signum() < 0 || outputPrice.signum() < 0)) ||
      currency == null ||
      !currency.matches("[A-Z]{3}")
    ) {
      throw new IllegalArgumentException("需同时提供非负输入/输出价格，以及三字母货币代码");
    }
  }

  public static EvalOptions parse(String[] args) {
    var allowed = Set.of(
      "gateway",
      "k",
      "output",
      "input-price-per-million",
      "output-price-per-million",
      "currency",
      "dataset",
      "hide-fault-changes"
    );
    var values = new HashMap<String, String>();
    for (String arg : args) {
      if (arg.equals("--eval")) continue;
      String[] parts = arg.split("=", 2);
      if (
        parts.length != 2 ||
        !parts[0].startsWith("--") ||
        !allowed.contains(parts[0].substring(2)) ||
        values.putIfAbsent(parts[0].substring(2), parts[1]) != null
      ) {
        throw new IllegalArgumentException("未知或重复评测参数");
      }
    }
    String hide = values.getOrDefault("hide-fault-changes", "false");
    if (!Set.of("true", "false").contains(hide)) throw new IllegalArgumentException(
      "hide-fault-changes 必须为 true/false"
    );
    return new EvalOptions(
      values.getOrDefault("gateway", "baseline"),
      Integer.parseInt(values.getOrDefault("k", "3")),
      Path.of(values.getOrDefault("output", "docs/eval")),
      price(values.get("input-price-per-million")),
      price(values.get("output-price-per-million")),
      values.getOrDefault("currency", "USD"),
      values.getOrDefault("dataset", "development"),
      Boolean.parseBoolean(hide)
    );
  }

  public BigDecimal cost(Integer input, Integer outputTokens) {
    if (gateway.equals("baseline")) return BigDecimal.ZERO;
    if (inputPrice == null || input == null || outputTokens == null) return null;
    return inputPrice
      .multiply(BigDecimal.valueOf(input))
      .add(outputPrice.multiply(BigDecimal.valueOf(outputTokens)))
      .movePointLeft(6);
  }

  private static BigDecimal price(String value) {
    return value == null ? null : new BigDecimal(value);
  }
}
