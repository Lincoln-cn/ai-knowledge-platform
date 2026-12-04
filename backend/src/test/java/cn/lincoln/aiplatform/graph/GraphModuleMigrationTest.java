package cn.lincoln.aiplatform.graph;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.support.PostgresImage;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 空库迁移用例（2026-12-03 图谱独立成模块时要求的验收之一）。
 *
 * <p>★ 为什么单独一条：`V139` 把 7 张表从 `kb_*` 物理改名成 `gr_*`，并去掉了全部外键。这类迁移 <strong>只在空库与旧库两条路上都走通</strong>才算数：
 *
 * <ul>
 *   <li>空库：全部迁移按顺序跑完不报错，且最终只留下 `gr_*`（不是"两张表都在"）；
 *   <li>旧库：本机开发库升级（手工验证过）—— 迁移一旦有 DROP 顺序问题，旧库会立刻失败。
 * </ul>
 *
 * <p>它不启动 Spring：只要一个空 Postgres 和一份迁移目录。这样它不会因为应用上下文里的 bean 变化而 假绿/假红，测的就是"这堆 SQL 本身"。
 */
@Testcontainers
class GraphModuleMigrationTest {

  @Container static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @Test
  void emptyDatabaseKeepsOnlyGraphTables() throws Exception {
    // 空库迁移后只有 gr_ 表，旧表名一个不剩
    Flyway flyway =
        Flyway.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration")
            .load();
    flyway.migrate();

    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      List<String> grTables = tablesLike(connection, "gr\\_%");
      assertThat(grTables)
          .as("改名后的 7 张表必须都在（缺一张说明 V139 里某条 rename 被跳过）")
          .contains(
              "gr_entity",
              "gr_entity_alias",
              "gr_entity_mention",
              "gr_entity_dict",
              "gr_entity_merge_dismiss",
              "gr_relation",
              "gr_extraction_run");

      assertThat(tablesLike(connection, "kb\\_entity%"))
          .as("旧表名必须一个不剩：两张表同时存在等于'改名没做完'，读写会分叉")
          .isEmpty();
      assertThat(tablesLike(connection, "kb\\_relation%"))
          .as("kb_relation 必须已改名成 gr_relation")
          .isEmpty();
    }
  }

  /** 列出表名与给定 pattern 匹配的普通表（不含视图，视图在本迁移里刻意不建）。 */
  private static List<String> tablesLike(Connection connection, String pattern) throws Exception {
    List<String> names = new ArrayList<>();
    try (var statement =
        connection.prepareStatement(
            "select table_name from information_schema.tables where table_schema = 'public' and"
                + " table_type = 'BASE TABLE' and table_name like ?")) {
      statement.setString(1, pattern);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          names.add(rows.getString(1));
        }
      }
    }
    return names;
  }
}
