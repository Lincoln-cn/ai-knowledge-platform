package cn.lincoln.aiplatform.conversation.infrastructure;

import cn.lincoln.aiplatform.conversation.application.AssistantToolPort;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@link AssistantToolPort} 的 JDBC 实现（{@code 0.10.x} · 工具绑定）。 */
@Repository
public class JdbcAssistantToolLookup implements AssistantToolPort {

  private final JdbcTemplate jdbc;

  public JdbcAssistantToolLookup(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Set<String> boundCodes(UUID assistantId) {
    return Set.copyOf(
        jdbc.queryForList(
            "select tool_code from as_assistant_tool where assistant_id = ? and enabled",
            String.class,
            assistantId));
  }
}
