package cn.lincoln.aiplatform.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.knowledge.application.EntityDictionaryService;
import cn.lincoln.aiplatform.knowledge.application.EntityExtractor;
import cn.lincoln.aiplatform.knowledge.domain.EntityDictionaryPort;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 字典配置面的判据。
 *
 * <p>★ 这一组只验一件事：**保存下去的东西，抽取器真的读得到**。中间隔着 `kb_entity_dict` 表 →
 * `JdbcEntityDictionaryAdapter.dictionaryOf` 的合并 → `EntityExtractor.Dictionary`
 * 三个形状，任何一处名字写错，界面保存成功而抽取不变。
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class EntityDictionaryWebConfigTest {

  // ★ 必须带 @ServiceConnection（2026-12-03）：漏掉它时 Spring 连的是 application.yml 的
  //   默认 DB_URL（localhost:15433），而容器在随机端口 —— 整包里表现为「容器起来了、上下文却连不上」。
  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private static final UUID KB = UUID.fromString("6b000000-0000-4000-8000-000000000001");

  @Autowired private EntityDictionaryService service;
  @Autowired private EntityDictionaryPort dictionaryPort;
  @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

  @BeforeEach
  void clear() {
    // 字典表对 kb_knowledge_base 有外键 —— 库不存在时保存直接 BatchUpdateException。
    jdbc.update(
        "insert into kb_knowledge_base (id, name, category, import_type, embedding_model_id,"
            + " max_classification, owner_id, created_at, updated_at)"
            + " values (?, '字典配置判据库', '通用', 'LOCAL', gen_random_uuid(), 'PUBLIC',"
            + " gen_random_uuid(), now(), now()) on conflict (id) do nothing",
        KB);
    service.save(
        KB,
        new EntityDictionaryService.Command(List.of(), List.of(), List.of(), List.of(), Map.of()));
  }

  @Test
  void savedSuffixesReachTheExtractor() {
    service.save(
        KB, new EntityDictionaryService.Command(List.of("所", "站"), null, null, null, null));

    EntityExtractor.Dictionary dict = dictionaryPort.dictionaryOf(KB);

    assertThat(dict.orgSuffixes())
        .as("★★ 保存的后缀必须进到抽取器看到的字典里 —— 这一条红了就是「界面能存、抽取不认」")
        .contains("所", "站");
  }

  @Test
  void nullGroupIsLeftAlone() {
    service.save(KB, new EntityDictionaryService.Command(List.of("所"), null, null, null, null));
    service.save(KB, new EntityDictionaryService.Command(null, null, null, List.of("张三"), null));

    EntityExtractor.Dictionary dict = dictionaryPort.dictionaryOf(KB);

    assertThat(dict.orgSuffixes()).as("只改人名清单，不该把机构后缀清掉").contains("所");
    assertThat(dict.personNames()).contains("张三");
  }

  @Test
  void emptyListClearsThatOneGroup() {
    service.save(
        KB, new EntityDictionaryService.Command(List.of("所"), null, null, List.of("张三"), null));
    service.save(KB, new EntityDictionaryService.Command(List.of(), null, null, null, null));

    EntityExtractor.Dictionary dict = dictionaryPort.dictionaryOf(KB);

    assertThat(dict.orgSuffixes()).as("空数组 = 清空这一组（不是「不动」）").doesNotContain("所");
    assertThat(dict.personNames()).as("别的组照旧").contains("张三");
  }

  @Test
  void relationMarksCarryTheirTargetType() {
    service.save(
        KB,
        new EntityDictionaryService.Command(
            null, null, null, null, Map.of("归口", "RESPONSIBLE_FOR")));

    EntityExtractor.Dictionary dict = dictionaryPort.dictionaryOf(KB);

    assertThat(dict.relationMarks())
        .as("关系标记词要带着它映射到哪种关系 —— 只存字符串等于没配")
        .containsEntry("归口", "RESPONSIBLE_FOR");
  }
}
