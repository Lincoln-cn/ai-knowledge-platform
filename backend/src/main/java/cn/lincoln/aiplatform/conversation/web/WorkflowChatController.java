package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.WorkflowChatService;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 编排应用在真实会话里的入口（0.19.1 C）—— 普通 JSON，不是 SSE。
 *
 * <p>★ 为什么不复用 {@code /conversations/chat}：那条端点的形状是"模型逐字吐字"， 而编排应用一次跑完整张图才有一个 reply；伪装成 token
 * 流只会让前端多一套假的增量状态。
 */
@RestController
@RequestMapping("/api/v1/conversations")
public class WorkflowChatController {

  private final WorkflowChatService service;

  public WorkflowChatController(WorkflowChatService service) {
    this.service = service;
  }

  public record Body(
      UUID appId,
      UUID conversationId,
      String question,
      UUID resumeExecutionId,
      String formAnswer,
      Boolean skip) {}

  @PostMapping("/workflow/chat")
  @PreAuthorize("hasAuthority('conversation:view')")
  public ApiResponse<WorkflowChatService.View> chat(
      @RequestBody Body body, @AuthenticationPrincipal Jwt jwt) {
    UUID userId = UUID.fromString(jwt.getSubject());
    WorkflowChatService.View result =
        body.resumeExecutionId() == null
            ? service.start(userId, body.appId(), body.conversationId(), body.question())
            : service.resume(
                userId,
                body.appId(),
                body.conversationId(),
                body.resumeExecutionId(),
                body.formAnswer(),
                Boolean.TRUE.equals(body.skip()));
    return ApiResponse.ok(result);
  }
}
