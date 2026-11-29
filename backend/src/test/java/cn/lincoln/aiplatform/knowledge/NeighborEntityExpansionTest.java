package cn.lincoln.aiplatform.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.knowledge.infrastructure.JdbcEntityRelationRepository;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.util.ArrayList;
import java.util.List;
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
 * 第二跳（图扩展）的范围约束。
 *
 * <p>★ 为什么只有三类关系能扩：`CONTAINS` / `PART_OF` / `RESPONSIBLE_FOR` 是**结构与职责**，
 * 沿着它们走一步，捞回来的是"同一个机构下的另一件事"，与问题通常相关。 而 `REFERENCES`（依据/引用）越走越远 —— 一份法规引用了另一份，后者再引用第三份，
 * 一步就能把整个法规体系拉进来，把 RRF 的名额稀释光。
 *
 * <p>★ 为什么还要限个数：不限时，一个被提到几十次的大机构（财政部、上市公司）会把它所有邻居 都带进来，那些段与问题基本无关。
 */
@SpringBootTest
@Testcontainers
class NeighborEntityExpansionTest {

  @Container static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @DynamicPropertySource
  static void datasource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
  }

  private static final UUID KB = UUID.fromString("2b000000-0000-4000-8000-000000000001");
  private static final UUID DOC = UUID.fromString("2b000000-0000-4000-8000-0000000000d0");
  private static final UUID SEG = UUID.fromString("2b000000-0000-4000-8000-0000000000e0");

  @Autowired private JdbcTemplate jdbc;
  @Autowired private JdbcEntityRelationRepository relations;

  @BeforeEach
  void clean() {
    jdbc.update("delete from kb_relation where kb_id = ?", KB);
    jdbc.update("delete from kb_entity where kb_id = ?", KB);
  }

  private UUID entity(String name) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into kb_entity (id, kb_id, type, name, code, source, confidence, created_at,"
            + " updated_at) values (?, ?, 'ORG', ?, ?, 'RULE', 0.6, now(), now())",
        id,
        KB,
        name,
        "ORG:" + name + ":" + id);
    return id;
  }

  private void relate(UUID from, UUID to, String type) {
    jdbc.update(
        "insert into kb_relation (id, kb_id, from_entity, to_entity, type, document_id, segment_id,"
            + " confidence, created_at) values (gen_random_uuid(), ?, ?, ?, ?, ?, ?, 0.8, now())"
            + " on conflict do nothing",
        KB,
        from,
        to,
        type,
        DOC,
        SEG);
  }

  @Test
  void onlyStructuralAndDutyRelationsGiveNeighbors() {
    UUID a = entity("财务资产部");
    UUID contained = entity("预算科");
    UUID referenced = entity("财政部");
    relate(a, contained, "CONTAINS");
    relate(a, referenced, "REFERENCES");

    List<UUID> neighbors = relations.neighborEntityIds(KB, List.of(a));

    assertThat(neighbors)
        .as("★★ 只有结构/职责类关系能扩 —— 这一条红了就是「依据」这类引用也在一跳一跳地扩，" + "最终把一整片无关文档拉进候选")
        .containsExactly(contained);
  }

  @Test
  void neighborsAreCapped() {
    UUID hub = entity("上市公司");
    List<UUID> many = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      UUID child = entity("子公司" + i);
      many.add(child);
      relate(hub, child, "CONTAINS");
    }

    List<UUID> neighbors = relations.neighborEntityIds(KB, List.of(hub));

    assertThat(neighbors).as("被提到几十次的大机构会把所有邻居都拉进来，必须封顶").hasSizeLessThanOrEqualTo(24);
  }

  @Test
  void startersAreNotTheirOwnNeighbors() {
    UUID a = entity("信息中心");
    UUID b = entity("运维科");
    relate(a, b, "CONTAINS");

    // 两端都查时 a 会作为"另一端"被查出来，那不是邻居 —— 留着会让第二跳原地打转
    assertThat(relations.neighborEntityIds(KB, List.of(a, b))).isEmpty();
  }
}
