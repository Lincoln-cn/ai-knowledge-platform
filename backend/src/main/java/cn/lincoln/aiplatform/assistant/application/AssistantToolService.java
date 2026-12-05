package cn.lincoln.aiplatform.assistant.application;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.toolkit.ToolBundlePort;
import cn.lincoln.aiplatform.toolkit.ToolCatalogPort;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 应用的工具绑定（{@code 0.10.x} · S7）。
 *
 * <p>★ 读写在两张表上：{@code tk_tool}（平台登记了哪些工具）与 {@code as_assistant_tool} （这个应用允许哪几件）。语义只有一句：<strong>有行
 * = 只允许这些；无行 = 不挂工具</strong>。 所以"保存空列表"是合法且明确的 —— 它意味着这个应用不再给模型任何工具，而不是"回到默认"。
 *
 * <p>★ 校验放在这里而不是库里：{@code tool_code} 是字符串而不是外键（工具登记是平台级、可能先于应用存在， 反过来也允许应用绑定一个"稍后才会被重新启用"的工具 ——
 * 但今天所有 code 必须已在 {@code tk_tool} 里）， 因此写之前必须逐个核对存在性与 {@code enabled}。
 */
@Service
public class AssistantToolService {

  private final JdbcTemplate jdbc;
  private final ToolCatalogPort catalog;
  private final ToolBundlePort bundlePort;
  private final ToolBindingSupport bindingSupport;

  public AssistantToolService(
      JdbcTemplate jdbc,
      ToolCatalogPort catalog,
      ToolBundlePort bundlePort,
      ToolBindingSupport bindingSupport) {
    this.jdbc = jdbc;
    this.catalog = catalog;
    this.bundlePort = bundlePort;
    this.bindingSupport = bindingSupport;
  }

  /**
   * 平台有哪些工具（含停用的）、这个应用直接绑了哪些、以及全部工具包与该应用绑过的包。
   *
   * <p>★ {@code bound} 仍然只表示<strong>应用自己的</strong>绑定（勾选框读它，取消勾选才取消得掉）；角色提示词带入的工具另列在 {@code
   * promptTools}，运行期取二者并集。
   */
  public View view(UUID assistantId) {
    requireAssistant(assistantId);
    Set<String> bound = bound(assistantId);
    List<Available> available =
        catalog.entries().stream()
            .map(
                e ->
                    new Available(
                        e.code(), e.name(), e.description(), e.enabled(), bound.contains(e.code())))
            .toList();
    List<UUID> boundBundleIds = bundlePort.bundleIdsOf(assistantId);
    List<PromptTool> promptTools = promptTools(assistantId);
    Set<String> effective = new java.util.LinkedHashSet<>(bound);
    promptTools.forEach(t -> effective.add(t.code()));
    return new View(
        available, bound, bundlePort.list(), boundBundleIds, promptTools, Set.copyOf(effective));
  }

  /** 应用所选角色提示词带入的工具（按提示词与工具名排序，供界面只读展示）。 */
  private List<PromptTool> promptTools(UUID assistantId) {
    return jdbc.query(
        "select pt.tool_code, t.name, pc.id as prompt_id, pc.role_name"
            + " from as_assistant_prompt ap"
            + " join as_prompt_config pc on pc.id = ap.prompt_config_id"
            + " join as_prompt_tool pt on pt.prompt_config_id = pc.id and pt.enabled"
            + " join tk_tool t on t.code = pt.tool_code and t.enabled"
            + " where ap.assistant_id = ? and pc.kind = 'ROLE'"
            + " order by pc.role_name, pt.tool_code",
        (rs, n) ->
            new PromptTool(
                rs.getString("tool_code"),
                rs.getString("name"),
                rs.getObject("prompt_id", UUID.class),
                rs.getString("role_name")),
        assistantId);
  }

  /** 兼容旧调用（只给工具名）：等价于没有选任何包。 */
  @Transactional
  public Set<String> bind(UUID assistantId, List<String> codes) {
    return bind(assistantId, codes, List.of());
  }

  /**
   * 全量替换绑定（空列表 = 一件都不给）。选了包时，包内工具**在落库前展开成单个工具名** —— 运行时仍按 {@code tk_tool} ∩ 工具名判定，包不参与权限。
   *
   * @param assistantId 应用 id
   * @param codes 直接勾选的工具 code
   * @param bundleIds 选择整包的 id（包内工具会与 codes 取并集）
   * @return 保存后的绑定
   */
  @Transactional
  public Set<String> bind(UUID assistantId, List<String> codes, Collection<UUID> bundleIds) {
    requireAssistant(assistantId);
    ToolBindingSupport.Resolution resolved = bindingSupport.resolve(codes, bundleIds);
    List<String> wanted = resolved.toolCodes();
    List<UUID> wantedBundles = resolved.bundleIds();
    jdbc.update("delete from as_assistant_tool where assistant_id = ?", assistantId);
    for (String code : wanted) {
      jdbc.update(
          "insert into as_assistant_tool (assistant_id, tool_code) values (?, ?)",
          assistantId,
          code);
    }
    jdbc.update("delete from as_assistant_bundle where assistant_id = ?", assistantId);
    for (UUID bundleId : wantedBundles) {
      jdbc.update(
          "insert into as_assistant_bundle (assistant_id, bundle_id) values (?, ?)",
          assistantId,
          bundleId);
    }
    return Set.copyOf(wanted);
  }

  /** 应用<strong>直接</strong>绑定的 code（不含提示词带入的）。 */
  public Set<String> bound(UUID assistantId) {
    return Set.copyOf(
        jdbc.queryForList(
            "select tool_code from as_assistant_tool where assistant_id = ? and enabled",
            String.class,
            assistantId));
  }

  private void requireAssistant(UUID assistantId) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from as_assistant where id = ?", Integer.class, assistantId);
    if (count == null || count == 0) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "应用不存在", "确认应用是否已删除");
    }
  }

  /**
   * 工具视图。
   *
   * @param available 平台工具（带"这个应用直接绑没绑"）
   * @param bound 这个应用直接绑定的 code（已经包含从包展开出来的；不含提示词带入的）
   * @param bundles 全部工具包（含"被 N 个应用 / N 个提示词引用"）
   * @param boundBundleIds 这个应用绑定过的包
   * @param promptTools 所选角色提示词带入的工具（只读来源）
   * @param effective 运行期实际可用的并集（bound ∪ promptTools）
   */
  public record View(
      List<Available> available,
      Set<String> bound,
      List<ToolBundlePort.BundleView> bundles,
      List<UUID> boundBundleIds,
      List<PromptTool> promptTools,
      Set<String> effective) {}

  /**
   * 一件由提示词带入的工具。
   *
   * @param code 工具 code
   * @param name 工具显示名
   * @param promptId 来源提示词 id
   * @param promptName 来源提示词名称
   */
  public record PromptTool(String code, String name, UUID promptId, String promptName) {}

  /**
   * 一件可用工具。
   *
   * @param code 稳定标识
   * @param name 显示名
   * @param description 说明
   * @param enabled 平台是否启用
   * @param bound 这个应用是否绑定
   */
  public record Available(
      String code, String name, String description, boolean enabled, boolean bound) {}
}
