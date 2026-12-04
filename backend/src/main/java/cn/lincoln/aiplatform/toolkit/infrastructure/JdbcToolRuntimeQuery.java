package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.toolkit.ToolRuntimeQueryPort;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link ToolRuntimeQueryPort} 的 Jdbc 实现。
 *
 * <p>两条查询都只读、都不带事务：读失败应该让调用方看到错误，而不是被一个空列表兜住 —— 「状态页空白」与「没有调用」必须可区分。
 */
@Repository
public class JdbcToolRuntimeQuery implements ToolRuntimeQueryPort {

  private final JdbcTemplate jdbc;

  public JdbcToolRuntimeQuery(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Summary summary(Instant since) {
    java.sql.Timestamp ts = java.sql.Timestamp.from(since);
    long total = count("select count(*) from tk_tool_invocation where started_at >= ?", ts);
    long succeeded =
        count(
            "select count(*) from tk_tool_invocation where status = 'SUCCEEDED'"
                + " and started_at >= ?",
            ts);
    long failed =
        count(
            "select count(*) from tk_tool_invocation where status in ('FAILED', 'TIMEOUT',"
                + " 'CANCELLED', 'LAUNCH_FAILED') and started_at >= ?",
            ts);
    long running =
        count(
            "select count(*) from tk_tool_invocation where status = 'RUNNING'"
                + " and started_at >= ?",
            ts);
    long artifacts = count("select count(*) from tk_artifact where created_at >= ?", ts);
    return new Summary(total, succeeded, failed, running, artifacts);
  }

  @Override
  public List<ToolInvocationRow> recentInvocations(int limit, Instant since) {
    java.sql.Timestamp ts = java.sql.Timestamp.from(since);
    return jdbc.query(
        "select id, conversation_id, tool_name, status, result_text, error_code, duration_ms,"
            + " started_at from tk_tool_invocation where started_at >= ?"
            + " order by started_at desc limit ?",
        (rs, rowNum) -> {
          // ★ duration_ms 在表里是 integer（int4）：直接 getObject(..., Long.class) 会被 PG 驱动拒绝
          // （只允许 int4 → Integer），所以先按 Integer 取、再升成 Long。null 保留 null ——
          // 执行中的调用没有耗时，不是 0ms。
          Integer duration = rs.getObject("duration_ms", Integer.class);
          return new ToolInvocationRow(
              rs.getObject("id", java.util.UUID.class),
              rs.getObject("conversation_id", java.util.UUID.class),
              rs.getString("tool_name"),
              rs.getString("status"),
              rs.getString("result_text"),
              rs.getString("error_code"),
              duration == null ? null : duration.longValue(),
              rs.getTimestamp("started_at").toInstant());
        },
        ts,
        limit);
  }

  @Override
  public List<ArtifactRow> recentArtifacts(int limit, Instant since) {
    java.sql.Timestamp ts = java.sql.Timestamp.from(since);
    return jdbc.query(
        "select id, conversation_id, name, media_type, size_bytes, created_at from tk_artifact"
            + " where created_at >= ? order by created_at desc limit ?",
        (rs, rowNum) ->
            new ArtifactRow(
                rs.getObject("id", java.util.UUID.class),
                rs.getObject("conversation_id", java.util.UUID.class),
                rs.getString("name"),
                rs.getString("media_type"),
                rs.getLong("size_bytes"),
                rs.getTimestamp("created_at").toInstant()),
        ts,
        limit);
  }

  private long count(String sql, java.sql.Timestamp ts) {
    Long value = jdbc.queryForObject(sql, Long.class, ts);
    return value == null ? 0 : value;
  }

  @Override
  public List<TaskRow> recentTasks(int limit, Instant since) {
    java.sql.Timestamp ts = java.sql.Timestamp.from(since);
    return jdbc.query(
        "select id, conversation_id, goal, status, step_count, tool_calls,"
            + " case when plan_text is null or plan_text = '' then 0"
            + " else array_length(string_to_array(plan_text, E'\\n'), 1) end as plan_steps,"
            + " created_at from tk_task where created_at >= ? order by created_at desc limit ?",
        (rs, rowNum) ->
            new TaskRow(
                rs.getObject("id", java.util.UUID.class),
                rs.getObject("conversation_id", java.util.UUID.class),
                rs.getString("goal"),
                rs.getString("status"),
                rs.getInt("step_count"),
                rs.getInt("tool_calls"),
                rs.getInt("plan_steps"),
                rs.getTimestamp("created_at").toInstant()),
        ts,
        limit);
  }

  @Override
  public List<AuditRow> recentAudits(int limit, Instant since) {
    java.sql.Timestamp ts = java.sql.Timestamp.from(since);
    return jdbc.query(
        "select id, action, resource_type, resource_id, actor_name, detail, created_at"
            + " from pf_audit_log where action in ('tool.invoke', 'artifact.download')"
            + " and created_at >= ? order by created_at desc limit ?",
        (rs, rowNum) ->
            new AuditRow(
                rs.getObject("id", java.util.UUID.class),
                rs.getString("action"),
                rs.getString("resource_type"),
                rs.getString("resource_id"),
                rs.getString("actor_name"),
                rs.getString("detail"),
                rs.getTimestamp("created_at").toInstant()),
        ts,
        limit);
  }
}
