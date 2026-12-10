package cn.lincoln.aiplatform.toolkit.function;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** {@link FunctionLibraryPort} 的 JDBC 实现（{@code 0.19.0} · C3）。 */
@Repository
public class JdbcFunctionLibrary implements FunctionLibraryPort {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final RowMapper<FunctionDefinition> ROW =
      (rs, rowNum) ->
          new FunctionDefinition(
              rs.getObject("id", UUID.class),
              rs.getString("name"),
              rs.getString("display_name"),
              rs.getString("description"),
              readSchema(rs.getString("parameters")),
              rs.getString("code"),
              rs.getInt("timeout_ms"),
              rs.getBoolean("enabled"),
              rs.getTimestamp("created_at").toInstant(),
              rs.getTimestamp("updated_at").toInstant());

  private final JdbcTemplate jdbc;

  public JdbcFunctionLibrary(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<FunctionDefinition> list() {
    return jdbc.query(
        "select id, name, display_name, description, parameters, code, timeout_ms, enabled,"
            + " created_at, updated_at from tk_function order by name",
        ROW);
  }

  @Override
  public Optional<FunctionDefinition> find(UUID id) {
    return jdbc
        .query(
            "select id, name, display_name, description, parameters, code, timeout_ms, enabled,"
                + " created_at, updated_at from tk_function where id = ?",
            ROW,
            id)
        .stream()
        .findFirst();
  }

  @Override
  public Optional<FunctionDefinition> findByName(String name) {
    return jdbc
        .query(
            "select id, name, display_name, description, parameters, code, timeout_ms, enabled,"
                + " created_at, updated_at from tk_function where name = ?",
            ROW,
            name)
        .stream()
        .findFirst();
  }

  @Override
  public FunctionDefinition create(
      String name,
      String displayName,
      String description,
      Map<String, Object> parameters,
      String code,
      int timeoutMs,
      boolean enabled) {
    return jdbc.queryForObject(
        "insert into tk_function"
            + " (name, display_name, description, parameters, code, timeout_ms, enabled)"
            + " values (?, ?, ?, ?::jsonb, ?, ?, ?)"
            + " returning id, name, display_name, description, parameters, code, timeout_ms,"
            + " enabled, created_at, updated_at",
        ROW,
        name,
        displayName,
        description,
        writeSchema(parameters),
        code,
        timeoutMs,
        enabled);
  }

  @Override
  public Optional<FunctionDefinition> update(
      UUID id,
      String name,
      String displayName,
      String description,
      Map<String, Object> parameters,
      String code,
      int timeoutMs,
      boolean enabled) {
    return jdbc
        .query(
            "update tk_function set name = ?, display_name = ?, description = ?,"
                + " parameters = ?::jsonb, code = ?, timeout_ms = ?, enabled = ?,"
                + " updated_at = now() where id = ?"
                + " returning id, name, display_name, description, parameters, code, timeout_ms,"
                + " enabled, created_at, updated_at",
            ROW,
            name,
            displayName,
            description,
            writeSchema(parameters),
            code,
            timeoutMs,
            enabled,
            id)
        .stream()
        .findFirst();
  }

  @Override
  public boolean delete(UUID id) {
    return jdbc.update("delete from tk_function where id = ?", id) > 0;
  }

  private static Map<String, Object> readSchema(String raw) {
    try {
      return JSON.readValue(
          raw, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
    } catch (RuntimeException exception) {
      throw new IllegalStateException("tk_function.parameters 不是合法 JSON：" + raw, exception);
    }
  }

  private static String writeSchema(Map<String, Object> schema) {
    return JSON.writeValueAsString(schema);
  }
}
