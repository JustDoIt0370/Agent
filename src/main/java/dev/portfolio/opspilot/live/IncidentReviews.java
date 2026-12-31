package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.agent.Embeddings;
import dev.portfolio.opspilot.agent.Investigation;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Component;

/**
 * 值班人员对诊断的确认：实际原因和处理方式。用来统计判断正确率，并供以后的调查检索同类故障。
 *
 * <p>只检索人工确认过的记录。未经确认的结论不进入历史，否则一次误判会被后续调查反复引用。
 */
@Component
public class IncidentReviews {

  /** 不属于任何内置分类的原因，例如磁盘写满。 */
  static final String OTHER = "OTHER";

  public enum Verdict {
    CORRECT,
    WRONG,
    /** 诊断没有给出原因，转给了人工；不计入正确率。 */
    HANDED_OFF,
  }

  /** predicted 是诊断给出的分类，actual 是人工确认的分类。 */
  public record Review(
    String runId,
    String service,
    String mode,
    String symptom,
    String predicted,
    String actual,
    String resolution,
    Verdict verdict,
    long durationMs,
    Integer tokens,
    Instant reviewedAt
  ) {}

  public record PastIncident(String runId, Instant reviewedAt, String symptom, String actualCause, String resolution) {}

  /** accuracy 只统计给出了明确结论的诊断；没有这类记录时为 null。 */
  public record Quality(
    String mode,
    int reviewed,
    int correct,
    int wrong,
    int handedOff,
    Double accuracy,
    long meanDurationMs,
    Long meanTokens
  ) {}

  private final DocumentStore store;
  private final Embeddings embeddings;

  public IncidentReviews(DocumentStore store, Embeddings embeddings) {
    this.store = store;
    this.embeddings = embeddings;
    embeddings.prepare(all().stream().map(IncidentReviews::meaning).toList());
  }

  public Review save(Investigation run, String actual, String resolution) {
    if (!run.windowId().startsWith(LiveDesk.TARGET) || run.diagnosis() == null) throw new IllegalStateException(
      "只能确认真实服务中已经完成的诊断"
    );
    if (!actual.equals(OTHER) && LiveCause.parse(actual).filter(c -> c != LiveCause.UNKNOWN).isEmpty()) {
      throw new IllegalArgumentException("请选择实际原因");
    }
    String predicted = run.diagnosis().causeCode();
    var verdict = predicted.equals(LiveCause.UNKNOWN.name())
      ? Verdict.HANDED_OFF
      : predicted.equals(actual) ? Verdict.CORRECT : Verdict.WRONG;
    Integer tokens = run.inputTokens() == null || run.outputTokens() == null ? null : run.inputTokens() + run.outputTokens();
    var review = new Review(
      run.id(),
      run.windowId().substring(LiveDesk.TARGET.length()),
      // 完成了但带有错误说明，表示模型没有给出结论，由规则接手，这次判断算规则的。
      run.error() == null ? run.mode() : "BASELINE",
      run.question() + "\n" + run.diagnosis().summary(),
      predicted,
      actual,
      LogReader.redact(resolution.strip()),
      verdict,
      run.durationMs(),
      tokens,
      Instant.now()
    );
    store.save("review", run.id(), review);
    embeddings.prepare(List.of(meaning(review)));
    return review;
  }

  public Optional<Review> find(String runId) {
    try {
      return Optional.of(store.get("review", runId, Review.class));
    } catch (NoSuchElementException e) {
      return Optional.empty();
    }
  }

  /** 检索同一服务最近 100 条确认记录，最多返回 3 条。 */
  public List<PastIncident> search(String service, String query) {
    var past = all().stream().filter(r -> r.service().equals(service)).toList();
    return new HybridSearch<>(past, r -> r.actual() + " " + title(r.actual()) + " " + r.symptom() + " " + r.resolution(), IncidentReviews::meaning, embeddings)
      .search(query, 3)
      .stream()
      .map(h -> {
        var r = h.item();
        String symptom = r.symptom().substring(0, Math.min(r.symptom().length(), 300));
        return new PastIncident(r.runId(), r.reviewedAt(), symptom, r.actual(), r.resolution());
      })
      .toList();
  }

  /** 人工填写的原因和处理方式最能说明这次故障，放在最前面；诊断结论多是数字，放在后面。 */
  private static String meaning(Review r) {
    return title(r.actual()) + "\n" + r.resolution() + "\n" + r.symptom();
  }

  /** 按诊断方式分别统计最近 100 条确认记录。 */
  public List<Quality> quality() {
    var byMode = new TreeMap<String, List<Review>>();
    all().forEach(r -> byMode.computeIfAbsent(r.mode(), k -> new ArrayList<>()).add(r));
    return byMode
      .entrySet()
      .stream()
      .map(e -> quality(e.getKey(), e.getValue()))
      .toList();
  }

  public List<Review> all() {
    return store.list("review", Review.class);
  }

  private static Quality quality(String mode, List<Review> reviews) {
    int correct = count(reviews, Verdict.CORRECT);
    int wrong = count(reviews, Verdict.WRONG);
    var tokens = reviews.stream().map(Review::tokens).filter(Objects::nonNull).mapToInt(Integer::intValue).average();
    return new Quality(
      mode,
      reviews.size(),
      correct,
      wrong,
      count(reviews, Verdict.HANDED_OFF),
      correct + wrong == 0 ? null : (double) correct / (correct + wrong),
      Math.round(reviews.stream().mapToLong(Review::durationMs).average().orElse(0)),
      tokens.isPresent() ? Math.round(tokens.getAsDouble()) : null
    );
  }

  private static int count(List<Review> reviews, Verdict verdict) {
    return (int) reviews.stream().filter(r -> r.verdict() == verdict).count();
  }

  static String title(String cause) {
    return LiveCause.parse(cause).map(LiveCause::title).orElse("其他原因");
  }
}
