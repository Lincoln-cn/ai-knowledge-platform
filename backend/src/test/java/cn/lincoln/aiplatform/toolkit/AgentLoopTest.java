package cn.lincoln.aiplatform.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.LoopReply;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.infrastructure.EchoToolExecutor;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 智能体循环的规则（{@code 0.11.0} · A4）。
 *
 * <p>★ 判据只有两条，但都是"错了会静默劣化"的那两条：
 *
 * <ul>
 *   <li>计划必须真的进到执行提示词里（否则「先规划再执行」只是名字）；
 *   <li>计划失败不能拦路 —— 模型没按格式写步骤时，任务仍要跑完，退化成"直接回答"而不是 500。
 * </ul>
 */
class AgentLoopTest {

  private static final UUID MODEL = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final ToolSpec ECHO = new EchoToolExecutor().spec();

  @Test
  void planIsParsedAndInjectedBeforeExecution() {
    FakeChat chat = new FakeChat();
    chat.textReplies.add("1. 调用 echo 工具\n2. 读回显\n3. 汇总");
    chat.textReplies.add("结果：你好");

    AgentLoop loop = new AgentLoop(chat, new ToolLoop(chat, new FakeRegistry()));
    AgentLoop.Result result =
        loop.run(
            MODEL,
            "把'你好'回显一下",
            List.of(),
            List.of(ECHO),
            null,
            USER,
            ClassificationLevel.PUBLIC,
            null,
            List.<UUID>of(),
            Duration.ofSeconds(5),
            null,
            8,
            ToolLoop.Listener.noop(),
            () -> false);

    assertThat(result.plan()).isEqualTo("1. 调用 echo 工具\n2. 读回显\n3. 汇总");
    assertThat(result.loop().text()).isEqualTo("结果：你好");
    // ★ 执行那次请求的第一条消息必须是执行提示词，且里面带着计划原文
    List<ChatMessage> execution = chat.seen.get(1);
    assertThat(execution.get(0).role()).isEqualTo(ChatMessage.Role.USER);
    assertThat(execution.get(0).content()).contains("拆出的步骤").contains("1. 调用 echo 工具");
    // ★ 目标原话必须作为最后一条 user 消息带上（计划模型和它的输出都不是目标）
    assertThat(execution.get(execution.size() - 1).content()).isEqualTo("把'你好'回显一下");
  }

  @Test
  void emptyPlanStillRunsTheTaskInsteadOfFailing() {
    FakeChat chat = new FakeChat();
    chat.textReplies.add(""); // 计划没写出来
    chat.textReplies.add("直接回答。");

    AgentLoop.Result result =
        new AgentLoop(chat, new ToolLoop(chat, new FakeRegistry()))
            .run(
                MODEL,
                "随便聊聊",
                List.of(),
                List.of(ECHO),
                null,
                USER,
                ClassificationLevel.PUBLIC,
                null,
                List.<UUID>of(),
                Duration.ofSeconds(5),
                null,
                8,
                ToolLoop.Listener.noop(),
                () -> false);

    assertThat(result.plan()).isEmpty();
    assertThat(result.loop().text()).isEqualTo("直接回答。");
    assertThat(chat.seen.get(1).get(0).content()).contains("（空）");
  }

  @Test
  void bulletAndParenthesizedPlansAreRecognized() {
    FakeChat chat = new FakeChat();
    chat.textReplies.add("- 第一步\n（2）第二步\n* 第三步");
    chat.textReplies.add("完成。");

    AgentLoop.Result result =
        new AgentLoop(chat, new ToolLoop(chat, new FakeRegistry()))
            .run(
                MODEL,
                "三步走",
                List.of(),
                List.of(ECHO),
                null,
                USER,
                ClassificationLevel.PUBLIC,
                null,
                List.<UUID>of(),
                Duration.ofSeconds(5),
                null,
                8,
                ToolLoop.Listener.noop(),
                () -> false);

    assertThat(result.plan()).contains("第一步").contains("第二步").contains("第三步");
    assertThat(result.loop().text()).isEqualTo("完成。");
  }

  @Test
  void totalTimeoutStopsTheTaskAndSaysWhy() {
    FakeChat chat = new FakeChat();
    chat.delayMillis = 80;
    chat.textReplies.add("1. 慢慢做");
    chat.textReplies.add("本不该走到这里");

    AgentLoop.Result result =
        new AgentLoop(chat, new ToolLoop(chat, new FakeRegistry()))
            .run(
                MODEL,
                "慢任务",
                List.of(),
                List.of(ECHO),
                null,
                USER,
                ClassificationLevel.PUBLIC,
                null,
                List.<UUID>of(),
                Duration.ofSeconds(5),
                Duration.ofMillis(40),
                8,
                ToolLoop.Listener.noop(),
                () -> false);

    assertThat(result.loop().text()).contains("任务已超过总时长").contains("1 秒");
    assertThat(result.loop().steps()).isEmpty();
  }

  /** 按顺序吐出预设回复的假模型。 */
  private static final class FakeChat implements ChatPort {
    private final Deque<String> textReplies = new ArrayDeque<>();
    private final List<List<ChatMessage>> seen = new ArrayList<>();
    private long delayMillis;

    @Override
    public Optional<UUID> pickChatModel() {
      return Optional.of(MODEL);
    }

    @Override
    public String complete(UUID modelId, String prompt, Duration timeout) {
      throw new UnsupportedOperationException("智能体循环不应走单轮补全");
    }

    @Override
    public <T> T completeAs(UUID modelId, String prompt, Class<T> type, Duration timeout) {
      throw new UnsupportedOperationException("智能体循环不应走结构化输出");
    }

    @Override
    public LoopReply complete(
        UUID modelId, List<ChatMessage> messages, List<ToolSpec> tools, Duration timeout) {
      seen.add(List.copyOf(messages));
      if (delayMillis > 0) {
        try {
          Thread.sleep(delayMillis);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
      }
      String text = textReplies.isEmpty() ? "" : textReplies.poll();
      return LoopReply.text(text, ChatPort.Completion.withoutUsage(text));
    }
  }

  /** 只认 echo 的注册表。 */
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
}
