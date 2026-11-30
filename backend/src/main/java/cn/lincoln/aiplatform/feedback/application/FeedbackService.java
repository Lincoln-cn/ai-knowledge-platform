package cn.lincoln.aiplatform.feedback.application;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.feedback.FeedbackPromotionPort;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 反馈管理读/写用例（契约 {@code /feedbacks} 六个端点，Issue {@code #194}）。
 *
 * <p>★ 数据口径：赞踩本身在 {@code cv_message.feedback}（V35），处理状态在 {@code
 * cv_feedback_state}（V37）。本类不复制问题/答案：问题取同会话中该助手消息之前最近一条 USER
 * 消息，答案取该助手消息正文。这样历史赞踩不需要回填，且“改一条消息正文”不会出现两份不一致的副本。
 *
 * <p>★ 状态机：{@code PENDING → PROCESSING → RESOLVED / IGNORED}；后两者可通过 reopen 回到
 * PROCESSING。本类只校验目标状态取值与 RESOLVED 必须有处理说明，不替运营决定合法迁移顺序 —— 页面已经按状态给了按钮，后端再拦一次“只能从 PENDING 到
 * PROCESSING”只会让批量办理更脆。
 */
@Service
public class FeedbackService {

  private static final Set<String> STATUSES =
      Set.of("PENDING", "PROCESSING", "RESOLVED", "IGNORED");

  private static final String BASE_SELECT =
      """
      select m.id,
             c.assistant_id as app_id,
             coalesce(a.name, '通用问答') as app_name,
             m.conversation_id,
             nullif(c.title, '') as conversation_title,
             m.feedback as type,
             coalesce((select pm.content
                         from cv_message pm
                        where pm.conversation_id = m.conversation_id
                          and pm.role = 'USER'
                          and pm.created_at < m.created_at
                        order by pm.created_at desc, pm.id desc
                        limit 1), '') as question,
             m.content as answer,
             '' as comment,
             coalesce(s.status, 'PENDING') as status,
             s.assignee,
             coalesce(s.resolution, '') as resolution,
             s.promoted_to_kb_id,
             kb.name as promoted_to_kb_name,
             m.created_at,
             s.handled_at,
             c.user_id as requester_id
        from cv_message m
        join cv_conversation c on c.id = m.conversation_id
        left join as_assistant a on a.id = c.assistant_id
        left join cv_feedback_state s on s.message_id = m.id
        left join kb_knowledge_base kb on kb.id = s.promoted_to_kb_id
       where m.feedback is not null
         and c.deleted_at is null
      """;

  private final NamedParameterJdbcTemplate jdbc;
  private final FeedbackPromotionPort promotions;

  public FeedbackService(NamedParameterJdbcTemplate jdbc, FeedbackPromotionPort promotions) {
    this.jdbc = jdbc;
    this.promotions = promotions;
  }

  /** 列表：分页 + status/appId/mine/keyword 过滤；只返回有赞踩的消息。 */
  public FeedbackPage list(
      String status, UUID appId, boolean mine, UUID userId, String keyword, int page, int size) {
    int safePage = Math.max(1, page);
    int safeSize = Math.min(100, Math.max(1, size));
    MapSqlParameterSource params = new MapSqlParameterSource();
    StringBuilder where = new StringBuilder();
    if (status != null && !status.isBlank()) {
      String normalized = normalizeStatus(status);
      where.append(" and coalesce(s.status, 'PENDING') = :status");
      params.addValue("status", normalized);
    }
    if (appId != null) {
      where.append(" and c.assistant_id = :appId");
      params.addValue("appId", appId);
    }
    if (mine) {
      where.append(" and c.user_id = :userId");
      params.addValue("userId", userId);
    }
    if (keyword != null && !keyword.isBlank()) {
      where.append(
          """
           and (m.content ilike :keyword
                or c.title ilike :keyword
                or exists (select 1 from cv_message q
                            where q.conversation_id = m.conversation_id
                              and q.role = 'USER'
                              and q.created_at < m.created_at
                              and q.content ilike :keyword))
          """);
      params.addValue("keyword", "%" + keyword.trim() + "%");
    }

    String base = BASE_SELECT + where;
    Long total = jdbc.queryForObject("select count(*) from (" + base + ") t", params, Long.class);
    params.addValue("limit", safeSize).addValue("offset", (safePage - 1) * safeSize);
    List<FeedbackView> rows =
        jdbc.query(
            base + " order by m.created_at desc, m.id desc limit :limit offset :offset",
            params,
            (rs, rowNum) -> map(rs));
    return new FeedbackPage(rows, total == null ? 0L : total, safePage, safeSize);
  }

  /** 统计：四个状态都给数（缺的补 0），避免前端把 undefined 画成 0。 */
  public Map<String, Long> stats() {
    Map<String, Long> result = new LinkedHashMap<>();
    for (String s : List.of("PENDING", "PROCESSING", "RESOLVED", "IGNORED")) {
      result.put(s, 0L);
    }
    jdbc.query(
        """
        select coalesce(s.status, 'PENDING') as status, count(*) as n
          from cv_message m
          join cv_conversation c on c.id = m.conversation_id
          left join cv_feedback_state s on s.message_id = m.id
         where m.feedback is not null and c.deleted_at is null
         group by coalesce(s.status, 'PENDING')
        """,
        Map.of(),
        rs -> {
          result.put(rs.getString("status"), rs.getLong("n"));
        });
    return result;
  }

  /** 单条详情；id 是消息 id（见类注释）。 */
  public FeedbackView get(UUID id) {
    List<FeedbackView> rows =
        jdbc.query(BASE_SELECT + " and m.id = :id", Map.of("id", id), (rs, n) -> map(rs));
    if (rows.isEmpty()) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "反馈不存在：" + id);
    }
    return rows.get(0);
  }

  /**
   * 单条办理。
   *
   * <p>★ 批量入口也逐条调用本方法：这样每条在自己的事务里，失败一条不会回滚已办成的；回执逐条给原因（契约明确要求）。
   *
   * <p>★ 每次办理都写一行 {@code cv_feedback_event}（{@code #208}）：{@code cv_feedback_state} 只装当前状态， 重开还会清
   * {@code handled_at} —— 不单独记历史的话，「处理过又重开」在库里与「从未处理」不可区分。
   */
  @Transactional
  public FeedbackView handle(
      UUID id, String status, String assignee, String resolution, UUID promoteToKbId) {
    return handle(id, status, assignee, resolution, promoteToKbId, null, "办理");
  }

  /**
   * 单条办理（带操作人与动作来源）。
   *
   * @param actorId 操作人；批量入口传 {@code null} 时仍会记事件，只是没有"谁"
   * @param note 动作来源（办理 / 批量办理）；写进事件表，供时间线显示
   */
  @Transactional
  public FeedbackView handle(
      UUID id,
      String status,
      String assignee,
      String resolution,
      UUID promoteToKbId,
      UUID actorId,
      String note) {
    String normalized = normalizeStatus(status);
    ensureFeedback(id);
    String fromStatus = currentStatus(id);
    String safeResolution = resolution == null ? "" : resolution.trim();
    if ("RESOLVED".equals(normalized) && safeResolution.isEmpty()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "处理为「已处理」时必须填写处理说明");
    }
    if (promoteToKbId != null && !knowledgeBaseExists(promoteToKbId)) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "知识库不存在：" + promoteToKbId);
    }
    String safeAssignee = assignee == null || assignee.isBlank() ? null : assignee.trim();
    jdbc.update(
        """
        insert into cv_feedback_state
          (message_id, status, assignee, resolution, promoted_to_kb_id, handled_at, updated_at)
        values
          (:id, :status, :assignee, :resolution, :kb,
           case when :status in ('RESOLVED', 'IGNORED') then now() else null end, now())
        on conflict (message_id) do update
           set status = excluded.status,
               assignee = excluded.assignee,
               resolution = excluded.resolution,
               promoted_to_kb_id = excluded.promoted_to_kb_id,
               handled_at = excluded.handled_at,
               updated_at = now()
        """,
        new MapSqlParameterSource()
            .addValue("id", id)
            .addValue("status", normalized)
            .addValue("assignee", safeAssignee)
            .addValue("resolution", safeResolution)
            .addValue("kb", promoteToKbId));
    recordEvent(id, fromStatus, normalized, safeAssignee, safeResolution, actorId, note);
    FeedbackView saved = get(id);
    if (promoteToKbId != null) {
      promotions.promote(
          promoteToKbId, id, saved.conversationId(), saved.question(), saved.answer());
    }
    return saved;
  }

  /**
   * 重新打开：RESOLVED/IGNORED → PROCESSING，清空处理时间。
   *
   * <p>★ 这里正是最需要事件表的地方：{@code handled_at} 被清空后，若不记事件， 「办过又被打回」在状态行里完全看不出来（见 {@code #208}）。
   */
  @Transactional
  public FeedbackView reopen(UUID id) {
    return reopen(id, null);
  }

  /**
   * 重新打开（带操作人）。
   *
   * @param actorId 操作人；为 {@code null} 时事件仍写，只是没有"谁"
   */
  @Transactional
  public FeedbackView reopen(UUID id, UUID actorId) {
    ensureFeedback(id);
    String fromStatus = currentStatus(id);
    jdbc.update(
        """
        insert into cv_feedback_state (message_id, status, handled_at, updated_at)
        values (:id, 'PROCESSING', null, now())
        on conflict (message_id) do update
           set status = 'PROCESSING', handled_at = null, updated_at = now()
        """,
        Map.of("id", id));
    recordEvent(id, fromStatus, "PROCESSING", null, "", actorId, "重新打开");
    return get(id);
  }

  /**
   * 一条反馈的流转记录（按时间正序，最早在前）。
   *
   * <p>★ 时间线为空是合法的：存量反馈在 {@code V129} 之前办理过，当时没有事件表。 界面要说「没有可显示的记录」而不是「从未处理过」—— 两者不是一回事。
   */
  public List<FeedbackEvent> events(UUID id) {
    ensureFeedback(id);
    return jdbc.query(
        """
        select e.id, e.from_status, e.to_status, e.assignee, e.resolution,
               e.actor_id, u.display_name as actor_name, e.note, e.created_at
          from cv_feedback_event e
          left join iam_user u on u.id = e.actor_id
         where e.message_id = :id
         order by e.created_at, e.id
        """,
        Map.of("id", id),
        (rs, n) ->
            new FeedbackEvent(
                rs.getObject("id", UUID.class),
                rs.getString("from_status"),
                rs.getString("to_status"),
                rs.getString("assignee"),
                rs.getString("resolution"),
                rs.getObject("actor_id", UUID.class),
                rs.getString("actor_name"),
                rs.getString("note"),
                toInstant(rs, "created_at")));
  }

  /** 批量入口把 assigneeId 解析成显示名；用户不存在时给可读 400。 */
  public String assigneeName(UUID assigneeId) {
    List<String> names =
        jdbc.query(
            "select display_name from iam_user where id = :id and deleted_at is null",
            Map.of("id", assigneeId),
            (rs, n) -> rs.getString(1));
    if (names.isEmpty()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "处理人不存在：" + assigneeId);
    }
    return names.get(0);
  }

  /**
   * 写一行流转记录。
   *
   * <p>★ 为什么不吞异常：事件行是「后来复盘」的唯一依据，写失败必须让办理失败 —— 这正是一个"看起来成功、其实没留痕"的假绿最容易发生的地方。
   */
  private void recordEvent(
      UUID id,
      String fromStatus,
      String toStatus,
      String assignee,
      String resolution,
      UUID actorId,
      String note) {
    jdbc.update(
        """
        insert into cv_feedback_event
          (id, message_id, from_status, to_status, assignee, resolution, actor_id, note)
        values
          (:id, :messageId, :fromStatus, :toStatus, :assignee, :resolution, :actorId, :note)
        """,
        new MapSqlParameterSource()
            .addValue("id", UUID.randomUUID())
            .addValue("messageId", id)
            .addValue("fromStatus", fromStatus)
            .addValue("toStatus", toStatus)
            .addValue("assignee", assignee)
            .addValue("resolution", resolution == null ? "" : resolution)
            .addValue("actorId", actorId)
            .addValue("note", note == null ? "" : note));
  }

  /** 当前状态；没有状态行 = {@code null}（语义是"还没进过流程"，不是 PENDING）。 */
  private String currentStatus(UUID id) {
    List<String> rows =
        jdbc.query(
            "select status from cv_feedback_state where message_id = :id",
            Map.of("id", id),
            (rs, n) -> rs.getString(1));
    return rows.isEmpty() ? null : rows.get(0);
  }

  private void ensureFeedback(UUID id) {
    Long n =
        jdbc.queryForObject(
            """
            select count(*) from cv_message m
              join cv_conversation c on c.id = m.conversation_id
             where m.id = :id and m.feedback is not null and c.deleted_at is null
            """,
            Map.of("id", id),
            Long.class);
    if (n == null || n == 0) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "反馈不存在：" + id);
    }
  }

  private boolean knowledgeBaseExists(UUID id) {
    Long n =
        jdbc.queryForObject(
            "select count(*) from kb_knowledge_base where id = :id", Map.of("id", id), Long.class);
    return n != null && n > 0;
  }

  private static String normalizeStatus(String status) {
    String normalized = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
    if (!STATUSES.contains(normalized)) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "反馈状态非法：" + status + "（合法值：PENDING/PROCESSING/RESOLVED/IGNORED）");
    }
    return normalized;
  }

  private static FeedbackView map(ResultSet rs) throws SQLException {
    return new FeedbackView(
        rs.getObject("id", UUID.class),
        rs.getObject("app_id", UUID.class),
        rs.getString("app_name"),
        rs.getObject("conversation_id", UUID.class),
        rs.getString("conversation_title"),
        rs.getString("type"),
        rs.getString("question"),
        rs.getString("answer"),
        rs.getString("comment"),
        rs.getString("status"),
        rs.getString("assignee"),
        rs.getString("resolution"),
        rs.getObject("promoted_to_kb_id", UUID.class),
        rs.getString("promoted_to_kb_name"),
        toInstant(rs, "created_at"),
        toInstant(rs, "handled_at"),
        rs.getObject("requester_id", UUID.class));
  }

  private static Instant toInstant(ResultSet rs, String column) throws SQLException {
    var ts = rs.getTimestamp(column);
    return ts == null ? null : ts.toInstant();
  }

  public record FeedbackView(
      UUID id,
      UUID appId,
      String appName,
      UUID conversationId,
      String conversationTitle,
      String type,
      String question,
      String answer,
      String comment,
      String status,
      String assignee,
      String resolution,
      UUID promotedToKbId,
      String promotedToKbName,
      Instant createdAt,
      Instant handledAt,
      UUID requesterId) {}

  public record FeedbackPage(List<FeedbackView> list, long total, int page, int size) {}

  /**
   * 一条流转记录。
   *
   * @param fromStatus 变更前状态；{@code null} = 第一次进入流程
   * @param toStatus 变更后状态
   * @param actorName 操作人显示名；操作人已被删除时为 {@code null}（记录仍在）
   * @param note 动作来源（办理 / 批量办理 / 重新打开）
   */
  public record FeedbackEvent(
      UUID id,
      String fromStatus,
      String toStatus,
      String assignee,
      String resolution,
      UUID actorId,
      String actorName,
      String note,
      Instant createdAt) {}

  public record BatchResult(List<FeedbackView> accepted, List<Rejected> rejected) {}

  public record Rejected(UUID id, String reason) {}
}
