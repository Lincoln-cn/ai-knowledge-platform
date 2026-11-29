package cn.lincoln.aiplatform.knowledge.infrastructure;

import cn.lincoln.aiplatform.knowledge.domain.ExtractionRunRepository;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** {@link ExtractionRunRepository} 的 JDBC 实现。 */
@Repository
public class JdbcExtractionRunRepository implements ExtractionRunRepository {

  private static final String COLUMNS =
      "id, kb_id, status, trigger, extractor_version, document_count, segment_count,"
          + " entity_count, relation_count, issue_count, started_at, finished_at, error";

  private static final RowMapper<ExtractionRun> ROW =
      (ResultSet rs, int rowNum) ->
          new ExtractionRun(
              rs.getObject("id", UUID.class),
              rs.getObject("kb_id", UUID.class),
              rs.getString("status"),
              rs.getString("trigger"),
              rs.getString("extractor_version"),
              rs.getInt("document_count"),
              rs.getInt("segment_count"),
              rs.getInt("entity_count"),
              rs.getInt("relation_count"),
              rs.getInt("issue_count"),
              rs.getTimestamp("started_at") == null
                  ? null
                  : rs.getTimestamp("started_at").toInstant(),
              rs.getTimestamp("finished_at") == null
                  ? null
                  : rs.getTimestamp("finished_at").toInstant(),
              rs.getString("error"));

  private final JdbcTemplate jdbc;

  public JdbcExtractionRunRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public UUID start(UUID kbId, String trigger, String extractorVersion, String dictionarySnapshot) {
    UUID id = UUID.randomUUID();
    // 撞唯一索引（uq_kb_extraction_run_running）时抛 DuplicateKeyException，由服务层翻成 409。
    jdbc.update(
        "insert into kb_extraction_run (id, kb_id, status, trigger, extractor_version,"
            + " dictionary_snapshot) values (?, ?, 'RUNNING', ?, ?, cast(? as jsonb))",
        id,
        kbId,
        trigger,
        extractorVersion,
        dictionarySnapshot);
    return id;
  }

  @Override
  public void progress(UUID runId, int documents, int segments, int entities, int relations) {
    jdbc.update(
        "update kb_extraction_run set document_count = ?, segment_count = ?, entity_count = ?,"
            + " relation_count = ? where id = ?",
        documents,
        segments,
        entities,
        relations,
        runId);
  }

  @Override
  public void fail(UUID runId, String error) {
    // 只从 RUNNING 收口：已经 ACTIVE 的 run 不该被一条迟到的失败盖掉。
    jdbc.update(
        "update kb_extraction_run set status = 'FAILED', finished_at = now(), error = ?"
            + " where id = ? and status = 'RUNNING'",
        error,
        runId);
  }

  @Override
  @Transactional
  public void activate(UUID runId) {
    // 先退休旧的、再切新的 —— 顺序不能反（反了会撞"每库至多一个 ACTIVE"）。
    jdbc.update(
        "update kb_extraction_run set status = 'RETIRED', finished_at = now()"
            + " where kb_id = (select kb_id from kb_extraction_run where id = ?)"
            + " and status = 'ACTIVE' and id <> ?",
        runId,
        runId);
    jdbc.update(
        "update kb_extraction_run set status = 'ACTIVE', finished_at = now()"
            + " where id = ? and status = 'RUNNING'",
        runId);
  }

  @Override
  public void attachData(UUID runId, UUID kbId) {
    // ★ 三张表都要挂：只挂实体的话，「这个实体出现在哪一段」与边都还是匿名数据，
    //   想知道「这条边是哪次跑出来的」就答不出来。
    for (String table : new String[] {"kb_entity", "kb_relation", "kb_entity_mention"}) {
      jdbc.update(
          "update " + table + " set run_id = ? where kb_id = ? and run_id is null", runId, kbId);
    }
  }

  @Override
  public Optional<ExtractionRun> find(UUID runId) {
    List<ExtractionRun> rows =
        jdbc.query("select " + COLUMNS + " from kb_extraction_run where id = ?", ROW, runId);
    return rows.stream().findFirst();
  }

  @Override
  public List<ExtractionRun> recent(UUID kbId, int limit) {
    return jdbc.query(
        "select "
            + COLUMNS
            + " from kb_extraction_run where kb_id = ?"
            + " order by started_at desc, id limit ?",
        ROW,
        kbId,
        limit);
  }

  @Override
  public Optional<ExtractionRun> active(UUID kbId) {
    return jdbc
        .query(
            "select " + COLUMNS + " from kb_extraction_run where kb_id = ? and status = 'ACTIVE'",
            ROW,
            kbId)
        .stream()
        .findFirst();
  }

  @Override
  public Optional<ExtractionRun> running(UUID kbId) {
    return jdbc
        .query(
            "select " + COLUMNS + " from kb_extraction_run where kb_id = ? and status = 'RUNNING'",
            ROW,
            kbId)
        .stream()
        .findFirst();
  }
}
