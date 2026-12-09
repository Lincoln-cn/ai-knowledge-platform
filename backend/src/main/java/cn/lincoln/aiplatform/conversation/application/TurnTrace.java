package cn.lincoln.aiplatform.conversation.application;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一轮问答的链路写入口（C6）。
 *
 * <p>★ 用对象而不是在 {@code ChatService} 里直接调 store：模型线程、工具循环、收尾线程都要写， 而段序必须连续；一个 {@link AtomicInteger}
 * 就够了。写入失败只 warn —— 观测不能反过来把回答弄挂。
 */
public final class TurnTrace {

  private static final Logger log = LoggerFactory.getLogger(TurnTrace.class);

  private final TraceStore store;
  private final String traceId;
  private final AtomicInteger seq = new AtomicInteger();

  public TurnTrace(TraceStore store, String traceId) {
    this.store = store;
    this.traceId = traceId;
  }

  /** 没有装配 trace 时用它，调用点不用到处判空。 */
  public static TurnTrace noop() {
    return new TurnTrace(null, null);
  }

  /** 建链路头；任何写失败都退回 noop —— 观测失败不能把这一轮回答变成失败。 */
  public static TurnTrace begin(
      TraceStore store,
      String traceId,
      java.util.UUID conversationId,
      java.util.UUID appId,
      java.util.UUID messageId,
      String question) {
    if (store == null || traceId == null) {
      return noop();
    }
    try {
      store.begin(
          new TraceStore.Begin(traceId, conversationId, appId, messageId, question, Instant.now()));
      return new TurnTrace(store, traceId);
    } catch (RuntimeException e) {
      log.warn("链路头写入失败（{}），本轮不记 trace：{}", traceId, e.toString());
      return noop();
    }
  }

  public String traceId() {
    return traceId;
  }

  public void span(
      String kind, String name, String status, long durationMs, Map<String, Object> detail) {
    if (store == null || traceId == null) {
      return;
    }
    try {
      store.span(
          new TraceStore.Span(
              traceId,
              seq.incrementAndGet(),
              kind,
              name,
              status,
              Math.max(0, durationMs),
              detail,
              Instant.now()));
    } catch (RuntimeException e) {
      log.warn("链路段写入失败（{} / {}），不影响本轮回答：{}", kind, name, e.toString());
    }
  }

  public void finish(String status, long totalMs, Integer promptTokens, Integer completionTokens) {
    if (store == null || traceId == null) {
      return;
    }
    try {
      store.finish(
          new TraceStore.Finish(
              traceId,
              status,
              Math.max(0, totalMs),
              promptTokens,
              completionTokens,
              Instant.now()));
    } catch (RuntimeException e) {
      log.warn("链路收尾写入失败（{}），不影响本轮回答：{}", traceId, e.toString());
    }
  }
}
