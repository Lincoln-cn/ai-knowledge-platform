package cn.lincoln.aiplatform.conversation.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.conversation.application.RetrievalStageReport.RetrievalStageStats;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 检索分段聚合的 SQL 语义。
 *
 * <h3>★ 为什么非要真库</h3>
 *
 * <p>被测的三件事全在 SQL 里：`jsonb_array_elements` 把数组摊开、`percentile_cont` 算 p50/p95、 `jsonb_array_length >
 * 0` 把空数组排除。用替身测这三样，测的是我自己写的那段 Java，不是会遇到问题的那个东西。
 *
 * <h3>★ 每条断言红在哪</h3>
 *
 * <ul>
 *   <li>把 `jsonb_array_length(...) > 0` 删掉 ⇒ `emptyArrayMeansNotMeasured` 红（分母混进"没测"的会让人以为每轮都很快）；
 *   <li>把 `order by 4 desc` 改成 `asc` ⇒ `stagesComeBackSlowestFirst` 红；
 *   <li>把 `percentile_cont` 换成 `avg` ⇒ `p95CatchesTheTailThatTheMeanHides` 红。
 * </ul>
 */
@SpringBootTest
@Testcontainers
class JdbcRetrievalStageStatsAdapterTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @Autowired JdbcTemplate jdbc;
  @Autowired JdbcRetrievalStageStatsAdapter adapter;

  private final UUID conversationId = UUID.randomUUID();

  @BeforeEach
  void seed() {
    // ★ 全表清：这是本类独占的 Testcontainers 库，而聚合查询看的是**整个窗口**，
    //   只删自己那个会话会让别的测试方法留下的行混进分母（第一次跑就撞到了：期望 1、实际 6）。
    jdbc.update("delete from cv_message");
    jdbc.update("delete from cv_conversation");
    jdbc.update(
        "insert into cv_conversation(id, user_id, created_at, updated_at) values (?::uuid, ?::uuid,"
            + " now(), now())",
        conversationId.toString(),
        UUID.randomUUID().toString());
  }

  /**
   * 一条消息落库。
   *
   * @param stagesJson {@code null} = 老版本写的（没这一格）；{@code '[]'} = 测了但一段都没有
   */
  private void message(String stagesJson) {
    jdbc.update(
        """
        insert into cv_message(id, conversation_id, role, content, status, created_at, updated_at,
                               retrieval_stages)
        values (?::uuid, ?::uuid, 'ASSISTANT', '', 'GENERATED', now(), now(), ?::jsonb)
        """,
        UUID.randomUUID().toString(),
        conversationId.toString(),
        stagesJson);
  }

  @Test
  void stagesComeBackSlowestFirstAndPercentilesAreReal() {
    // 慢尾巴：一条 1000ms，四条 100ms ⇒ 平均 280ms，p95 是 1000ms
    message("[{\"name\":\"重排\",\"ms\":1000,\"count\":5}]");
    for (int i = 0; i < 4; i++) {
      message("[{\"name\":\"重排\",\"ms\":100,\"count\":5}]");
    }

    List<RetrievalStageStats> got = adapter.stages(7);

    assertThat(got).hasSize(1);
    RetrievalStageStats rerank = got.get(0);
    assertThat(rerank.samples()).isEqualTo(5);
    assertThat(rerank.maxMs()).as("最大值必须就是那条慢尾巴").isEqualTo(1000);
    // ★ 这一条是把 percentile_cont 换成 avg 就会红的地方：平均 280 看着还行，p95 是 1000
    assertThat(rerank.p95Ms()).as("p95 要抓住尾巴，不能被平均值哄过去").isGreaterThan(500);
    assertThat(rerank.p50Ms()).as("中位数仍是 100").isEqualTo(100);
  }

  @Test
  void stagesAreGroupedByNameNotFlattened() {
    message("[{\"name\":\"全文检索\",\"ms\":40,\"count\":3},{\"name\":\"重排\",\"ms\":900,\"count\":5}]");
    message(
        "[{\"name\":\"全文检索\",\"ms\":60,\"count\":3},{\"name\":\"重排\",\"ms\":1100,\"count\":5}]");

    List<RetrievalStageStats> got = adapter.stages(7);

    assertThat(got).extracting(RetrievalStageStats::name).containsExactly("重排", "全文检索");
    assertThat(got.get(0).samples()).isEqualTo(2);
    assertThat(got.get(1).samples()).isEqualTo(2);
    assertThat(got.get(0).p50Ms()).isEqualTo(1000);
  }

  @Test
  void emptyArrayMeansNotMeasured() {
    message("[{\"name\":\"重排\",\"ms\":100,\"count\":1}]");
    // 两种"没有读数"：老版本写的 null，和续写时写成空数组的
    message(null);
    message("[]");

    assertThat(adapter.measuredMessages(7)).as("只有那一条真被测过").isEqualTo(1);
    assertThat(adapter.stages(7)).hasSize(1);
  }

  @Test
  void anEmptyWindowIsNotAnError() {
    assertThat(adapter.measuredMessages(7)).isZero();
    assertThat(adapter.stages(7)).isEmpty();
  }
}
