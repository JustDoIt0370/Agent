package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.OpsPilotApplication;
import dev.portfolio.opspilot.agent.Embeddings;
import java.io.IOException;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.boot.*;
import org.springframework.core.io.ClassPathResource;

/**
 * 检索评测，命令行参数 {@code --eval-search}：每个问题都标好了该找到哪本手册，比较只用关键词、只用语义和两路合并的效果。
 *
 * <p>改手册、换向量模型或调整相似度下限之后重跑一遍，就知道检索变好还是变差。
 */
public final class SearchEval {

  /** expected 为空表示没有对应的手册，什么都不返回才是对的。 */
  record Question(String group, String question, String expected) {}

  /** first 是第 1 名就正确的比例，top3 是前 3 名里有正确手册的比例；mrr 是正确手册名次倒数的平均值，排得越靠前越接近 1。 */
  record Score(double first, double top3, double mrr) {}

  private static final int DEPTH = 10;

  private final LiveRunbooks runbooks;
  private final Embeddings embeddings;
  private final List<Question> questions;

  SearchEval(LiveRunbooks runbooks, Embeddings embeddings, List<Question> questions) {
    this.runbooks = runbooks;
    this.embeddings = embeddings;
    this.questions = questions;
  }

  public static void run() throws IOException {
    var app = new SpringApplication(OpsPilotApplication.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    app.setBannerMode(Banner.Mode.OFF);
    // 用内存数据库，不影响正在运行的服务。
    try (var context = app.run("--spring.datasource.url=jdbc:h2:mem:eval_search", "--logging.level.root=ERROR")) {
      var eval = new SearchEval(
        context.getBean(LiveRunbooks.class),
        context.getBean(Embeddings.class),
        questions(context.getBean(ObjectMapper.class))
      );
      System.out.println(eval.report());
    }
  }

  static List<Question> questions(ObjectMapper json) throws IOException {
    return List.of(json.readValue(new ClassPathResource("eval/search-questions.json").getContentAsByteArray(), Question[].class));
  }

  /** 结果是 Markdown 表格，可以直接贴进文档。 */
  String report() {
    var methods = new LinkedHashMap<String, Function<String, List<String>>>();
    methods.put("只用关键词", q -> ids(runbooks.search(q, DEPTH, false)));
    if (embeddings.configured()) {
      var texts = new ArrayList<>(runbooks.all().stream().map(LiveRunbooks.Runbook::symptom).toList());
      questions.forEach(q -> texts.add(q.question()));
      // 先算好全部向量：中途失败要报错退出，不能悄悄退回关键词，得出错误的结果。
      embeddings.compute(texts);
      methods.put("只用语义", this::semantic);
      methods.put("两路合并", q -> ids(runbooks.search(q, DEPTH, true)));
    }
    var answerable = questions.stream().filter(q -> !q.expected().isEmpty()).toList();
    var unrelated = questions.stream().filter(q -> q.expected().isEmpty()).toList();
    var lines = new ArrayList<String>();
    lines.add("手册 " + runbooks.all().size() + " 本，问题 " + questions.size() + " 条，向量模型：" + (embeddings.configured() ? embeddings.model() : "没有配置") + "\n");
    lines.add("| 问题 | 方法 | 第 1 名就正确 | 前 3 名里有 | MRR |");
    lines.add("| --- | --- | --- | --- | --- |");
    answerable.stream().collect(Collectors.groupingBy(Question::group, LinkedHashMap::new, Collectors.toList())).forEach((group, items) ->
      methods.forEach((name, method) -> {
        var score = score(items, method);
        lines.add(String.format(Locale.ROOT, "| %s（%d 条） | %s | %.0f%% | %.0f%% | %.3f |", group, items.size(), name, score.first() * 100, score.top3() * 100, score.mrr()));
      })
    );
    lines.add("");
    methods.forEach((name, method) -> {
      long wrong = unrelated.stream().filter(q -> !method.apply(q.question()).isEmpty()).count();
      lines.add("与故障无关的 " + unrelated.size() + " 个问题，" + name + "时有 " + wrong + " 个错误地返回了手册。");
    });
    if (embeddings.configured()) lines.add(similarities(answerable, unrelated));
    var current = methods.lastEntry();
    lines.add("\n" + current.getKey() + "时，前 3 名里没有正确手册的问题：");
    for (var q : answerable) {
      var found = current.getValue().apply(q.question());
      if (!found.stream().limit(3).toList().contains(q.expected())) lines.add("- " + q.question() + "（应为 " + q.expected() + "，实际 " + found.stream().limit(3).toList() + "）");
    }
    return String.join("\n", lines);
  }

  static Score score(List<Question> questions, Function<String, List<String>> method) {
    double first = 0;
    double top3 = 0;
    double reciprocal = 0;
    for (var q : questions) {
      int position = method.apply(q.question()).indexOf(q.expected());
      if (position == 0) first++;
      if (position >= 0 && position < 3) top3++;
      if (position >= 0) reciprocal += 1.0 / (position + 1);
    }
    return new Score(first / questions.size(), top3 / questions.size(), reciprocal / questions.size());
  }

  private List<String> semantic(String question) {
    return runbooks
      .all()
      .stream()
      .filter(b -> similarity(question, b) >= embeddings.minSimilarity())
      .sorted(Comparator.comparingDouble((LiveRunbooks.Runbook b) -> similarity(question, b)).reversed())
      .limit(DEPTH)
      .map(LiveRunbooks.Runbook::id)
      .toList();
  }

  /** 下限要能把两边分开：低于多数正确手册，高于无关的问题。 */
  private String similarities(List<Question> answerable, List<Question> unrelated) {
    var right = answerable.stream().mapToDouble(q -> similarity(q.question(), runbooks.find(q.expected()).orElseThrow())).sorted().toArray();
    double highest = unrelated.stream().flatMap(q -> runbooks.all().stream().map(b -> similarity(q.question(), b))).max(Double::compare).orElse(0.0);
    return String.format(
      Locale.ROOT,
      "相似度：正确的手册最低 %.2f，十分之九高于 %.2f；无关的问题最高 %.2f；当前下限 %.2f。",
      right[0], right[right.length / 10], highest, embeddings.minSimilarity()
    );
  }

  private double similarity(String question, LiveRunbooks.Runbook book) {
    return Embeddings.similarity(embeddings.known(question).orElseThrow(), embeddings.known(book.symptom()).orElseThrow());
  }

  private static List<String> ids(List<LiveRunbooks.Hit> hits) {
    return hits.stream().map(LiveRunbooks.Hit::id).toList();
  }
}
