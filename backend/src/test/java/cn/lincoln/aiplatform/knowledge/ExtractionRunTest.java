package cn.lincoln.aiplatform.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.lincoln.aiplatform.knowledge.infrastructure.JdbcExtractionRunRepository;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 一个库同时只能有一个 ACTIVE、一个 RUNNING 的抽取运行 —— 真 PG。
 *
 * <h3>★ 要防的是什么</h3>
 *
 * <p>「重建图谱」是异步的：用户在界面上点两下、或者两个管理员同时点，就可能并发出两个 run。两个 run
 * 各自删旧的、写新的，结果是**你删我的、我删你的**，库里剩下半套实体，而每一个请求的返回都是 200。
 *
 * <p>这条约束放在**数据库**而不是应用层：应用层的「先查有没有 RUNNING 再插」在并发下必然漏， 而且漏了不报错 —— 这正是本项目反复栽的那个形态。
 *
 * <h3>★ 为什么断言打在唯一索引上，而不是打在服务方法上</h3>
 *
 * <p>服务方法可以绕过（脚本、后台任务、将来另一个入口）；部分唯一索引绕不过。判据放在最下面那一层， 上面无论加多少入口都还是对的。
 */
@SpringBootTest
@Testcontainers
class ExtractionRunTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @Autowired JdbcTemplate jdbc;

  private final UUID kb = UUID.randomUUID();

  @AfterEach
  void cleanUp() {
    jdbc.update("delete from kb_extraction_run where kb_id = ?", kb);
  }

  private UUID insert(String status) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into kb_extraction_run (id, kb_id, status, trigger) values (?, ?, ?, 'REBUILD')",
        id,
        kb,
        status);
    return id;
  }

  @Test
  void onlyOneActiveRunPerKnowledgeBase() {
    UUID first = insert("ACTIVE");

    assertThatThrownBy(() -> insert("ACTIVE"))
        .as("★★ 第二个 ACTIVE 必须被数据库挡住 —— 否则两个 run 都认为自己是当前版本，" + "图谱与检索会各读一份，而两边都不报错")
        .isInstanceOf(DuplicateKeyException.class);

    assertThat(
            jdbc.queryForObject(
                "select count(*) from kb_extraction_run where kb_id = ? and status = 'ACTIVE'",
                Integer.class,
                kb))
        .as("第一个 ACTIVE 不受影响")
        .isEqualTo(1);
    assertThat(first).isNotNull();
  }

  @Test
  void onlyOneRunningRunPerKnowledgeBase() {
    insert("RUNNING");

    assertThatThrownBy(() -> insert("RUNNING"))
        .as("★★ 第二个 RUNNING 必须被挡住 —— 两个 run 并发删写同一批实体，结果谁都拼不出完整一版")
        .isInstanceOf(DuplicateKeyException.class);
  }

  @Test
  void retiredAndFailedRunsHaveNoLimit() {
    // RETIRED / FAILED 是历史痕迹，条数不该被限制 —— 否则跑失败几次之后再也重建不了。
    insert("RETIRED");
    insert("RETIRED");
    insert("FAILED");
    insert("FAILED");

    assertThat(
            jdbc.queryForObject(
                "select count(*) from kb_extraction_run where kb_id = ?", Integer.class, kb))
        .isEqualTo(4);
  }

  /**
   * 切换版本时，原来那条 ACTIVE 必须变成 RETIRED。
   *
   * <p>这两步在同一个事务里、并且顺序不能反：先退休旧的、再切新的。反过来的话会撞"每库至多一个 ACTIVE"的唯一索引 —— 用户看到的是"重建失败"，而实际上数据都是好的，只是顺序问题。
   */
  @Test
  void activatingARunRetiresThePreviousOne() {
    JdbcExtractionRunRepository runs = new JdbcExtractionRunRepository(jdbc);

    UUID old = runs.start(kb, "UPLOAD", "rules+v1", "null");
    runs.activate(old);
    // 模拟"跑过一次、已经切成当前版本"的状态。
    UUID fresh = runs.start(kb, "REBUILD", "rules+v2", "null");
    runs.activate(fresh);

    assertThat(runs.active(kb).orElseThrow().id()).as("当前版本换成新的那条").isEqualTo(fresh);
    assertThat(
            jdbc.queryForObject(
                "select status from kb_extraction_run where id = ?", String.class, old))
        .as("旧的那条必须是 RETIRED —— 否则它还会被当成「当前版本」，两条并存")
        .isEqualTo("RETIRED");
  }

  /**
   * 反证：把索引拿掉，两条 ACTIVE 就能并存。
   *
   * <p>这条跑的是"如果没有这条约束会怎样"—— 它是前三条测试的**反证**：前三条绿，可能因为别的原因 （比如触发顺序），只有这条证明「挡住并发的是那个部分唯一索引本身」。
   */
  @Test
  void withoutTheUniqueIndexTwoActiveRunsWouldCoexist() {
    jdbc.execute("drop index uq_kb_extraction_run_active");
    try {
      insert("ACTIVE");
      insert("ACTIVE");
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from kb_extraction_run where kb_id = ? and status = 'ACTIVE'",
                  Integer.class,
                  kb))
          .as("没有部分唯一索引时，两条 ACTIVE 会并存 —— 这就是索引存在与否的差别")
          .isEqualTo(2);
    } finally {
      // 先把重复的那条删掉再建索引 —— 否则 create unique index 会因"已有两条 ACTIVE"失败，
      // 测试报的是 ERROR 而不是"反证成功"。
      jdbc.update(
          "delete from kb_extraction_run where kb_id = ? and status = 'ACTIVE' and id not in"
              + " (select id from kb_extraction_run where kb_id = ? and status = 'ACTIVE' limit 1)",
          kb,
          kb);
      jdbc.execute(
          "create unique index uq_kb_extraction_run_active"
              + " on kb_extraction_run (kb_id) where status = 'ACTIVE'");
    }
  }

  @Test
  void differentKnowledgeBasesDoNotBlockEachOther() {
    insert("ACTIVE");

    UUID other = UUID.randomUUID();
    try {
      jdbc.update(
          "insert into kb_extraction_run (id, kb_id, status, trigger) values (?, ?, 'ACTIVE',"
              + " 'REBUILD')",
          UUID.randomUUID(),
          other);
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from kb_extraction_run where kb_id = ? and status = 'ACTIVE'",
                  Integer.class,
                  other))
          .as("约束是按库的，不是全局的 —— 否则一个库在重建，别的库也别想动")
          .isEqualTo(1);
    } finally {
      jdbc.update("delete from kb_extraction_run where kb_id = ?", other);
    }
  }
}
