package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.opspilot.agent.Embeddings;
import dev.portfolio.opspilot.live.SearchEval.Question;
import java.util.*;
import org.junit.jupiter.api.Test;

class SearchEvalTest {

  private final LiveRunbooks books = new LiveRunbooks(LiveFixture.settings(), LiveFixture.keywordsOnly());

  @Test
  void scoresPositionsNotJustHits() {
    var questions = List.of(new Question("g", "a", "X"), new Question("g", "b", "X"), new Question("g", "c", "X"), new Question("g", "d", "X"));
    var ranking = Map.of("a", List.of("X"), "b", List.of("Y", "X"), "c", List.of("Y", "Z", "W", "X"), "d", List.<String>of());
    assertThat(SearchEval.score(questions, ranking::get)).isEqualTo(new SearchEval.Score(0.25, 0.5, (1 + 0.5 + 0.25) / 4));
  }

  @Test
  void everyQuestionPointsToARunbookAndPastedErrorsAreFoundByKeywordsAlone() throws Exception {
    var questions = SearchEval.questions(new ObjectMapper());
    assertThat(questions).extracting(Question::question).doesNotHaveDuplicates();
    assertThat(questions).allSatisfy(q -> assertThat(q.expected().isEmpty() || books.find(q.expected()).isPresent()).as(q.question()).isTrue());
    var errors = questions.stream().filter(q -> q.group().equals("日志原文")).toList();
    assertThat(errors).isNotEmpty().allSatisfy(q -> assertThat(books.search(q.question()).getFirst().id()).isEqualTo(q.expected()));
  }

  @Test
  void reportCoversEveryMethodThatIsConfigured() throws Exception {
    var questions = List.of(
      new Question("口语", "一刷新又变回去了", "LIVE-REPLICA-001"),
      new Question("无关", "什么时候放假", "")
    );
    assertThat(new SearchEval(books, LiveFixture.keywordsOnly(), questions).report())
      .contains("没有配置", "| 口语（1 条） | 只用关键词 |")
      .doesNotContain("两路合并");
    try (var model = new EmbeddingFixture(List.of(List.of("主从延迟", "一刷新又变回去")))) {
      var embeddings = new Embeddings(model.settings(), LiveFixture.store());
      var report = new SearchEval(new LiveRunbooks(LiveFixture.settings(), embeddings), embeddings, questions).report();
      assertThat(report).contains("| 口语（1 条） | 两路合并 | 100% | 100% | 1.000 |", "与故障无关的 1 个问题，两路合并时有 0 个错误地返回了手册。");
    }
  }
}
