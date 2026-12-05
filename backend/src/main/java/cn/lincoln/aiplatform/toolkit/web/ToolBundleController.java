package cn.lincoln.aiplatform.toolkit.web;

import cn.lincoln.aiplatform.platform.web.ApiResponse;
import cn.lincoln.aiplatform.toolkit.ToolBundlePort;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工具包的管理面（{@code 0.13.x} · 1.1）。
 *
 * <p>★ 包不是权限：它只是"一次勾选多件工具"的编辑期便利，落库时展开成 {@code as_assistant_tool} 的单个工具名； 运行时判定仍按工具名，删包不影响已引用它的应用。
 *
 * <p>★ 权限复用 {@code system:manage}：与 {@link ToolRegistryController} 同口径 —— 工具与包都是全局配置，
 * 不是某个应用或某次对话的动作。
 */
@RestController
@RequestMapping("/api/v1/tool-registry/bundles")
public class ToolBundleController {

  private final ToolBundlePort bundles;

  public ToolBundleController(ToolBundlePort bundles) {
    this.bundles = bundles;
  }

  /**
   * 全部包（含包内工具与"被 N 个应用引用"）。
   *
   * <p>★ 0.13.3：读权限放宽到 {@code assistant:view} / {@code assistant:edit}（理由同 {@code
   * ToolRegistryController#list}）；写仍是 {@code system:manage}。
   */
  @GetMapping
  @PreAuthorize("hasAnyAuthority('system:manage', 'assistant:view', 'assistant:edit')")
  public ApiResponse<List<ToolBundlePort.BundleView>> list() {
    return ApiResponse.ok(bundles.list());
  }

  @PostMapping
  @PreAuthorize("hasAuthority('system:manage')")
  public ApiResponse<ToolBundlePort.BundleView> create(@RequestBody BundleBody body) {
    return ApiResponse.ok(
        bundles.create(body.code(), body.name(), body.description(), body.toolCodes()));
  }

  @PutMapping("/{id}")
  @PreAuthorize("hasAuthority('system:manage')")
  public ApiResponse<ToolBundlePort.BundleView> update(
      @PathVariable UUID id, @RequestBody BundleBody body) {
    return ApiResponse.ok(bundles.update(id, body.name(), body.description(), body.toolCodes()));
  }

  @DeleteMapping("/{id}")
  @PreAuthorize("hasAuthority('system:manage')")
  public ApiResponse<Void> delete(@PathVariable UUID id) {
    bundles.delete(id);
    return ApiResponse.ok(null);
  }

  /**
   * 请求体。
   *
   * @param code 仅新建时用；改包不改 code
   * @param name 显示名
   * @param description 说明
   * @param toolCodes 包内工具（全量替换）
   */
  public record BundleBody(String code, String name, String description, List<String> toolCodes) {}
}
