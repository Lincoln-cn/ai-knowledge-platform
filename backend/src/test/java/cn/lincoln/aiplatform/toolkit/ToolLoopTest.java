package cn.lincoln.aiplatform.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.LoopReply;
import cn.lincoln.aiplatform.platform.model.ToolCall;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.infrastructure.EchoToolExecutor;
import cn.lincoln.aiplatform.toolkit.infrastructure.SlowToolExecutor;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 工具循环的规则（{@code 0.10.x} · S4）。
 *
 * <p>★ 每个用例都对应计划里的一条判据，而不是"把能跑通的路径走一遍"：
 *
 * <ul>
 *   <li>每对 {@code tool_call}/{@code tool_result} 一一配对（缺一条前端永远转圈）；
 *   <li>工具不存在是<strong>一条结果</strong>、不是异常（循环要继续）；
 *   <li>单轮调用数超限的调用也要有结果（{@code NOT_EXECUTED}）；
 *   <li>轮数用尽时如实标记 {@code truncated}，不伪装成模型结束。
 * </ul>
 */
class ToolLoopTest {

  private static final UUID MODEL = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final ScopeFilter SCOPE = null;
  private static final ToolSpec ECHO = new EchoToolExecutor().spec();

  @Test
  void echoRoundTripProducesPairedStepsAndContinuesToPlainAnswer() {
    FakeChat chat = new FakeChat();
    chat.replies.add(
        new LoopReply(
            "",
            List.of(new ToolCall("call-1", "echo", "{\"text\":\"你好\"}")),
            "tool_calls",
            ChatPort.Completion.withoutUsage("")));
    chat.replies.add(LoopReply.text("收到。", ChatPort.Completion.withoutUsage("收到。")));

    RecordingListener listener = new RecordingListener();
    ToolLoop loop = new ToolLoop(chat, new FakeRegistry());

    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("回显一下")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            listener);

