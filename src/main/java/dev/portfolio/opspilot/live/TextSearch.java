package dev.portfolio.opspilot.live;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 内存中的 BM25 关键词检索，与语义检索合并后使用，见 {@link HybridSearch}。
 *
 * <p>英文按单词、中文按相邻两字切分，不依赖分词库，也不调用 embedding 服务。
 */
final class TextSearch<T> {

  /** identifier 表示命中了类名、字段名或错误码这类标识，而不只是常见的词。 */
  record Hit<T>(T item, double score, boolean identifier) {}

  private record Indexed<T>(T item, Map<String, Integer> terms, int length) {}

  private static final double K1 = 1.2;
  private static final double B = 0.75;
  private static final Pattern WORD = Pattern.compile("[a-z0-9_]+|[\\u4e00-\\u9fff]+");
  /** 带数字、下划线或大小写相间的英文，例如 503、pool_pending、UnknownHostException。 */
  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_]*(?:[0-9_]|[a-z][A-Z])[A-Za-z0-9_]*");

  private final List<Indexed<T>> index;
  private final double averageLength;

  TextSearch(List<T> items, Function<T, String> text) {
    index = items
      .stream()
      .map(item -> {
        var tokens = tokens(text.apply(item));
        var terms = new HashMap<String, Integer>();
        tokens.forEach(t -> terms.merge(t, 1, Integer::sum));
        return new Indexed<>(item, terms, tokens.size());
      })
      .toList();
    averageLength = index.stream().mapToInt(Indexed::length).average().orElse(1);
  }

  /** 没有任何词命中的内容不返回，不用无关内容凑数。 */
  List<Hit<T>> search(String query, int limit) {
    var terms = new LinkedHashSet<>(tokens(query));
    var identifiers = IDENTIFIER.matcher(query).results().map(m -> m.group().toLowerCase(Locale.ROOT)).toList();
    return index
      .stream()
      .map(d -> new Hit<>(d.item(), score(d, terms), identifiers.stream().anyMatch(d.terms()::containsKey)))
      .filter(h -> h.score() > 0)
      .sorted(Comparator.comparingDouble((Hit<T> h) -> h.score()).reversed())
      .limit(limit)
      .toList();
  }

  private double score(Indexed<T> doc, Set<String> query) {
    double total = 0;
    for (String term : query) {
      int frequency = doc.terms().getOrDefault(term, 0);
      if (frequency == 0) continue;
      long containing = index.stream().filter(d -> d.terms().containsKey(term)).count();
      double idf = Math.log(1 + (index.size() - containing + 0.5) / (containing + 0.5));
      total += (idf * frequency * (K1 + 1)) / (frequency + K1 * (1 - B + (B * doc.length()) / averageLength));
    }
    return Math.round(total * 1000) / 1000.0;
  }

  static List<String> tokens(String text) {
    var result = new ArrayList<String>();
    var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
    while (matcher.find()) {
      String word = matcher.group();
      if (word.charAt(0) < 0x4e00) {
        result.add(word);
        // SLOW_DATABASE 这样的编号也能用 slow database 查到。
        if (word.contains("_")) result.addAll(List.of(word.split("_+")));
      } else if (word.length() == 1) result.add(word);
      else for (int i = 0; i + 1 < word.length(); i++) result.add(word.substring(i, i + 2));
    }
    return result;
  }
}
