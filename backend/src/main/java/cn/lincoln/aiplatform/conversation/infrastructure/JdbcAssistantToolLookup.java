package cn.lincoln.aiplatform.conversation.infrastructure;

import cn.lincoln.aiplatform.conversation.application.AssistantToolPort;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link AssistantToolPort} 的 JDBC 实现（{@code 0.10.x} · 工具绑定）。
 *
 * <p>★ {@code 0.13.2} 起取<strong>并集</strong>：应用直接绑定 ∪ 它选用的角色提示词绑定的工具。两边都只算启用的工具； 提问模板（{@code
 * QUESTION}）不参与。包不在任何权限判定里 —— 落库时已经展开成单个工具名。
 */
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
            "select tool_code from as_assistant_tool where assistant_id = ? and enabled"
                + " union"
                + " select pt.tool_code"
                + " from as_assistant_prompt ap"
                + " join as_prompt_config pc on pc.id = ap.prompt_config_id"
                + " join as_prompt_tool pt on pt.prompt_config_id = pc.id and pt.enabled"
                + " join tk_tool t on t.code = pt.tool_code and t.enabled"
                + " where ap.assistant_id = ? and pc.kind = 'ROLE'",
            String.class,
            assistantId,
            assistantId));
  }
}
