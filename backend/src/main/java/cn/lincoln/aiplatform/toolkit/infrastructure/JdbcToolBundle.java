package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.toolkit.ToolBundlePort;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@link ToolBundlePort} 的 JDBC 实现。
 *
 * <p>★ 读侧一次查完再拼（包、包内项、引用数各一条 SQL），不按包循环查库 —— 包数量少但这是管理页， 每打开一次就 N+1 一次没有理由。
 */
@Repository
public class JdbcToolBundle implements ToolBundlePort {

  private final JdbcTemplate jdbc;

  public JdbcToolBundle(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<BundleView> list() {
    Map<UUID, List<String>> items = new LinkedHashMap<>();
    jdbc.query(
        "select bundle_id, tool_code from tk_tool_bundle_item order by tool_code",
        (rs, n) -> {
          items
              .computeIfAbsent(rs.getObject("bundle_id", UUID.class), k -> new ArrayList<>())
              .add(rs.getString("tool_code"));
          return null;
        });
    Map<UUID, Integer> refs = new LinkedHashMap<>();
    jdbc.query(
        "select bundle_id, count(*) as n from as_assistant_bundle group by bundle_id",
        (rs, n) -> {
          refs.put(rs.getObject("bundle_id", UUID.class), rs.getInt("n"));
          return null;
        });
    Map<UUID, Integer> promptRefs = new LinkedHashMap<>();
    jdbc.query(
        "select bundle_id, count(*) as n from as_prompt_bundle group by bundle_id",
        (rs, n) -> {
          promptRefs.put(rs.getObject("bundle_id", UUID.class), rs.getInt("n"));
          return null;
        });
    return jdbc.query(
        "select id, code, name, description from tk_tool_bundle order by created_at, id",
        (rs, rowNum) -> {
          UUID id = rs.getObject("id", UUID.class);
          return new BundleView(
              id,
              rs.getString("code"),
              rs.getString("name"),
              rs.getString("description"),
              List.copyOf(items.getOrDefault(id, List.of())),
              refs.getOrDefault(id, 0),
              promptRefs.getOrDefault(id, 0));
        });
  }

  @Override
  public BundleView create(String code, String name, String description, List<String> toolCodes) {
    String normalized = requireCode(code);
    requireName(name);
    List<String> tools = requireTools(toolCodes);
    Integer exists =
        jdbc.queryForObject(
            "select count(*) from tk_tool_bundle where code = ?", Integer.class, normalized);
    if (exists != null && exists > 0) {
      throw new BusinessException(ErrorCode.CONFLICT, "这个包标识已存在：" + normalized, "换一个 code");
    }
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into tk_tool_bundle (id, code, name, description) values (?, ?, ?, ?)",
        id,
        normalized,
        name.trim(),
        description == null ? "" : description.trim());
    replaceItems(id, tools);
    return view(id);
  }

  @Override
  public BundleView update(UUID id, String name, String description, List<String> toolCodes) {
    requireExists(id);
    requireName(name);
    List<String> tools = requireTools(toolCodes);
    jdbc.update(
        "update tk_tool_bundle set name = ?, description = ? where id = ?",
        name.trim(),
        description == null ? "" : description.trim(),
        id);
    replaceItems(id, tools);
    return view(id);
  }

  @Override
  public void delete(UUID id) {
    requireExists(id);
    // 级联删 tk_tool_bundle_item；as_assistant_bundle / as_prompt_bundle 的外键也是 cascade —— 但应用与
    // 提示词已展开的 as_assistant_tool / as_prompt_tool 行刻意不删（"删包不影响已引用它的应用/提示词"）。
    jdbc.update("delete from tk_tool_bundle where id = ?", id);
  }

  @Override
  public Set<String> expand(Collection<UUID> bundleIds) {
    if (bundleIds == null || bundleIds.isEmpty()) {
      return Set.of();
    }
    List<UUID> ids = bundleIds.stream().filter(x -> x != null).distinct().toList();
    if (ids.isEmpty()) {
      return Set.of();
    }
    String placeholders = String.join(",", ids.stream().map(x -> "?").toList());
    return new LinkedHashSet<>(
        jdbc.queryForList(
            "select tool_code from tk_tool_bundle_item where bundle_id in ("
                + placeholders
                + ") order by tool_code",
            String.class,
            ids.toArray()));
  }

  @Override
  public List<UUID> bundleIdsOf(UUID assistantId) {
    return jdbc.queryForList(
        "select bundle_id from as_assistant_bundle where assistant_id = ?",
        UUID.class,
        assistantId);
  }

  @Override
  public Set<UUID> existing(Collection<UUID> bundleIds) {
    if (bundleIds == null || bundleIds.isEmpty()) {
      return Set.of();
    }
    List<UUID> ids = bundleIds.stream().filter(x -> x != null).distinct().toList();
    if (ids.isEmpty()) {
      return Set.of();
    }
    String placeholders = String.join(",", ids.stream().map(x -> "?").toList());
    return new LinkedHashSet<>(
        jdbc.queryForList(
            "select id from tk_tool_bundle where id in (" + placeholders + ")",
            UUID.class,
            ids.toArray()));
  }

  private BundleView view(UUID id) {
    return list().stream()
        .filter(b -> b.id().equals(id))
        .findFirst()
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "这个包不存在", "刷新列表后重试"));
  }

  private void replaceItems(UUID bundleId, List<String> toolCodes) {
    jdbc.update("delete from tk_tool_bundle_item where bundle_id = ?", bundleId);
    for (String code : toolCodes) {
      jdbc.update(
          "insert into tk_tool_bundle_item (bundle_id, tool_code) values (?, ?)", bundleId, code);
    }
  }

  private void requireExists(UUID id) {
    Integer count =
        jdbc.queryForObject("select count(*) from tk_tool_bundle where id = ?", Integer.class, id);
    if (count == null || count == 0) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "这个包不存在", "刷新列表后重试");
    }
  }

  private static String requireCode(String code) {
    if (code == null || code.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "包标识不能为空", "例如 basic-ops");
    }
    String normalized = code.trim();
    if (!normalized.matches("[a-z0-9][a-z0-9-]{0,63}")) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "包标识只允许小写字母、数字与连字符，最长 64 位", "例如 basic-ops");
    }
    return normalized;
  }

  private static void requireName(String name) {
    if (name == null || name.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "包名不能为空", "例如 基础运维");
    }
  }

  /** 校验包内工具都存在且启用（停用的工具不允许再进包 —— 与"绑定只给启用的"同口径）。 */
  private List<String> requireTools(List<String> toolCodes) {
    if (toolCodes == null || toolCodes.isEmpty()) {
      return List.of();
    }
    List<String> wanted =
        toolCodes.stream()
            .filter(c -> c != null && !c.isBlank())
            .map(String::trim)
            .distinct()
            .toList();
    if (wanted.isEmpty()) {
      return List.of();
    }
    String placeholders = String.join(",", wanted.stream().map(x -> "?").toList());
    Set<String> enabled =
        new LinkedHashSet<>(
            jdbc.queryForList(
                "select code from tk_tool where enabled and code in (" + placeholders + ")",
                String.class,
                wanted.toArray()));
    List<String> unknown = wanted.stream().filter(c -> !enabled.contains(c)).toList();
    if (!unknown.isEmpty()) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "这些工具不存在或已停用：" + String.join("、", unknown), "刷新工具列表后重试");
    }
    return wanted;
  }
}
