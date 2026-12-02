package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.ArtifactService;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工具产物的下载（{@code 0.10.x} · S5）。
 *
 * <p>★ <strong>为什么是"下载"而不是"列出"</strong>：S5 的判据只要求"停止后产物可下载"。列表与 缩略图属 S6
 * 的运行时状态页；这里先给一条能<strong>直接点通</strong>的路径，避免出现"产物在库里、 用户拿不到"的半成品。
 *
 * <p>★ 权限点 {@code conversation:view}（与 {@code stop} / {@code chat} 同一个）：下载是"用会话"这件事的 一部分。看不见 ⇒
 * 404（不是 403），判定在 {@link ArtifactService#load}。
 */
@RestController
@RequestMapping("/api/v1/conversations")
public class ArtifactController {

  private final ArtifactService artifacts;

  public ArtifactController(ArtifactService artifacts) {
    this.artifacts = artifacts;
  }

  /**
   * 下载一份产物。
   *
   * @param conversationId 会话 id
   * @param artifactId 产物 id
   * @param jwt 当前登录用户
   * @return 文件内容（{@code Content-Disposition: attachment}，文件名按 RFC 5987 编码，中文名不会乱码）
   */
  @GetMapping("/{conversationId}/artifacts/{artifactId}")
  @PreAuthorize("hasAuthority('conversation:view')")
  public ResponseEntity<byte[]> download(
      @PathVariable UUID conversationId,
      @PathVariable UUID artifactId,
      @AuthenticationPrincipal Jwt jwt) {
    ArtifactService.ArtifactContent content =
        artifacts.load(conversationId, artifactId, subjectOf(jwt));
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(content.mediaType()))
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(content.name(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(content.content());
  }

  private static UUID subjectOf(Jwt jwt) {
    try {
      return UUID.fromString(jwt.getSubject());
    } catch (RuntimeException invalid) {
      throw new cn.lincoln.aiplatform.platform.domain.BusinessException(
          cn.lincoln.aiplatform.platform.domain.ErrorCode.UNAUTHORIZED, "登录状态已失效", "请重新登录");
    }
  }
}
