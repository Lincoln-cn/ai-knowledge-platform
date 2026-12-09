package cn.lincoln.aiplatform.conversation.infrastructure;

import cn.lincoln.aiplatform.conversation.application.TraceStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/**
 * 链路账的 JDBC 实现（C6）。
 *
 * <p>★ 为什么不用异步队列：一次请求只有几十段，单条 insert 是毫秒级；引入队列会多一套 “丢了怎么办”的口径，而它本来就不是主链路的关键路径。写失败只 warn（见 {@link
 * TurnTrace}）。
 *
 * <p>★ 保留 30 天：它带问句，不是审计凭证；过期由 {@link #cleanup()} 删，别让它变成 另一个“永久保存用户内容”的角落。
 */
@Repository
public class JdbcTraceStore implements TraceStore {

  private static final Logger log = LoggerFactory.getLogger(JdbcTraceStore.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  private final JdbcTemplate jdbc;

  public JdbcTraceStore(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void begin(Begin begin) {
    jdbc.update(
        """
        insert into cv_trace
          (trace_id, conversation_id, app_id, message_id, question, status, started_at)
        values (?, ?, ?, ?, ?, 'RUNNING', ?)
        on conflict (trace_id) do nothing
        """,
        begin.traceId(),
        begin.conversationId(),
        begin.appId(),
        begin.messageId(),
        truncate(begin.question(), 2000),
        java.sql.Timestamp.from(begin.startedAt()));
  }

  @Override
  public void span(Span span) {
    jdbc.update(
        """
        insert into cv_trace_span
          (trace_id, seq, kind, name, status, duration_ms, detail, started_at)
        values (?, ?, ?, ?, ?, ?, cast(? as jsonb), ?)
        """,
        span.traceId(),
        span.seq(),
        span.kind(),
        span.name(),
        span.status(),
        span.durationMs(),
        span.detail() == null ? null : JSON.writeValueAsString(span.detail()),
        java.sql.Timestamp.from(span.startedAt()));
  }

  @Override
  public void finish(Finish finish) {
    jdbc.update(
        """
        update cv_trace
           set status = ?, total_ms = ?, prompt_tokens = ?, completion_tokens = ?,
               finished_at = ?
         where trace_id = ?
        """,
        finish.status(),
        finish.totalMs(),
        finish.promptTokens(),
        finish.completionTokens(),
        java.sql.Timestamp.from(finish.finishedAt()),
        finish.traceId());
  }

  @Override
  public List<Summary> list(String traceId, UUID conversationId, int limit) {
    StringBuilder sql =
        new StringBuilder(
            """
            select t.trace_id, t.conversation_id, t.app_id, t.message_id, t.question,
                   t.status, t.total_ms, t.prompt_tokens, t.completion_tokens,
                   t.started_at, t.finished_at,
                   (select count(*) from cv_trace_span s where s.trace_id = t.trace_id) as span_count
              from cv_trace t
             where 1 = 1
            """);
    List<Object> args = new ArrayList<>();
    if (traceId != null && !traceId.isBlank()) {
      sql.append(" and t.trace_id = ?");
      args.add(traceId.trim());
    }
    if (conversationId != null) {
      sql.append(" and t.conversation_id = ?");
      args.add(conversationId);
    }
    sql.append(" order by t.started_at desc limit ?");
    args.add(Math.min(200, Math.max(1, limit)));
    return jdbc.query(sql.toString(), (rs, n) -> summary(rs), args.toArray());
  }

  @Override
  public Optional<Detail> find(String traceId) {
    List<Summary> found =
        jdbc.query(
            """
            select t.trace_id, t.conversation_id, t.app_id, t.message_id, t.question,
                   t.status, t.total_ms, t.prompt_tokens, t.completion_tokens,
                   t.started_at, t.finished_at,
                   (select count(*) from cv_trace_span s where s.trace_id = t.trace_id) as span_count
              from cv_trace t
             where t.trace_id = ?
            """,
            (rs, n) -> summary(rs),
            traceId);
    if (found.isEmpty()) {
      return Optional.empty();
    }
    List<SpanView> spans =
        jdbc.query(
            """
            select seq, kind, name, status, duration_ms, detail, started_at
              from cv_trace_span
             where trace_id = ?
             order by seq asc
            """,
            (rs, n) ->
                new SpanView(
                    rs.getInt("seq"),
                    rs.getString("kind"),
                    rs.getString("name"),
                    rs.getString("status"),
                    rs.getLong("duration_ms"),
                    readDetail(rs.getString("detail")),
                    instant(rs, "started_at")),
            traceId);
    return Optional.of(new Detail(found.get(0), spans));
  }

  /** 每天凌晨清一次；保留期写死 30 天 —— trace 是排障数据，不是档案。 */
  @Scheduled(cron = "0 23 3 * * *")
  public void cleanup() {
    int deleted = jdbc.update("delete from cv_trace where started_at < now() - interval '30 days'");
    if (deleted > 0) {
      log.info("清理过期请求链路 {} 条（保留 30 天）", deleted);
    }
  }

  private static Summary summary(ResultSet rs) throws SQLException {
    return new Summary(
        rs.getString("trace_id"),
        rs.getObject("conversation_id", UUID.class),
        rs.getObject("app_id", UUID.class),
        rs.getObject("message_id", UUID.class),
        rs.getString("question"),
        rs.getString("status"),
        rs.getObject("total_ms", Long.class),
        rs.getObject("prompt_tokens", Integer.class),
        rs.getObject("completion_tokens", Integer.class),
        instant(rs, "started_at"),
        instant(rs, "finished_at"),
        rs.getInt("span_count"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    java.sql.Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> readDetail(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return JSON.readValue(json, Map.class);
    } catch (RuntimeException e) {
      return Map.of("raw", json);
    }
  }

  private static String truncate(String value, int max) {
    if (value == null) {
      return null;
    }
    return value.length() <= max ? value : value.substring(0, max);
  }
}
