package dev.portfolio.opspilot.lab;

import dev.portfolio.opspilot.lab.LabService.Metrics;
import dev.portfolio.opspilot.lab.LabService.Trace;
import java.util.*;

/** Outcome counts and the five slowest traces from the exact sample used for the metrics. */
public record RecipeObservations(Metrics metrics, Map<String, Integer> outcomes, List<Trace> traces) {
  static RecipeObservations from(Metrics metrics, List<Trace> samples) {
    var outcomes = new TreeMap<String, Integer>();
    var tracesById = new HashMap<String, Trace>();
    for (var trace : samples) {
      outcomes.merge(trace.outcome(), 1, Integer::sum);
      tracesById.put(trace.id(), trace);
    }
    return new RecipeObservations(metrics, outcomes, metrics.traceIds().stream().map(tracesById::get).toList());
  }
}
