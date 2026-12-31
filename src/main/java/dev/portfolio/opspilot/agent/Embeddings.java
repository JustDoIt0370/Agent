package dev.portfolio.opspilot.agent;

import dev.portfolio.opspilot.runtime.ResourceShutdown;
import dev.portfolio.opspilot.workflow.DocumentStore;
import jakarta.annotation.PreDestroy;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.*;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 通过 Spring AI 调用兼容 OpenAI 协议的向量模型，把文字变成向量，意思越接近的文字，向量的夹角越小。
 *
 * <p>检索不能因为它变慢或出错：
 * <ul>
 *   <li>资料的向量在后台计算，没有算好之前检索只用关键词；算过的存进 H2，重启后不用重算。</li>
 *   <li>查询语句的向量最多等 3 秒；失败后停用 1 分钟，其间只用关键词，不让每次诊断都等到超时。</li>
 * </ul>
 */
@Component
public class Embeddings {

  private static final Logger log = LoggerFactory.getLogger(Embeddings.class);
  /** 百炼的 text-embedding-v4 每次最多接受 10 条。 */
  private static final int BATCH = 10;
  /** 现象写在开头，太长的只取前面一段；本机部署的模型往往只接受 512 个 token。 */
  private static final int LENGTH = 400;
  private static final Duration PAUSE = Duration.ofMinutes(1);
  private static final String STORED = "vector";

  private final EmbeddingSettings settings;
  private final DocumentStore store;
  private final HttpClient client;
  private final EmbeddingModel forQueries;
  private final EmbeddingModel forDocuments;
  private final Map<String, float[]> known = new ConcurrentHashMap<>();
  private final Set<String> pending = ConcurrentHashMap.newKeySet();
  private final ExecutorService worker = Executors.newSingleThreadExecutor(ResourceShutdown.threads("embedding"));
  private volatile Instant pausedUntil = Instant.EPOCH;

  @Autowired
  public Embeddings(EmbeddingSettings settings, AgentSettings agent, DocumentStore store) {
    this(settings.orSameAs(agent), store);
  }

  public Embeddings(EmbeddingSettings settings, DocumentStore store) {
    this.settings = settings;
    this.store = store;
    client = settings.configured() ? HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build() : null;
    forQueries = settings.configured() ? model(Duration.ofSeconds(3)) : null;
    forDocuments = settings.configured() ? model(Duration.ofSeconds(60)) : null;
  }

  private EmbeddingModel model(Duration timeout) {
    var factory = new JdkClientHttpRequestFactory(client);
    factory.setReadTimeout(timeout);
    var api = OpenAiApi.builder()
      .baseUrl(settings.baseUrl())
      // 本机部署的模型通常不需要密钥，但不能传空值。
      .apiKey(settings.apiKey().isEmpty() ? "none" : settings.apiKey())
      .restClientBuilder(RestClient.builder().requestFactory(factory))
      .build();
    return new OpenAiEmbeddingModel(
      api,
      MetadataMode.NONE,
      OpenAiEmbeddingOptions.builder().model(settings.model()).build(),
      RetryTemplate.builder().maxAttempts(1).build()
    );
  }

  public boolean configured() {
    return settings.configured();
  }

  public String model() {
    return settings.model();
  }

  public double minSimilarity() {
    return settings.minSimilarity();
  }

  /** 查询语句的向量；没有配置、停用期间或调用失败时为空，由调用方只用关键词。 */
  public Optional<float[]> of(String query) {
    if (known.containsKey(query)) return known(query);
    if (!configured() || paused()) return Optional.empty();
    try {
      return Optional.of(forQueries.embed(query));
    } catch (RuntimeException e) {
      pause(e);
      return Optional.empty();
    }
  }

  /** 已经算好的向量；没有算好时为空。 */
  public Optional<float[]> known(String text) {
    return Optional.ofNullable(known.get(text));
  }

  /** 在后台计算还没有的向量，不等结果；失败的下次检索时再试。 */
  public void prepare(Collection<String> texts) {
    if (!configured() || paused()) return;
    var missing = texts.stream().filter(t -> !known.containsKey(t) && pending.add(t)).toList();
    if (missing.isEmpty()) return;
    worker.execute(() -> {
      try {
        compute(missing);
      } catch (RuntimeException e) {
        pause(e);
      } finally {
        missing.forEach(pending::remove);
      }
    });
  }

  /** 计算并等待结果，失败时抛出异常；用于检索评测。 */
  public synchronized void compute(Collection<String> texts) {
    var missing = new ArrayList<String>();
    for (String text : new LinkedHashSet<>(texts)) {
      if (known.containsKey(text)) continue;
      try {
        known.put(text, store.get(STORED, key(text), float[].class));
      } catch (NoSuchElementException e) {
        missing.add(text);
      }
    }
    for (int from = 0; from < missing.size(); from += BATCH) {
      var batch = missing.subList(from, Math.min(from + BATCH, missing.size()));
      var vectors = forDocuments.embed(batch.stream().map(t -> t.substring(0, Math.min(t.length(), LENGTH))).toList());
      for (int i = 0; i < batch.size(); i++) {
        store.save(STORED, key(batch.get(i)), vectors.get(i));
        known.put(batch.get(i), vectors.get(i));
      }
    }
    if (!missing.isEmpty()) log.info("Embedded {} texts with {}", missing.size(), settings.model());
  }

  /** 余弦相似度，1 表示方向相同。 */
  public static double similarity(float[] a, float[] b) {
    double dot = 0;
    double lengthA = 0;
    double lengthB = 0;
    for (int i = 0; i < Math.min(a.length, b.length); i++) {
      dot += a[i] * b[i];
      lengthA += a[i] * a[i];
      lengthB += b[i] * b[i];
    }
    return lengthA == 0 || lengthB == 0 ? 0 : dot / Math.sqrt(lengthA * lengthB);
  }

  private boolean paused() {
    return Instant.now().isBefore(pausedUntil);
  }

  private void pause(RuntimeException e) {
    pausedUntil = Instant.now().plus(PAUSE);
    log.warn("Embedding service failed, searching by keywords only for {}s: {}", PAUSE.toSeconds(), e.toString());
  }

  /** 换了模型，同一段文字也要重算。 */
  private String key(String text) {
    try {
      var digest = MessageDigest.getInstance("SHA-256").digest((settings.model() + "\n" + text).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @PreDestroy
  void close() {
    ResourceShutdown.stop(worker);
    ResourceShutdown.stop(client);
  }
}
