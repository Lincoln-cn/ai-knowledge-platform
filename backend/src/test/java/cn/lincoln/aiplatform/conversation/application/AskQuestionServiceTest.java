package cn.lincoln.aiplatform.conversation.application;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.conversation.domain.stream.EventKind;
import cn.lincoln.aiplatform.conversation.domain.stream.StreamEvent;
import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.ask.AskQuestionBridge;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.springai.InvocationScope;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class AskQuestionServiceTest {

  private final AskQuestionService service = new AskQuestionService();

  @AfterEach
  void cleanup() {
    service.close();
    InvocationScope.clear();
  }

  @Test
  void questionGoesOutAndAnswerCompletesTheWait() throws Exception {
    UUID conversation = UUID.randomUUID();
    InvocationScope.set(
        new InvocationRequest(
            "inv-1",
            "AskUserQuestion",
            Map.of(),
            UUID.randomUUID(),
            ClassificationLevel.INTERNAL,
            conversation,
            List.of()));
    AtomicReference<StreamEvent.QuestionEvent> emitted = new AtomicReference<>();
    AtomicReference<CompletableFuture<Map<String, String>>> answer = new AtomicReference<>();
    service.open(
        conversation,
        event -> {
          if (event instanceof StreamEvent.QuestionEvent question) {
            emitted.set(question);
            answer.set(
                CompletableFuture.runAsync(
                        () -> {
                          try {
                            Thread.sleep(100);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          service.answer(
                              conversation,
                              UUID.fromString(question.questionId()),
                              Map.of("选哪个？", "A"));
                        })
                    .thenApply(ignored -> Map.<String, String>of()));
          }
        });

    Map<String, String> result =
        service.ask(
            List.of(
                new AskQuestionBridge.Question(
                    "确认", "选哪个？", false, List.of(new AskQuestionBridge.Option("A", "甲")))));

    assertThat(emitted.get()).isNotNull();
    assertThat(emitted.get().kind()).isEqualTo(EventKind.QUESTION);
    assertThat(emitted.get().questions()).hasSize(1);
    assertThat(result).containsEntry("选哪个？", "A");
    answer.get().get(1, TimeUnit.SECONDS);
  }
}
