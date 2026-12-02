package cn.lincoln.aiplatform.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.LoopReply;
import cn.lincoln.aiplatform.platform.model.ToolCall;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * `0.10.x` 半步 1 · S2 的消息与端口契约。
 *
 * <h3>为什么这些断言必须存在</h3>
 *
 * <p>工具链路最容易出的错不是"算错了"，而是<strong>形状错了却看不出来</strong>：tool 消息少了 {@code
 * toolCallId}，模型会把结果当普通文本读；{@code tool_calls} 挂在 user 上，上游直接 400 或静默忽略。
 * 这两种错在界面上都表现成"回答不对"，很难反推到消息形状 —— 所以在类型入口处就拒绝。
 */
class ToolMessageContractTest {

  @Test
  void oldTwoArgShapeStillWorks() {
    ChatMessage message = new ChatMessage(ChatMessage.Role.USER, "你好");

    assertThat(message.wireRole()).isEqualTo("user");
    assertThat(message.toolCalls()).isNull();
    assertThat(message.toolCallId()).isNull();
    assertThat(message.hasToolCalls()).isFalse();
  }

  @Test
  void assistantToolCallsCarryCallsWithoutContent() {
    ToolCall call = new ToolCall("call_1", "calc", "{\"expr\":\"17*23\"}");

    ChatMessage message = ChatMessage.assistantToolCalls(List.of(call), "");

    assertThat(message.wireRole()).isEqualTo("assistant");
    assertThat(message.content()).isEmpty();
    assertThat(message.hasToolCalls()).isTrue();
    assertThat(message.toolCalls()).containsExactly(call);
    assertThat(message.toolCallId()).isNull();
  }

  @Test
  void toolResultCarriesTheCallIdAndTheToolRole() {
    ChatMessage message = ChatMessage.toolResult("call_1", "391");

    assertThat(message.wireRole()).isEqualTo("tool");
    assertThat(message.toolCallId()).isEqualTo("call_1");
    assertThat(message.toolCalls()).isNull();
  }

  /** ★ 少了 pairing id，模型只能把结果当普通文本 —— 这条错误必须在构造时炸，不能等上游忽略它再查。 */
  @Test
  void toolRoleCannotAppearWithoutCallId() {
    assertThatThrownBy(() -> ChatMessage.toolResult(null, "391"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("toolCallId");
    assertThatThrownBy(() -> new ChatMessage(ChatMessage.Role.TOOL, "391", null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("toolCallId");
  }

  @Test
  void onlyAssistantCanCarryToolCalls() {
    ToolCall call = new ToolCall("call_1", "calc", "{}");

    assertThatThrownBy(() -> new ChatMessage(ChatMessage.Role.USER, "x", List.of(call), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ASSISTANT");
  }

  /** 纯工具调用那一轮上游给的是空串：null 会让请求体出现 {@code "content":null}，协议里没有这个形状。 */
  @Test
  void contentMustNotBeNull() {
    assertThatThrownBy(() -> new ChatMessage(ChatMessage.Role.ASSISTANT, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("content");
  }

  @Test
  void loopReplyNeverExposesNullCollections() {
    LoopReply reply = new LoopReply(null, null, null, ChatPort.Completion.withoutUsage(""));

    assertThat(reply.text()).isEmpty();
    assertThat(reply.toolCalls()).isEmpty();
    assertThat(reply.hasToolCalls()).isFalse();
  }

  @Test
  void loopReplyFromPlainCompletionHasNoToolCalls() {
    LoopReply reply = LoopReply.text(new ChatPort.Completion("答案", 10, 3));

    assertThat(reply.text()).isEqualTo("答案");
    assertThat(reply.hasToolCalls()).isFalse();
    assertThat(reply.usage().completionTokens()).isEqualTo(3);
  }
}
