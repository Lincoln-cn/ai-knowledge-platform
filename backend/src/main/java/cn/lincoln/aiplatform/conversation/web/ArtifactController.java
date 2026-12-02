package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.ArtifactService;
import cn.lincoln.aiplatform.platform.domain.AuditAction;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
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
  private final AuditLogPort audit;

  public ArtifactController(ArtifactService artifacts, AuditLogPort audit) {
    this.artifacts = artifacts;
    this.audit = audit;
  }

  /**
   * 列出这条会话的产物（0.12 · 对话页产物入口）。
   *
   * <p>★ 只给元信息：列表页要的是"有什么"，字节走下载端点。两者用同一套可见性判定（{@code ArtifactService}）。
   */
  @GetMapping("/{conversationId}/artifacts")
  @PreAuthorize("hasAuthority('conversation:view')")
  public cn.lincoln.aiplatform.platform.web.ApiResponse<List<ArtifactService.ArtifactSummary>> list(
      @PathVariable UUID conversationId, @AuthenticationPrincipal Jwt jwt) {
    return cn.lincoln.aiplatform.platform.web.ApiResponse.ok(
        artifacts.list(conversationId, subjectOf(jwt)));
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
    UUID viewer = subjectOf(jwt);
    ArtifactService.ArtifactContent content = artifacts.load(conversationId, artifactId, viewer);
    // ★ 0.12 · 工程欠账：下载留痕。明细只带元信息，不带内容 —— 审计不是内容仓库。
    audit.record(
        AuditAction.ARTIFACT_DOWNLOAD,
        "ARTIFACT",
        artifactId.toString(),
        viewer,
        Map.of(
            "name", content.name(),
            "mediaType", content.mediaType(),
            "sizeBytes", content.content().length));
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
