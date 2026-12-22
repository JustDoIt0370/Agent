package dev.portfolio.opspilot.lab;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;

public record RecipeParameters(int sqlDelayMs, int reservedConnections, int connectionTimeoutMs, int partnerDelayMs, int partnerStatus) {
  @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
  public static RecipeParameters fromJson(JsonNode node) {
    var parameters = new RecipeParameters(
      integer(node, "sqlDelayMs"), integer(node, "reservedConnections"), integer(node, "connectionTimeoutMs"),
      integer(node, "partnerDelayMs"), integer(node, "partnerStatus")
    );
    parameters.faults();
    return parameters;
  }

  private static int integer(JsonNode node, String key) {
    var value = node.path(key);
    if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException(key + " 必须为整数");
    return value.intValue();
  }

  public LabFaults faults() {
    return new LabFaults(sqlDelayMs, reservedConnections, connectionTimeoutMs, partnerDelayMs, partnerStatus, "", "");
  }
}
