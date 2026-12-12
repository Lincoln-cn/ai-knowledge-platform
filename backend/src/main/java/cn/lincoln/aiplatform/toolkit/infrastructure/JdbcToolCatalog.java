package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.toolkit.ToolCatalogPort;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@link ToolCatalogPort} 的 JDBC 实现（{@code 0.10.x} · 工具绑定）。 */
@Repository
public class JdbcToolCatalog implements ToolCatalogPort {

  private final JdbcTemplate jdbc;

  public JdbcToolCatalog(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<ToolEntry> entries() {
    return jdbc.query(
        "select id, code, name, description, enabled, permission_code from tk_tool order by code",
        (rs, rowNum) ->
            new ToolEntry(
                rs.getObject("id", UUID.class),
                rs.getString("code"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getBoolean("enabled"),
                rs.getString("permission_code")));
  }

  @Override
  public boolean setEnabled(String code, boolean enabled) {
    return jdbc.update("update tk_tool set enabled = ? where code = ?", enabled, code) > 0;
  }
}