    assertThat(result.text()).isEqualTo("收到。");
    assertThat(result.truncated()).isFalse();
    assertThat(result.steps()).hasSize(1);
    assertThat(result.steps().get(0).status()).isEqualTo("SUCCEEDED");
    assertThat(result.steps().get(0).content()).isEqualTo("你好");
    assertThat(listener.events).containsExactly("call:call-1", "result:call-1");
    assertThat(chat.calls).hasSize(2);
    // ★ 第二轮的消息里必须出现 assistant(tool_calls) + tool 结果，否则模型看不到工具回了什么
    List<ChatMessage> secondRound = chat.seen.get(1);
    assertThat(secondRound)
        .anySatisfy(
            m -> {
              assertThat(m.role()).isEqualTo(ChatMessage.Role.TOOL);
              assertThat(m.toolCallId()).isEqualTo("call-1");
              assertThat(m.content()).isEqualTo("你好");
            });
  }

  @Test
  void identicalCallsAreCutOffAfterThreeExecutions() {
    FakeChat chat = new FakeChat();
    List<ToolCall> calls = new ArrayList<>();
    for (int i = 1; i <= 4; i++) {
      calls.add(new ToolCall("call-" + i, "echo", "{\"text\":\"again\"}"));
    }
    chat.replies.add(new LoopReply("", calls, "tool_calls", ChatPort.Completion.withoutUsage("")));
    chat.replies.add(LoopReply.text("换一个说法。", ChatPort.Completion.withoutUsage("")));

    ToolLoop loop = new ToolLoop(chat, new FakeRegistry());
    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("重复调用")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            ToolLoop.Listener.noop());

    assertThat(result.steps()).hasSize(4);
    assertThat(result.steps().subList(0, 3))
        .extracting(ToolLoop.Step::status)
        .containsOnly("SUCCEEDED");
    assertThat(result.steps().get(3).status()).isEqualTo("LOOP_DETECTED");
    assertThat(result.steps().get(3).content()).contains("完全相同的参数");
    assertThat(result.text()).isEqualTo("换一个说法。");
  }

  @Test
  void unknownToolBecomesStructuredStepAndLoopContinues() {
    FakeChat chat = new FakeChat();
    chat.replies.add(
        new LoopReply(
            "",
            List.of(new ToolCall("call-2", "ghost", "{}")),
            "tool_calls",
            ChatPort.Completion.withoutUsage("")));
    chat.replies.add(LoopReply.text("换个方式回答。", ChatPort.Completion.withoutUsage("")));

    ToolLoop loop = new ToolLoop(chat, new FakeRegistry());
    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("试试不存在的工具")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            ToolLoop.Listener.noop());

    assertThat(result.steps()).hasSize(1);
    assertThat(result.steps().get(0).status()).isEqualTo("NOT_FOUND");
    assertThat(result.steps().get(0).content()).contains("没有名为「ghost」的工具");
    // ★ 一轮工具失败不能把整轮问答弄失败
    assertThat(result.text()).isEqualTo("换个方式回答。");
  }

  @Test
  void callsBeyondPerRoundLimitAreRecordedAsNotExecuted() {
    FakeChat chat = new FakeChat();
    List<ToolCall> six = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      six.add(new ToolCall("call-" + i, "echo", "{\"text\":\"" + i + "\"}"));
    }
    chat.replies.add(new LoopReply("", six, "tool_calls", ChatPort.Completion.withoutUsage("")));
    chat.replies.add(LoopReply.text("好。", ChatPort.Completion.withoutUsage("")));

    ToolLoop loop = new ToolLoop(chat, new FakeRegistry(), 4, 5);
    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("一次要六个")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            ToolLoop.Listener.noop());

    assertThat(result.steps()).hasSize(6);
    assertThat(result.steps().get(5).status()).isEqualTo("NOT_EXECUTED");
    assertThat(result.steps().get(5).content()).contains("到了上限");
  }

  @Test
  void roundsExhaustedReportsTruncatedInsteadOfPretendingTheModelFinished() {
    FakeChat chat = new FakeChat();
    for (int i = 0; i < 3; i++) {
      chat.replies.add(
          new LoopReply(
              "",
              List.of(new ToolCall("call-" + i, "echo", "{\"text\":\"" + i + "\"}")),
              "tool_calls",
              ChatPort.Completion.withoutUsage("")));
    }

    ToolLoop loop = new ToolLoop(chat, new FakeRegistry(), 2, 5);
    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("一直要工具")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            ToolLoop.Listener.noop());

    assertThat(result.truncated()).isTrue();
    assertThat(result.rounds()).isEqualTo(2);
    assertThat(result.text()).contains("工具次数到了上限");
    assertThat(chat.calls).hasSize(2);
  }

  @Test
  void stopBeforeFirstRoundReturnsStoppedWithoutCallingTheModel() {
    FakeChat chat = new FakeChat();
    ToolLoop loop = new ToolLoop(chat, new FakeRegistry());

    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("不用回答了")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            ToolLoop.Listener.noop(),
            () -> true);

    // ★ 停止不是失败：给一句固定话，且一次模型调用都不该发生
    assertThat(result.text()).isEqualTo("已停止。");
    assertThat(result.steps()).isEmpty();
    assertThat(chat.calls).isEmpty();
  }

  @Test
  void stopBetweenCallsRecordsTheRestAsCancelledInsteadOfLeavingThemHanging() {
    FakeChat chat = new FakeChat();
    chat.replies.add(
        new LoopReply(
            "",
            List.of(
                new ToolCall("call-a", "echo", "{\"text\":\"一\"}"),
                new ToolCall("call-b", "echo", "{\"text\":\"二\"}")),
            "tool_calls",
            ChatPort.Completion.withoutUsage("")));

    java.util.concurrent.atomic.AtomicBoolean stopped =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    ToolLoop loop = new ToolLoop(chat, new FakeRegistry());
    ToolLoop.Listener listener =
        new ToolLoop.Listener() {
          @Override
          public void onCall(String callId, String toolName, String args, int seq) {}

          @Override
          public void onResult(ToolLoop.Step step) {
            // 第一个工具一返回就按停止：第二个工具不该再执行
            stopped.set(true);
          }
        };

    ToolLoop.Result result =
        loop.run(
            MODEL,
            List.of(ChatMessage.user("两个都要")),
            List.of(ECHO),
            SCOPE,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            listener,
            stopped::get);

    // ★ 每个 tool_call 都必须有结果（否则前端那一格永远转圈）
    assertThat(result.steps()).hasSize(2);
    assertThat(result.steps().get(0).status()).isEqualTo("SUCCEEDED");
    assertThat(result.steps().get(1).status()).isEqualTo("CANCELLED");
    assertThat(result.text()).isEqualTo("已停止。");
    assertThat(chat.calls).hasSize(1);
  }

  @Test
  void stopWhileSlowToolRunsCancelsTheInvocation() throws Exception {
    FakeChat chat = new FakeChat();
    chat.replies.add(
        new LoopReply(
            "",
            List.of(new ToolCall("call-slow", "slow", "{\"seconds\": 5}")),
            "tool_calls",
            ChatPort.Completion.withoutUsage("")));

    SlowToolExecutor slow = new SlowToolExecutor();
    ToolRegistry registry =
        new ToolRegistry() {
          @Override
          public List<ToolSpec> visibleTools(UUID modelId, ScopeFilter scope) {
            return List.of(slow.spec());
          }

          @Override
          public ToolExecutor resolve(String name, ScopeFilter scope) {
            return slow.name().equals(name) ? slow : null;
          }
        };

    java.util.concurrent.atomic.AtomicBoolean stopped =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    Thread stopper =
        new Thread(
            () -> {
              try {
                Thread.sleep(400);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              stopped.set(true);
            });
    stopper.setDaemon(true);
    stopper.start();

    long startedAt = System.currentTimeMillis();
    ToolLoop.Result result =
        new ToolLoop(chat, registry)
            .run(
                MODEL,
                List.of(ChatMessage.user("睡一会儿")),
                List.of(slow.spec()),
                SCOPE,
                USER,
                ClassificationLevel.PUBLIC,
                null,
                List.of(),
                Duration.ofSeconds(10),
                ToolLoop.Listener.noop(),
                stopped::get);
    long elapsedMs = System.currentTimeMillis() - startedAt;
    stopper.join();

    // ★ "停止"必须真的打断正在跑的工具：结果 CANCELLED，且 5 秒的 sleep 被提前收掉
    assertThat(result.steps()).hasSize(1);
    assertThat(result.steps().get(0).status()).isEqualTo("CANCELLED");
    assertThat(result.text()).isEqualTo("已停止。");
    assertThat(elapsedMs).isLessThan(3_000L);
  }

  /** 按顺序吐出预设回复的假模型。 */
  private static final class FakeChat implements ChatPort {
    private final Deque<LoopReply> replies = new ArrayDeque<>();
    private final List<List<ChatMessage>> seen = new ArrayList<>();
    private final List<List<ToolSpec>> toolsSeen = new ArrayList<>();
    private final List<UUID> calls = new ArrayList<>();

    @Override
    public Optional<UUID> pickChatModel() {
      return Optional.of(MODEL);
    }

    @Override
    public String complete(UUID modelId, String prompt, Duration timeout) {
      throw new UnsupportedOperationException("ToolLoop 不应走单轮补全");
    }

    @Override
    public <T> T completeAs(UUID modelId, String prompt, Class<T> type, Duration timeout) {
      throw new UnsupportedOperationException("ToolLoop 不应走结构化输出");
    }

    @Override
    public LoopReply complete(
        UUID modelId, List<ChatMessage> messages, List<ToolSpec> tools, Duration timeout) {
      calls.add(modelId);
      seen.add(List.copyOf(messages));
      toolsSeen.add(List.copyOf(tools));
      return replies.removeFirst();
    }
  }

  /** 只有 echo 的注册表。 */
  private static final class FakeRegistry implements ToolRegistry {

    private final EchoToolExecutor echo = new EchoToolExecutor();

    @Override
    public List<ToolSpec> visibleTools(UUID modelId, ScopeFilter scope) {
      return List.of(echo.spec());
    }

    @Override
    public ToolExecutor resolve(String name, ScopeFilter scope) {
      return echo.name().equals(name) ? echo : null;
    }
  }

  /** 记录回调顺序的监听器。 */
  private static final class RecordingListener implements ToolLoop.Listener {

    private final List<String> events = new ArrayList<>();

    @Override
    public void onCall(String callId, String toolName, String args, int seq) {
      events.add("call:" + callId);
    }

    @Override
    public void onResult(ToolLoop.Step step) {
      events.add("result:" + step.callId());
    }
  }
}
