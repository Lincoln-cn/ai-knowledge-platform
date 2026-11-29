package cn.lincoln.aiplatform.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.lincoln.aiplatform.knowledge.domain.EntityAliasRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityMentionRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityRecognizer;
import cn.lincoln.aiplatform.knowledge.infrastructure.JdbcEntityRecallAdapter;
import cn.lincoln.aiplatform.knowledge.infrastructure.JdbcEntityRepository;
import cn.lincoln.aiplatform.platform.retrieval.EntityRecallPort;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
 * 锚点闸门：被判定为坏的实体不许当检索锚点。
 *
 * <p>★ 为什么这条判据重要：一个名字抽错的实体（比如「企业内部」）当锚点，捞回来的是 「提到这串错字」的分段 —— 引用栏里看起来有出处，实际上答非所问。这比"没有引用"更难发现。
 */
@SpringBootTest
@Testcontainers
class EntityAnchorGateTest {

  @Container
  @SuppressWarnings("resource")
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @DynamicPropertySource
  static void datasource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
  }

  private static final UUID KB = UUID.fromString("3a000000-0000-4000-8000-000000000001");
  private static final UUID OWNER = UUID.fromString("3a000000-0000-4000-8000-0000000000f1");
  private static final UUID GOOD_SEGMENT = UUID.fromString("3a100000-0000-4000-8000-000000000001");
  private static final UUID BAD_SEGMENT = UUID.fromString("3a100000-0000-4000-8000-000000000002");
  private static final String GOOD = "财务资产部";
  private static final String BAD = "企业内部";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private JdbcEntityRepository entityRepository;

  private JdbcEntityRecallAdapter adapter;
  private String goodId;
  private String badId;

  @BeforeEach
  void setUp() {
    jdbc.update("delete from kb_entity_mention where kb_id = ?", KB);
    jdbc.update("delete from kb_entity where kb_id = ?", KB);
    goodId = insertEntity(GOOD, true);
    badId = insertEntity(BAD, false);

    EntityRecognizer recognizer = mock(EntityRecognizer.class);
    when(recognizer.recognize(any(), any()))
        .thenReturn(
            List.of(
                new EntityRecognizer.Recognized("ORG", GOOD, 0.6),
                new EntityRecognizer.Recognized("ORG", BAD, 0.6)));

    EntityMentionRepository mentions = mock(EntityMentionRepository.class);
    when(mentions.segmentIdsOf(UUID.fromString(goodId))).thenReturn(List.of(GOOD_SEGMENT));
    when(mentions.segmentIdsOf(UUID.fromString(badId))).thenReturn(List.of(BAD_SEGMENT));

    EntityAliasRepository aliases = mock(EntityAliasRepository.class);
    when(aliases.canonicalIds(any(), anyList())).thenReturn(java.util.Map.of());

    adapter = new JdbcEntityRecallAdapter(recognizer, entityRepository, mentions, aliases);
  }

  @Test
  @DisplayName("★ 被置为不许当锚点的实体，即使问句里出现了它的名字，也不许把分段捞回来")
  void anEntityJudgedBadIsNotUsedAsAnAnchor() {
    EntityRecallPort.Recall recall = adapter.recall(KB, "企业内部该怎么管理财务资产部的预算");

    System.out.println(
        "DEBUG good="
            + goodId
            + " bad="
            + badId
            + " anchor="
            + entityRepository.findAnchorByName(KB, "ORG", GOOD)
            + " entities="
            + recall.entities()
            + " segments="
            + recall.segments());
    assertThat(recall.segments())
        .as("★★ 只有 names 允许当锚点的那个实体能贡献分段 —— 这一条红了就是闸门没生效，" + "「企业内部」这种抽错的名字又能把无关分段捞进引用栏")
        .containsExactly(GOOD_SEGMENT);
    assertThat(recall.entities())
        .as("明细里也只该有真的被用上的那个实体")
        .extracting(EntityRecallPort.Entity::name)
        .containsExactly(GOOD);
  }

  @Test
  @DisplayName("闸门不影响匹配本身：两个实体都还在库里，只是其中一个不能当锚点")
  void bothEntitiesStillExistInTheStore() {
    assertThat(entityRepository.findIdByName(KB, "ORG", BAD))
        .as("按名字精确找仍然找得到 —— 界面上照旧要能看见它、能删它")
        .isPresent();
    assertThat(entityRepository.findAnchorByName(KB, "ORG", BAD)).as("但检索锚点找不到它").isEmpty();
  }

  private String insertEntity(String name, boolean anchorAllowed) {
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "insert into kb_entity (id, kb_id, type, name, confidence, code, source,"
            + " anchor_allowed, created_at)"
            + " values (cast(? as uuid), cast(? as uuid), 'ORG', ?, 0.6, ?, 'RULE', ?, now())",
        id,
        KB.toString(),
        name,
        id.substring(0, 8),
        anchorAllowed);
    return id;
  }
}
