package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.ConversationShareService;
import cn.lincoln.aiplatform.conversation.application.PublicConversationShareView;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录面读取一条会话分享（定向共享走这条）。
 *
 * <p>★ 与 {@link PublicShareController} 分开：公开面的正当性由令牌本身回答，这里多了一个"你是谁"—— 定向共享的令牌只对 {@code
 * cv_share.shared_with} 那个账号有效，其余账号看到的答案与"链接不存在"一样。
 *
 * <p>权限点用 {@code conversation:view}：能读会话才谈得上读分享；没有再借 {@code conversation:share}
 * （那是"能不能外发"的动作，语义不同）。
 */
@RestController
@RequestMapping("/api/v1/conversations/shares")
public class ConversationShareReadController {

  private final ConversationShareService shares;

  public ConversationShareReadController(ConversationShareService shares) {
    this.shares = shares;
  }

  @GetMapping("/{token}")
  @PreAuthorize("hasAuthority('conversation:view')")
  public ApiResponse<PublicConversationShareView> read(
      @PathVariable String token, @AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(shares.resolveForViewer(token, UUID.fromString(jwt.getSubject())));
  }
}
