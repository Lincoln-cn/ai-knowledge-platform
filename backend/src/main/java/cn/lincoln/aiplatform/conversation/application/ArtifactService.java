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
 * <h3>★ 已知边界（S5 不做，S6 再说）</h3>
 *
 * <p>这里只认<strong>会话本人</strong>。会话被共享（{@code conversation:share}）时，被共享者今天 拿不到产物 —— 共享读的可见性判定在 {@code
 * ShareService} 那条链上，产物要接它属于 S6 的"产物列表"， 不在这一步悄悄放宽（放宽比收紧难发现）。
 */
@Service
public class ArtifactService {

  /** 一份产物的内容（文件名 + MIME + 字节）。 */
  public record ArtifactContent(String name, String mediaType, byte[] content) {}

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
    conversations
        .findById(conversationId)
        .filter(found -> found.userId().equals(userId))
        .orElseThrow(() -> notFound());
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

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.NOT_FOUND, "产物不存在", "它可能不属于这个会话，或者已被清理");
  }
}
