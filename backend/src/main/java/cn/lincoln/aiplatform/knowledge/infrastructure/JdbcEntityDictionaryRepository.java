package cn.lincoln.aiplatform.knowledge.infrastructure;

import cn.lincoln.aiplatform.knowledge.domain.EntityDictionaryRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link EntityDictionaryRepository} 的 JDBC 实现。
 *
 * <p>★ 写入是"先删后插"两步，必须同事务：中间任何一刻都不该出现"这个库一条字典都没有"的窗口 —— 那个窗口里 有抽取请求进来，读到的就是出厂默认，抽出来的结果与他刚保存的那套对不上。
 */
@Repository
public class JdbcEntityDictionaryRepository implements EntityDictionaryRepository {

  private static final String SELECT =
      "select kind, value, relation from kb_entity_dict where kb_id = ? order by kind, value";

  private final JdbcTemplate jdbc;

  public JdbcEntityDictionaryRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<DictEntry> listOf(UUID kbId) {
    return jdbc.query(
        SELECT,
        (rs, rowNum) ->
            new DictEntry(rs.getString("kind"), rs.getString("value"), rs.getString("relation")),
        kbId);
  }

  @Override
  @org.springframework.transaction.annotation.Transactional
  public void replaceAll(UUID kbId, List<DictEntry> entries) {
    jdbc.update("delete from kb_entity_dict where kb_id = ?", kbId);
    if (entries == null || entries.isEmpty()) {
      return;
    }
    List<Object[]> batch = new ArrayList<>(entries.size());
    for (DictEntry entry : entries) {
      batch.add(
          new Object[] {
            UUID.randomUUID(), kbId, entry.kind(), entry.value(), entry.relation(), "MANUAL"
          });
    }
    jdbc.batchUpdate(
        "insert into kb_entity_dict (id, kb_id, kind, value, relation, source) values (?, ?, ?, ?,"
            + " ?, ?)",
        batch);
  }
}
