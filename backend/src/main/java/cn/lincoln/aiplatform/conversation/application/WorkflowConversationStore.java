package cn.lincoln.aiplatform.conversation.application;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 真实对话执行归属的小账：execution_id → conversation / owner。 */
@Repository
public class WorkflowConversationStore {

  private final JdbcTemplate jdbc;

  public WorkflowConversationStore(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public void remember(UUID executionId, UUID conversationId, UUID assistantId, UUID ownerId) {
    jdbc.update(
        "insert into cv_workflow_execution(execution_id, conversation_id, assistant_id, owner_id)"
            + " values (?, ?, ?, ?) on conflict (execution_id) do nothing",
        executionId,
        conversationId,
        assistantId,
        ownerId);
  }

  /** 这次恢复是否属于这条会话、这个用户、这个应用。 */
  public boolean belongs(UUID executionId, UUID conversationId, UUID assistantId, UUID ownerId) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from cv_workflow_execution where execution_id = ? and conversation_id"
                + " = ? and assistant_id = ? and owner_id = ?",
            Integer.class,
            executionId,
            conversationId,
            assistantId,
            ownerId);
    return count != null && count > 0;
  }
}
