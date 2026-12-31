package dev.portfolio.opspilot.live;

import static org.assertj.core.api.Assertions.*;

import dev.portfolio.opspilot.agent.*;
import dev.portfolio.opspilot.live.HybridSearch.*;
import dev.portfolio.opspilot.workflow.DocumentStore;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;

class HybridSearchTest {

  private static final String REPLICA = "主从延迟，读到旧数据";
  private static final String LOCK = "等行锁超时，有长事务没有提交";
  private static final String DISK = "磁盘写满，ERR_DISK_07";

  private final DocumentStore store = LiveFixture.store();
  private EmbeddingFixture model;

  @BeforeEach
  void start() throws Exception {
    model = new EmbeddingFixture(List.of(List.of("主从", "一刷新又变回去"), List.of("行锁", "忘了提交"), List.of("磁盘", "写不进去")));
  }

  @AfterEach
  void stop() {
    model.close();
  }

  private HybridSearch<String> search(Embeddings embeddings) {
    var items = List.of(REPLICA, LOCK, DISK);
    var search = new HybridSearch<>(items, t -> t, t -> t, embeddings);
    embeddings.compute(items);
    return search;
  }

  @Test
  void findsTheSameMeaningInOtherWordsAndDropsAccidentalMatches() {
    var search = search(new Embeddings(model.settings(), store));
    // 没有一个词相同，关键词找不到。
    assertThat(search.keywords("一刷新又变回去了", 3)).isEmpty();
    assertThat(search.search("一刷新又变回去了", 3)).containsExactly(new Hit<>(REPLICA, Source.SEMANTIC));
    assertThat(search.search("行锁一直等", 3)).containsExactly(new Hit<>(LOCK, Source.BOTH));
    // “数据”碰巧出现在手册里，但说的不是同一件事。
    assertThat(search.keywords("帮我导出客户数据", 3)).isNotEmpty();
    assertThat(search.search("帮我导出客户数据", 3)).isEmpty();
    // 错误码说明不了意思，但一定不是碰巧。
    assertThat(search.search("ERR_DISK_07 是什么", 3)).containsExactly(new Hit<>(DISK, Source.KEYWORD));
  }

  @Test
  void fallsBackToKeywordsAndStopsCallingAFailingService() {
    var embeddings = new Embeddings(model.settings(), store);
    var search = search(embeddings);
    model.failing = true;
    int before = model.requests.size();
    assertThat(search.search("行锁一直等", 3)).containsExactly(new Hit<>(LOCK, Source.KEYWORD));
    assertThat(search.search("主从不一致", 3)).containsExactly(new Hit<>(REPLICA, Source.KEYWORD));
    // 第一次失败后停用 1 分钟，不让每次诊断都等。
    assertThat(model.requests).hasSize(before + 1);
    // 检索评测不能悄悄退回关键词，得出错误的结果。
    assertThatThrownBy(() -> embeddings.compute(List.of("新的内容"))).isInstanceOf(RuntimeException.class);
  }

  @Test
  void vectorsAreStoredAndRequestedInSmallBatches() {
    var texts = IntStream.range(0, 23).mapToObj(i -> "手册 " + i + "磁盘".repeat(300)).toList();
    new Embeddings(model.settings(), store).compute(texts);
    assertThat(model.requests).extracting(List::size).containsExactly(10, 10, 3);
    assertThat(model.requests.getFirst().getFirst().length()).isLessThanOrEqualTo(400);
    // 重启后从数据库读取，不重新计算。
    var restarted = new Embeddings(model.settings(), store);
    restarted.compute(texts);
    assertThat(model.requests).hasSize(3);
    assertThat(restarted.known(texts.getLast())).isPresent();
    // 换了模型，旧的向量不能混用。
    new Embeddings(new EmbeddingSettings(model.settings().baseUrl(), "", "other", 0.5), store).compute(texts.subList(0, 1));
    assertThat(model.requests).hasSize(4);
  }

  @Test
  void withoutAModelOnlyKeywordsAreUsed() {
    var search = new HybridSearch<>(List.of(REPLICA, LOCK), t -> t, t -> t, LiveFixture.keywordsOnly());
    assertThat(search.search("行锁一直等", 3)).containsExactly(new Hit<>(LOCK, Source.KEYWORD));
    assertThat(search.search("一刷新又变回去了", 3)).isEmpty();
  }
}
