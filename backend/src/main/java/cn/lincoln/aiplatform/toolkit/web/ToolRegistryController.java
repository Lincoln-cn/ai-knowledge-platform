package cn.lincoln.aiplatform.toolkit.web;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import cn.lincoln.aiplatform.toolkit.ToolCatalogPort;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工具登记表的管理面（{@code 0.13.0} · D4）。
 *
 * <p>★ 为什么开关放在登记表上、而不是另开一张表：{@code tk_tool.enabled} 本来就是"允许被放出"的名单 （{@code DevToolRegistry}
 * 一直按它过滤），只是此前没有管理入口 —— 再建一张 {@code tk_tool_enabled} 会让"这项工具到底开没开"有两个答案。这里只补入口，不改口径。
 *
 * <p>★ 权限复用平台系统管理（{@code system:manage}）：工具登记是全局配置， 不是某个应用或某次对话的动作。
 */
@RestController
@RequestMapping("/api/v1/tool-registry/tools")
public class ToolRegistryController {

  private final ToolCatalogPort catalog;

  public ToolRegistryController(ToolCatalogPort catalog) {
    this.catalog = catalog;
  }

  /**
   * 全部登记项（含停用的）。
   *
   * <p>★ 0.13.3：读权限放宽到 {@code assistant:view} / {@code assistant:edit} —— 应用配置与角色提示词的编辑者（CREATOR 只有
   * {@code assistant:edit}）要能挑工具；工具清单本身不含敏感数据。写（启停）仍是 {@code system:manage}。
   */
  @GetMapping
  @PreAuthorize("hasAnyAuthority('system:manage', 'assistant:view', 'assistant:edit')")
  public ApiResponse<List<ToolCatalogPort.ToolEntry>> list() {
    return ApiResponse.ok(catalog.entries());
  }

  /**
   * 开 / 关一项工具。
   *
   * <p>★ 停用不重启：{@code DevToolRegistry} 每次读登记表，下一轮对话就看不到它。
   *
   * @param code 工具稳定标识（与 {@code ToolExecutor.name()} 对齐）
   * @param body {@code {enabled: true|false}}
   */
  @PutMapping("/{code}/enabled")
  @PreAuthorize("hasAuthority('system:manage')")
  public ApiResponse<ToolCatalogPort.ToolEntry> toggle(
      @PathVariable String code, @RequestBody ToggleBody body) {
    if (body == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "缺少 enabled", "body 形如 {enabled: true}");
    }
    if (!catalog.setEnabled(code, body.enabled())) {
      throw new BusinessException(
          ErrorCode.NOT_FOUND,
          "没有这项工具",
          "工具标识要与代码里的执行器 name 对齐（如 python / echo / graph_neighbors）");
    }
    return ApiResponse.ok(
        catalog.entries().stream()
            .filter(entry -> entry.code().equals(code))
            .findFirst()
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "没有这项工具", "刷新列表后重试")));
  }

  /**
   * 开关请求体。
   *
   * @param enabled 是否允许被放出
   */
  public record ToggleBody(boolean enabled) {}
}
