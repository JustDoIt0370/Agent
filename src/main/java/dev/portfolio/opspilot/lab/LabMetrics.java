package dev.portfolio.opspilot.lab;

import com.zaxxer.hikari.HikariDataSource;
import dev.portfolio.opspilot.lab.LabService.*;
import java.time.Instant;
import java.util.*;

final class LabMetrics {

  private LabMetrics() {}

  static Metrics summarize(String expected, List<Trace> traces, HikariDataSource pool) {
    long[] durations = traces.stream().mapToLong(Trace::durationMs).sorted().toArray();
    int errors = (int) traces
      .stream()
      .filter(t -> !t.outcome().equals("OK"))
      .count();
    long p95 = durations.length == 0 ? 0 : durations[Math.max(0, (int) Math.ceil(durations.length * .95) - 1)];
    var bean = pool.getHikariPoolMXBean();
    return new Metrics(
      expected,
      Instant.now(),
      traces.size(),
      errors,
      traces.isEmpty() ? 0 : Math.round((errors * 1000.0) / traces.size()) / 1000.0,
      p95,
      mean(traces, "jdbc.query"),
      mean(traces, "pool.acquire"),
      mean(traces, "http.inventory"),
      bean.getActiveConnections(),
      bean.getIdleConnections(),
      bean.getThreadsAwaitingConnection(),
      4,
      traces.stream().sorted(Comparator.comparingLong(Trace::durationMs).reversed()).limit(5).map(Trace::id).toList()
    );
  }

  private static double mean(List<Trace> traces, String span) {
    return (
      Math.round(
        traces
          .stream()
          .flatMap(t -> t.spans().stream())
          .filter(s -> s.name().equals(span))
          .mapToLong(Span::durationMs)
          .average()
          .orElse(0) * 10.0
      ) / 10.0
    );
  }

  static List<LogEntry> logs(List<Trace> traces, int limit, String note) {
    return traces
      .reversed()
      .stream()
      .limit(Math.clamp(limit, 1, 20))
      .map(t ->
        new LogEntry(
          t.startedAt(),
          t.outcome().equals("OK") ? "INFO" : "ERROR",
          t.id(),
          "POST /checkout " + t.outcome() + " duration=" + t.durationMs() + "ms" + (note.isBlank() ? "" : " | " + note)
        )
      )
      .toList();
  }
}
