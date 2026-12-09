package cn.lincoln.aiplatform.conversation.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 一次问答请求的链路账（C6）。
 *
 * <p>★ 它是<strong>旁路</strong>：写失败只记日志，绝不影响回答。理由与审计/工具留痕一致 —— 观测数据坏了不该让用户的那一轮失败；但也不能静默，所以适配器里对异常打
 * warn。
 *
 * <p>★ 读取权限是 {@code audit:view}，页面在「审计与风险 → 请求链路」：它带用户问句， 不能因为“只是耗时”就变成普通账号可查的侧门。
 */
public interface TraceStore {

  /** 建链路头。 */
  void begin(Begin begin);

  /** 追加一段。 */
  void span(Span span);

  /** 收尾（状态 + 总耗时 + 用量）。 */
  void finish(Finish finish);

  /** 按 traceId / 会话查列表；两者都可空，至少按时间倒序。 */
  List<Summary> list(String traceId, UUID conversationId, int limit);

  /** 单条链路 + 全部段。 */
  Optional<Detail> find(String traceId);

  record Begin(
      String traceId,
      UUID conversationId,
      UUID appId,
      UUID messageId,
      String question,
      Instant startedAt) {}

  record Span(
      String traceId,
      int seq,
      String kind,
      String name,
      String status,
      long durationMs,
      Map<String, Object> detail,
      Instant startedAt) {}

  record Finish(
      String traceId,
      String status,
      long totalMs,
      Integer promptTokens,
      Integer completionTokens,
      Instant finishedAt) {}

  record Summary(
      String traceId,
      UUID conversationId,
      UUID appId,
      UUID messageId,
      String question,
      String status,
      Long totalMs,
      Integer promptTokens,
      Integer completionTokens,
      Instant startedAt,
      Instant finishedAt,
      int spanCount) {}

  record SpanView(
      int seq,
      String kind,
      String name,
      String status,
      long durationMs,
      Map<String, Object> detail,
      Instant startedAt) {}

  record Detail(Summary summary, List<SpanView> spans) {}
}
