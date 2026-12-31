package dev.portfolio.opspilot.live;

import dev.portfolio.opspilot.agent.Embeddings;
import java.util.*;
import java.util.function.Function;

/**
 * 关键词和语义两路检索，合并后返回，供排查手册和历史故障共用。
 *
 * <p>关键词（{@link TextSearch}）擅长报错原文和编号，换一种说法就找不到；向量（{@link Embeddings}）擅长意思相近、用词不同的描述。
 * 两路的分数含义不同，不能直接相加，所以只看名次：每一路的第 n 名得 1 / (60 + n) 分，加起来排序，这种方法叫 RRF。
 *
 * <p>没有配置向量模型、向量还没有算好或调用失败时，只用关键词。
 */
final class HybridSearch<T> {

  enum Source {
    KEYWORD,
    SEMANTIC,
    BOTH,
  }

  record Hit<T>(T item, Source source) {}

  /** 通用的取值；越大，第一名和后几名的差距越小。 */
  private static final int RANK_CONSTANT = 60;
  /** 每一路取前 10 名参与合并。 */
  private static final int CANDIDATES = 10;

  private final List<T> items;
  private final Function<T, String> meaning;
  private final TextSearch<T> keywords;
  private final Embeddings embeddings;

  /**
   * @param text 用来匹配关键词的全文
   * @param meaning 用来计算向量的部分，应当只有现象和原因：混入命令和步骤，会冲淡意思
   */
  HybridSearch(List<T> items, Function<T, String> text, Function<T, String> meaning, Embeddings embeddings) {
    this.items = items;
    this.meaning = meaning;
    this.embeddings = embeddings;
    keywords = new TextSearch<>(items, text);
    embeddings.prepare(items.stream().map(meaning).toList());
  }

  List<Hit<T>> keywords(String query, int limit) {
    return keywords.search(query, limit).stream().map(h -> new Hit<>(h.item(), Source.KEYWORD)).toList();
  }

  List<Hit<T>> search(String query, int limit) {
    var vector = embeddings.of(query);
    if (vector.isEmpty()) return keywords(query, limit);
    var similarity = new HashMap<T, Double>();
    for (T item : items) {
      embeddings.known(meaning.apply(item)).ifPresent(v -> similarity.put(item, Embeddings.similarity(vector.get(), v)));
    }
    // 语义不相近时，只命中几个常见的词不算数；命中类名、错误码这类标识的仍然保留。
    var exact = keywords
      .search(query, CANDIDATES)
      .stream()
      .filter(h -> h.identifier() || similarity.getOrDefault(h.item(), 1.0) >= embeddings.minSimilarity())
      .map(TextSearch.Hit::item)
      .toList();
    var close = similarity
      .entrySet()
      .stream()
      .filter(e -> e.getValue() >= embeddings.minSimilarity())
      .sorted(Map.Entry.<T, Double>comparingByValue().reversed())
      .limit(CANDIDATES)
      .map(Map.Entry::getKey)
      .toList();
    var scores = new LinkedHashMap<T, Double>();
    for (var ranking : List.of(exact, close)) {
      for (int i = 0; i < ranking.size(); i++) scores.merge(ranking.get(i), 1.0 / (RANK_CONSTANT + i + 1), Double::sum);
    }
    return scores
      .entrySet()
      .stream()
      .sorted(Map.Entry.<T, Double>comparingByValue().reversed())
      .limit(limit)
      .map(e -> new Hit<>(e.getKey(), !close.contains(e.getKey()) ? Source.KEYWORD : exact.contains(e.getKey()) ? Source.BOTH : Source.SEMANTIC))
      .toList();
  }
}
