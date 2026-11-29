package cn.lincoln.aiplatform.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.lincoln.aiplatform.knowledge.application.EntityReviewService;
import cn.lincoln.aiplatform.knowledge.domain.EntityRepository;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 待复核队列的裁决。
 *
 * <p>★ 这份判据守的是 S4 那道闸门的**写入口**：`anchor_allowed` 默认 true，如果没有人工裁决 把它置 false，闸门就只是一列没有来源的字段 ——
 * 那种"加了但不起作用"的改动在本项目里 已经出现过好几次。
 */
@SpringBootTest
@Testcontainers
class EntityReviewTest {

  @Container static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @DynamicPropertySource
  static void datasource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
  }

  private static final UUID KB = UUID.fromString("2a000000-0000-4000-8000-000000000001");
  private static final UUID OWNER = UUID.fromString("2a000000-0000-4000-8000-0000000000f1");

  @Autowired private JdbcTemplate jdbc;
  @Autowired private EntityRepository entities;
  @Autowired private EntityReviewService reviews;

  @BeforeEach
  void clean() {
    jdbc.update("delete from kb_entity where kb_id = ?", KB);
    // 真实列：id/name/category/import_type/embedding_model_id/max_classification/owner_id/…
    // （**没有** classification、也**没有** org_id —— 照抄 ModelReferenceGuardTest.insertKb 的写法）
    jdbc.update(
        "insert into kb_knowledge_base (id, name, category, import_type, embedding_model_id,"
            + " max_classification, owner_id, created_at, updated_at)"
            + " values (?, ?, '通用', 'LOCAL', gen_random_uuid(), 'PUBLIC', ?, now(), now())"
            + " on conflict (id) do nothing",
        KB,
        "review-test",
        OWNER);
  }

  private UUID insertEntity(String type, String name) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into kb_entity (id, kb_id, type, name, code, source, confidence, created_at,"
            + " updated_at) values (?, ?, ?, ?, ?, 'RULE', 0.6, now(), now())",
        id,
        KB,
        type,
        name,
        type + ":" + name);
    return id;
  }

  private boolean anchorAllowed(UUID entityId) {
    Boolean value =
        jdbc.queryForObject(
            "select anchor_allowed from kb_entity where id = ?", Boolean.class, entityId);
    return Boolean.TRUE.equals(value);
  }

  @Test
  void rejectingMakesItStopBeingAnAnchor() {
    UUID id = insertEntity("ORG", "履行完企业内部");
    assertThat(anchorAllowed(id)).as("默认是允许的 —— 否则闸门一上来就把所有实体挡了").isTrue();

    reviews.review(KB, id, EntityReviewService.Verdict.REJECTED, null);

    assertThat(anchorAllowed(id)).as("★★ 拒绝之后必须置 false —— 这一条红了，人工裁决就只是个记录、闸门根本不认它").isFalse();
  }

  @Test
  void approvingPutsItBack() {
    UUID id = insertEntity("ORG", "财政部");
    reviews.review(KB, id, EntityReviewService.Verdict.REJECTED, null);
    reviews.review(KB, id, EntityReviewService.Verdict.APPROVED, null);

    assertThat(anchorAllowed(id)).as("人看过之后说它可以，就必须能用 —— 否则「通过」按钮没有意义").isTrue();
  }

  @Test
  void renamingChangesTheNameAndMakesItUsable() {
    UUID id = insertEntity("ORG", "履行完企业内部");
    reviews.review(KB, id, EntityReviewService.Verdict.REJECTED, null);

    reviews.review(KB, id, EntityReviewService.Verdict.RENAMED, "履约管理部");

    assertThat(entities.listOf(KB))
        .as("改名是就地改，不是新建一条 —— 新建会把分段提及与关系端点留在旧名字上")
        .filteredOn(e -> e.id().equals(id))
        .singleElement()
        .extracting(EntityRepository.Entity::name)
        .isEqualTo("履约管理部");
    assertThat(anchorAllowed(id)).as("改了名说明人看过了，顺带放行").isTrue();
    assertThat(entities.listOf(KB)).hasSize(1);
  }

  @Test
  void renamingToAnExistingNameIsRefused() {
    insertEntity("ORG", "财务资产部");
    UUID id = insertEntity("ORG", "履行完企业内部");

    assertThatThrownBy(() -> reviews.review(KB, id, EntityReviewService.Verdict.RENAMED, "财务资产部"))
        .as("撞名要当场拒掉：两个同名实体会让图上的边各连各的，而人看不出这是同一个")
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("已经有叫");
  }
}
