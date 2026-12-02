package cn.lincoln.aiplatform.conversation.infrastructure;

import cn.lincoln.aiplatform.conversation.application.AgentTaskPort;
import cn.lincoln.aiplatform.platform.domain.AuditAction;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link AgentTaskPort} 的 JDBC 实现（{@code 0.11.0}）。
 *
 * <p>★ 与 {@code JdbcToolInvocationRecorder} 同一形状：业务表写失败只记日志，审计写失败照常抛 —— 前者是运行读数，后者是合规凭据。
 */
@Repository
public class JdbcAgentTaskRecorder implements AgentTaskPort {

  private static final Logger log = LoggerFactory.getLogger(JdbcAgentTaskRecorder.class);

  private final JdbcTemplate jdbc;
  private final AuditLogPort audit;

  public JdbcAgentTaskRecorder(JdbcTemplate jdbc, AuditLogPort audit) {
    this.jdbc = jdbc;
    this.audit = audit;
  }

  @Override
  public UUID start(UUID conversationId, UUID assistantId, String goal, UUID subjectId) {
    UUID id = UUID.randomUUID();
    try {
      Timestamp now = Timestamp.from(Instant.now());
      jdbc.update(
          "insert into tk_task"
              + " (id, conversation_id, assistant_id, goal, status, step_count, subject_id,"
              + " created_at, updated_at)"
              + " values (?, ?, ?, ?, 'RUNNING', 0, ?, ?, ?)",
          id,
          conversationId,
          assistantId,
          goal == null ? "" : goal,
          subjectId,
          now,
          now);
    } catch (RuntimeException exception) {
      // ★ 不含 plan：计划由 AgentLoop 在 run 里算出，start 时还不知道。
      log.warn("任务留痕写入失败（不影响本次问答）：{}", exception.getMessage());
    }
    return id;
  }

  @Override
  public void finish(
      UUID taskId, String status, String resultText, String errorCode, int stepCount, String plan) {
    try {
      Timestamp now = Timestamp.from(Instant.now());
      jdbc.update(
          "update tk_task set status = ?, result_text = ?, error_code = ?, step_count = ?,"
              + " plan_text = ?, finished_at = ?, updated_at = ? where id = ?",
          status,
          resultText == null ? "" : resultText,
          errorCode == null ? "" : errorCode,
          stepCount,
          plan == null ? "" : plan,
          now,
          now,
          taskId);
    } catch (RuntimeException exception) {
      log.warn("任务终态写入失败（不影响本次问答）：{}", exception.getMessage());
    }
    // ★ 审计用最后一个持有者：`tk_task.subject_id` 是发起人，而 `AuditLogPort` 的 actor 参数
    //   就是"谁做的这件事"。这里直接从业务行取，避免把 actor 再穿一层参数。
    UUID subject = subjectOf(taskId);
    audit.record(
        AuditAction.AGENT_TASK,
        "AGENT_TASK",
        taskId.toString(),
        subject,
        Map.of(
            "status", status,
            "stepCount", stepCount,
            "errorCode", errorCode == null ? "" : errorCode));
  }

  @Override
  public Resumable load(UUID taskId, UUID conversationId) {
    try {
      return jdbc.query(
          "select id, conversation_id, goal, plan_text, step_count, status from tk_task"
              + " where id = ? and conversation_id = ?",
          rs -> {
            if (!rs.next()) {
              return null;
            }
            return new Resumable(
                rs.getObject("id", UUID.class),
                rs.getObject("conversation_id", UUID.class),
                rs.getString("goal"),
                rs.getString("plan_text"),
                rs.getInt("step_count"),
                rs.getString("status"));
          },
          taskId,
          conversationId);
    } catch (RuntimeException exception) {
      log.warn("任务读取失败（按不可续跑处理）：{}", exception.getMessage());
      return null;
    }
  }

  @Override
  public void resume(UUID taskId) {
    try {
      jdbc.update(
          "update tk_task set status = 'RUNNING', resume_count = resume_count + 1,"
              + " paused_at = null, updated_at = ? where id = ? and status = 'PAUSED'",
          Timestamp.from(Instant.now()),
          taskId);
    } catch (RuntimeException exception) {
      log.warn("任务续跑状态写入失败（不影响本次问答）：{}", exception.getMessage());
    }
  }

  private UUID subjectOf(UUID taskId) {
    try {
      return jdbc.queryForObject("select subject_id from tk_task where id = ?", UUID.class, taskId);
    } catch (RuntimeException exception) {
      return null;
    }
  }
}
