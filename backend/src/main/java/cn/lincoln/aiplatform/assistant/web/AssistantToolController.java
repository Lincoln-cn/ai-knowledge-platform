package cn.lincoln.aiplatform.assistant.web;

import cn.lincoln.aiplatform.assistant.application.AssistantToolService;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 应用的工具绑定（{@code 0.10.x} · S7）。
 *
 * <p>为什么挂在应用下而不是"工具的授权"下：绑定是应用自己的配置（和知识库、提示词同层），改它的人应该是 应用的管理者，不是平台工具的维护者。读走 {@code
 * assistant:view}、写走 {@code assistant:edit}。
 *
 * <p>★ 全量替换而不是增删：界面是一组勾选框，"保存"提交的就是最终集合；分增删会让"取消勾选"与"没绑过" 产生两条不同的代码路径。
 */
@RestController
@RequestMapping("/api/v1/assistants/{assistantId}/tools")
public class AssistantToolController {

  private final AssistantToolService service;

  public AssistantToolController(AssistantToolService service) {
    this.service = service;
  }

  /**
   * 平台工具 + 这个应用绑了哪些。
   *
   * @param assistantId 应用 id
   * @return 工具视图
   */
  @GetMapping
  @PreAuthorize("hasAuthority('assistant:view')")
  public ApiResponse<AssistantToolService.View> view(@PathVariable UUID assistantId) {
    return ApiResponse.ok(service.view(assistantId));
  }

  /**
   * 保存绑定（全量替换）。选了包时，包内工具在**落库前展开成单个工具名**（运行时仍按工具名判定）。
   *
   * @param assistantId 应用 id
   * @param body 直接勾选的工具 code + 选择整包的 id（空 = 一件都不给）
   * @return 保存后的视图
   */
  @PutMapping
  @PreAuthorize("hasAuthority('assistant:edit')")
  public ApiResponse<AssistantToolService.View> bind(
      @PathVariable UUID assistantId, @RequestBody BindBody body) {
    service.bind(assistantId, body.codes(), body.bundleIds());
    return ApiResponse.ok(service.view(assistantId));
  }

  /**
   * 绑定请求体。
   *
   * @param codes 工具 code；null 视为空
   * @param bundleIds 工具包 id；null 视为空
   */
  public record BindBody(List<String> codes, List<UUID> bundleIds) {}
}
