package cn.lincoln.aiplatform.conversation.infrastructure;

import cn.lincoln.aiplatform.conversation.application.ToolInvocationPort;
import cn.lincoln.aiplatform.platform.domain.AuditAction;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import cn.lincoln.aiplatform.toolkit.Artifact;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link ToolInvocationPort} 的 JDBC 实现（{@code 0.10.x} · S5）。
 *
 * <p>★ <strong>以"失败只记日志"为边界</strong>：发起与终态各一条 INSERT/UPDATE，写失败不抛出 ——
 * 与审计不同，工具调用记录不是合规凭据，它是"这一轮跑了什么"的运行读数。审计那一条在 {@link #finish} 里单独写，仍然走 {@link AuditLogPort} 的严格方向。
 */
@Repository
public class JdbcToolInvocationRecorder implements ToolInvocationPort {

  private static final Logger log = LoggerFactory.getLogger(JdbcToolInvocationRecorder.class);

  private final JdbcTemplate jdbc;
  private final AuditLogPort audit;

  public JdbcToolInvocationRecorder(JdbcTemplate jdbc, AuditLogPort audit) {
    this.jdbc = jdbc;
    this.audit = audit;
  }

  @Override
  public UUID start(
      String callId, UUID conversationId, String toolName, String args, UUID subjectId) {
    UUID id = UUID.randomUUID();
    try {
      jdbc.update(
          "insert into tk_tool_invocation"
              + " (id, call_id, conversation_id, tool_name, args, status, subject_id)"
              + " values (?, ?, ?, ?, ?, 'RUNNING', ?)",
          id,
          callId,
          conversationId,
          toolName,
          args == null ? "" : args,
          subjectId);
    } catch (RuntimeException exception) {
      log.warn("工具调用自检记录失败（不影响本次问答）：{}", exception.getMessage());
    }
    return id;
  }

  @Override
  public void saveArtifacts(UUID invocationId, UUID conversationId, List<Artifact> artifacts) {
    if (artifacts == null || artifacts.isEmpty()) {
      return;
    }
    try {
      jdbc.batchUpdate(
          "insert into tk_artifact (id, invocation_id, conversation_id, name, media_type,"
              + " size_bytes, content) values (?, ?, ?, ?, ?, ?, ?)",
          artifacts.stream()
              .map(
                  artifact ->
                      new Object[] {
                        UUID.randomUUID(),
                        invocationId,
                        conversationId,
                        artifact.name(),
                        artifact.mediaType(),
                        artifact.content().length,
                        artifact.content()
                      })
              .toList());
    } catch (RuntimeException exception) {
      log.warn("工具产物写入失败（不影响本次问答）：{}", exception.getMessage());
    }
  }

  @Override
  public void finish(
      UUID invocationId,
      String status,
      String text,
      String errorCode,
      long durationMs,
      UUID subjectId) {
    try {
      jdbc.update(
          "update tk_tool_invocation"
              + " set status = ?, result_text = ?, error_code = ?, duration_ms = ?, finished_at = ?"
              + " where id = ?",
          status,
          text == null ? "" : text,
          errorCode,
          (int) Math.min(Integer.MAX_VALUE, Math.max(0, durationMs)),
          Timestamp.from(Instant.now()),
          invocationId);
    } catch (RuntimeException exception) {
      log.warn("工具调用终态写入失败（不影响本次问答）：{}", exception.getMessage());
    }
    try {
      audit.record(
          AuditAction.TOOL_INVOKE,
          "TOOL_INVOCATION",
          String.valueOf(invocationId),
          subjectId,
          Map.of(
              "status", status,
              "durationMs", durationMs,
              "errorCode", errorCode == null ? "" : errorCode));
    } catch (RuntimeException exception) {
      log.warn("工具调用审计写入失败：{}", exception.getMessage());
    }
  }
}
