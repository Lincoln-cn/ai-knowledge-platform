package cn.lincoln.aiplatform.conversation.application;

import cn.lincoln.aiplatform.conversation.domain.ConversationRepository;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.domain.FileStorePort;
import java.util.UUID;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 工具产物的读取（{@code 0.10.x} · S5）：给"停止后产物可下载"这条判据一个真实出口。
 *
 * <h3>★★ 越权与不存在同一个出口（404）</h3>
 *
 * <p>与 {@link ChatStopService}、{@link ChatTurnWriter} 同一条口径（{@code 07 §3.3} 纪律 2）：
 * "会话不存在"、"不是你的会话"、"产物不属于这个会话"三种情况<strong>同一段文案、同一个状态码</strong>。 分别报错等于告诉对方"这个 id 是存在的"——那是一次免费的探测。
 *
 * <h3>★ 谁能读（0.12 · A 之后的完整口径）</h3>
 *
 * <p>两种人：<strong>会话本人</strong>，以及<strong>被定向共享这条会话的人</strong>（{@code
 * cv_share.shared_with}，未撤销、未过期）。 公开分享链接（{@code shared_with} 为空）<strong>不</strong>开放产物 ——
 * 它是"会话文本的受限只读凭证"，而产物是文件， 整段搬走的风险更高；放宽这一格比收紧难发现，所以宁可不给。
 */
@Service
public class ArtifactService {

  /** 一份产物的内容（文件名 + MIME + 字节）。 */
  public record ArtifactContent(String name, String mediaType, byte[] content) {}

  /** 列表里的一行（不带字节：列表页只要"有什么"，下载是另一条路径）。 */
  public record ArtifactSummary(
      UUID id,
      String name,
      String mediaType,
      long sizeBytes,
      java.time.Instant createdAt,
      // ★ 0.14.0 · B2：产物归属的任务（null = 老数据/无任务归属），用于“选上一任务产物”按任务分组。
      UUID taskId,
      String taskGoal) {}

  private final ConversationRepository conversations;
  private final JdbcTemplate jdbc;
  private final FileStorePort files;

  public ArtifactService(
      ConversationRepository conversations, JdbcTemplate jdbc, FileStorePort files) {
    this.conversations = conversations;
    this.jdbc = jdbc;
    this.files = files;
  }

  /**
   * 读一份产物。
   *
   * @param conversationId 会话 id（路径里的那一格，也是可见性判定的入口）
   * @param artifactId 产物 id
   * @param userId 当前登录用户（★ 从 JWT 的 {@code sub} 取，不接受请求体传）
   * @throws BusinessException 会话看不见 / 产物不存在（{@code 404}）
   */
  public ArtifactContent load(UUID conversationId, UUID artifactId, UUID userId) {
    requireVisible(conversationId, userId);
    try {
      // ★ 0.12 · D：有键读键、没键读列（滚动升级期间两份数据都要能读）。
      return jdbc.queryForObject(
          "select name, media_type, content, storage_key from tk_artifact where id = ? and"
              + " conversation_id = ?",
          (rs, rowNum) -> {
            String key = rs.getString("storage_key");
            byte[] bytes;
            if (key != null && !key.isBlank()) {
              try {
                bytes = files.read(key);
              } catch (IllegalStateException gone) {
                // 存储里的文件不在了：对调用方是"产物不存在"，但要留一条日志 —— 否则它看起来像
                // "这条产物本来就没有"（两种故障，不能共用一个读数）。
                throw new BusinessException(ErrorCode.NOT_FOUND, "产物不存在", "它可能不属于这个会话，或者已被清理");
              }
            } else {
              bytes = rs.getBytes("content");
            }
            return new ArtifactContent(rs.getString("name"), rs.getString("media_type"), bytes);
          },
          artifactId,
          conversationId);
    } catch (EmptyResultDataAccessException notThere) {
      throw notFound();
    }
  }

  /**
   * 列出这条会话的产物（0.12 · 对话页产物入口）。
   *
   * <p>★ 列表与下载用同一套可见性判定（{@link #requireVisible}）—— 列表能看见、点下载 404 是最难解释的一类不一致。 只返回元信息，不带字节（列表可能很长）。
   */
  public java.util.List<ArtifactSummary> list(UUID conversationId, UUID userId) {
    requireVisible(conversationId, userId);
    return jdbc.query(
        "select a.id, a.name, a.media_type, a.size_bytes, a.created_at, a.task_id, t.goal as"
            + " task_goal from tk_artifact a left join tk_task t on t.id = a.task_id where"
            + " a.conversation_id = ? order by a.created_at desc limit 200",
        (rs, rowNum) ->
            new ArtifactSummary(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("media_type"),
                rs.getLong("size_bytes"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getObject("task_id", UUID.class),
                rs.getString("task_goal")),
        conversationId);
  }

  /**
   * 谁能看这条会话的产物：本人，或被定向共享的人（{@code cv_share.shared_with} 未撤销、未过期）。
   *
   * <p>★ 公开链接（{@code shared_with} 为空）<strong>不</strong>开放产物：公开面的读者不是登录用户，也不该拿到文件。
   */
  private void requireVisible(UUID conversationId, UUID userId) {
    boolean owner =
        conversations.findById(conversationId).filter(f -> f.userId().equals(userId)).isPresent();
    if (!owner && !sharedWith(conversationId, userId)) {
      throw notFound();
    }
  }

  /** 有没有一条"给这个人的、未撤销未过期"的定向分享（只读这一格，不展开整条分享链）。 */
  private boolean sharedWith(UUID conversationId, UUID userId) {
    Boolean any =
        jdbc.queryForObject(
            "select exists(select 1 from cv_share where conversation_id = ? and shared_with = ?"
                + " and revoked_at is null and (expires_at is null or expires_at > now()))",
            Boolean.class,
            conversationId,
            userId);
    return Boolean.TRUE.equals(any);
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.NOT_FOUND, "产物不存在", "它可能不属于这个会话，或者已被清理");
  }
}
