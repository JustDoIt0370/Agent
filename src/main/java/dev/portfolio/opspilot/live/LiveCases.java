package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * 回放评测的考题：内置的从示例服务录制；值班人员每确认一次实际原因，对应的诊断就自动成为一道新题。
 */
@Component
public class LiveCases {

  private final List<LiveCase> builtin;
  private final IncidentReviews reviews;
  private final DocumentStore store;

  public LiveCases(ObjectMapper json, IncidentReviews reviews, DocumentStore store) {
    this.reviews = reviews;
    this.store = store;
    try {
      var cases = new TreeMap<String, LiveCase>();
      for (var file : new PathMatchingResourcePatternResolver().getResources("classpath*:live-cases/*.json")) {
        var item = json.readValue(file.getContentAsByteArray(), LiveCase.class);
        cases.put(item.id(), item);
      }
      builtin = List.copyOf(cases.values());
    } catch (IOException e) {
      throw new UncheckedIOException("无法读取内置考题", e);
    }
  }

  public List<LiveCase> builtin() {
    return builtin;
  }

  /** 由人工确认得来的题数，不逐条读取诊断记录。 */
  public int confirmedCount() {
    return reviews.all().size();
  }

  /** 最近 100 条确认记录中，诊断记录还在的。 */
  public List<LiveCase> confirmed() {
    return reviews.all().stream().map(this::convert).flatMap(Optional::stream).toList();
  }

  private Optional<LiveCase> convert(IncidentReviews.Review review) {
    Investigation run;
    try {
      run = store.get("run", review.runId(), Investigation.class);
    } catch (NoSuchElementException e) {
      return Optional.empty();
    }
    var signals = LiveRules.find(run.evidence(), "get_service_signals");
    var logs = LiveRules.find(run.evidence(), "query_service_logs");
    if (signals == null || logs == null) return Optional.empty();
    // 只有模型查过的 60 分钟趋势可以回放。
    var trends = new HashMap<String, List<Double>>();
    for (var evidence : run.evidence()) {
      if (!evidence.tool().equals("get_signal_trend") || evidence.data().path("minutes").asInt() != 60) continue;
      var values = new ArrayList<Double>();
      evidence.data().path("points").forEach(p -> values.add(p.path("value").isNumber() ? p.path("value").asDouble() : null));
      trends.put(evidence.data().path("signal").asText(), values);
    }
    String title = IncidentReviews.title(review.actual()) + "：" + review.resolution();
    return Optional.of(new LiveCase(
      review.runId(),
      title.substring(0, Math.min(title.length(), 60)),
      review.service(),
      LiveCause.parse(review.actual()).orElse(LiveCause.UNKNOWN).name(),
      List.of(),
      run.evidence().getFirst().collectedAt(),
      signals,
      logs,
      trends
    ));
  }
}
