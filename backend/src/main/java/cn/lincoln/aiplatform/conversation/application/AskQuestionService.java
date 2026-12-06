package cn.lincoln.aiplatform.conversation.application;

import cn.lincoln.aiplatform.conversation.domain.stream.StreamEvent;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.springai.AskQuestionBridge;
import cn.lincoln.aiplatform.toolkit.springai.InvocationScope;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;

/**
 * 把社区工具集里「向用户提问」这件事桥到 SSE 上。
 *
 * <p>模型调用 {@code AskUserQuestion} 时，工具线程会阻塞在这里；SSE 先发一条 {@code question} 事件， 用户在页面上回答后，HTTP
 * 请求把答案交回，阻塞才解除。
 *
 * <p>★ 为什么不用轮询：工具调用本身就是同步阻塞的（{@code ToolLoop} 等 invoke 返回）， 轮询只会把同一个等待写两遍。这里用一个 {@link
 * CompletableFuture}，超时兜底成「没有回答」。
 */
@Service
public class AskQuestionService implements AskQuestionBridge {

  private static final Duration WAIT = Duration.ofMinutes(5);

  private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
  private final ThreadLocal<ChatService.EventSink> sink = new ThreadLocal<>();

  /** 一轮对话开始前绑定事件出口；工具线程与模型线程是同一个，ThreadLocal 够用。 */
  public void open(ChatService.EventSink eventSink) {
    sink.set(eventSink);
  }

  public void close() {
    sink.remove();
  }

  @Override
  public Map<String, String> ask(List<AskQuestionBridge.Question> questions) {
    ChatService.EventSink out = sink.get();
    InvocationRequest request = InvocationScope.current();
    if (out == null || request == null || request.conversationId() == null) {
      return unanswered(questions, "当前这条链路没有可交互的界面");
    }
    UUID id = UUID.randomUUID();
    CompletableFuture<Map<String, String>> future = new CompletableFuture<>();
    pending.put(id, new Pending(request.conversationId(), future));
    out.onEvent(
        new StreamEvent.QuestionEvent(
            id.toString(),
            request.conversationId().toString(),
            questions.stream().map(AskQuestionService::toEvent).toList()));
    try {
      return future.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      pending.remove(id);
      return unanswered(questions, "用户没有回答（超时）");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      pending.remove(id);
      return unanswered(questions, "等待被中断");
    } catch (Exception e) {
      pending.remove(id);
      return unanswered(questions, "等待回答失败：" + e.getMessage());
    }
  }

  /** 用户回答：只认本会话、仍在等待的那一个问题。 */
  public boolean answer(UUID conversationId, UUID questionId, Map<String, String> answers) {
    Pending waiting = pending.get(questionId);
    if (waiting == null || !waiting.conversationId().equals(conversationId)) {
      return false;
    }
    pending.remove(questionId);
    return waiting.future().complete(answers == null ? Map.of() : answers);
  }

  private static StreamEvent.Question toEvent(AskQuestionBridge.Question q) {
    return new StreamEvent.Question(
        q.header(),
        q.question(),
        q.multiSelect(),
        q.options().stream().map(o -> new StreamEvent.Option(o.label(), o.description())).toList());
  }

  private static Map<String, String> unanswered(
      List<AskQuestionBridge.Question> questions, String reason) {
    Map<String, String> answers = new LinkedHashMap<>();
    for (AskQuestionBridge.Question q : questions) {
      answers.put(q.question(), reason);
    }
    return answers;
  }

  private record Pending(UUID conversationId, CompletableFuture<Map<String, String>> future) {}
}
