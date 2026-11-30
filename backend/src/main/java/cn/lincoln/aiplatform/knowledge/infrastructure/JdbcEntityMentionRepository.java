package cn.lincoln.aiplatform.knowledge.infrastructure;

import cn.lincoln.aiplatform.knowledge.domain.EntityMentionRepository;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** {@link EntityMentionRepository} 的 JDBC 实现。 */
@Repository
public class JdbcEntityMentionRepository implements EntityMentionRepository {

  private final JdbcTemplate jdbc;

  public JdbcEntityMentionRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  @Transactional
  public int insertAll(List<Mention> mentions) {
    if (mentions == null || mentions.isEmpty()) {
      return 0;
    }
    // ★ on conflict do nothing 而不是先查再插：重新解析会再抽一遍，
    //   靠调用方"记得先查一下"迟早会漏。
    // 用 BatchPreparedStatementSetter 而不是已弃用的 ParameterizedPreparedStatementSetter
    // 重载：两者都只发一批，行为一致；换的是 Spring 7.1 推荐的入口。
    int[] counts =
        jdbc.batchUpdate(
            "insert into kb_entity_mention (entity_id, kb_id, document_id, segment_id)"
                + " values (?, ?, ?, ?) on conflict (entity_id, segment_id) do nothing",
            new BatchPreparedStatementSetter() {
              @Override
              public void setValues(PreparedStatement ps, int i) throws SQLException {
                Mention m = mentions.get(i);
                ps.setObject(1, m.entityId());
                ps.setObject(2, m.kbId());
                ps.setObject(3, m.documentId());
                ps.setObject(4, m.segmentId());
              }

              @Override
              public int getBatchSize() {
                return mentions.size();
              }
            });
    int inserted = 0;
    for (int n : counts) {
      // do nothing 时返回 0，真插入返回 1
      if (n > 0) {
        inserted += n;
      }
    }
    return inserted;
  }

  @Override
  public List<UUID> segmentIdsOf(UUID entityId) {
    if (entityId == null) {
      return List.of();
    }
    return jdbc.query(
        "select segment_id from kb_entity_mention where entity_id = ? order by segment_id",
        (rs, i) -> rs.getObject(1, UUID.class),
        entityId);
  }

  @Override
  public Map<UUID, Integer> countsOf(UUID kbId) {
    if (kbId == null) {
      return Map.of();
    }
    Map<UUID, Integer> out = new LinkedHashMap<>();
    jdbc.query(
        "select entity_id, count(*) as n from kb_entity_mention where kb_id = ? group by entity_id",
        (java.sql.ResultSet rs) -> {
          out.put(rs.getObject("entity_id", UUID.class), rs.getInt("n"));
        },
        kbId);
    return out;
  }

  @Override
  public Map<UUID, MentionRef> firstDocumentsOf(UUID kbId) {
    if (kbId == null) {
      return Map.of();
    }
    Map<UUID, MentionRef> out = new LinkedHashMap<>();
    jdbc.query(
        "select distinct on (m.entity_id) m.entity_id, m.document_id, d.name"
            + " from kb_entity_mention m join kb_document d on d.id = m.document_id"
            + " where m.kb_id = ? order by m.entity_id, m.created_at, m.id",
        (java.sql.ResultSet rs) -> {
          while (rs.next()) {
            out.put(
                rs.getObject("entity_id", UUID.class),
                new MentionRef(rs.getObject("document_id", UUID.class), rs.getString("name")));
          }
          return null;
        },
        kbId);
    return out;
  }

  @Override
  public Map<UUID, Integer> documentsOf(UUID kbId) {
    if (kbId == null) {
      return Map.of();
    }
    Map<UUID, Integer> out = new LinkedHashMap<>();
    jdbc.query(
        "select entity_id, count(distinct document_id) as n from kb_entity_mention"
            + " where kb_id = ? group by entity_id",
        (java.sql.ResultSet rs) -> {
          out.put(rs.getObject("entity_id", UUID.class), rs.getInt("n"));
        },
        kbId);
    return out;
  }

  @Override
  public int deleteAll(UUID kbId) {
    return jdbc.update("delete from kb_entity_mention where kb_id = ?", kbId);
  }
}
