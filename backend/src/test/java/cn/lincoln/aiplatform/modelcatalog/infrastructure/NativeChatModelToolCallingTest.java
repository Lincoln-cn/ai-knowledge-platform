package cn.lincoln.aiplatform.modelcatalog.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import cn.lincoln.aiplatform.modelcatalog.domain.AuthStyle;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * {@code 0.10.x} 半步 1 · S3：{@link NativeSpringAiChatModel} 对 {@code tool_calls} 与 {@code
 * finish_reason} 的读法。
 *
 * <p>★ 这里断言的是<strong>从"真正上网的字节"到"ChatResponse 里的对象"</strong>这一段：桩服务按题面返回 tool_calls /
 * content_filter，模型类必须把它们读成 {@code AssistantMessage.ToolCall} 与 {@code
 * ChatGenerationMetadata#finishReason}，而不是当成"上游没有返回正文"扔出去。
 *
 * <p>★ 这三条都<strong>能红</strong>：把 {@code call()} 里"空正文就抛"的判断恢复原样，第 1/2 条立刻红； 把 {@code readNext()} 里的
 * tool_calls 分支删掉，第 3 条红。
 */
class NativeChatModelToolCallingTest {

  private HttpServer server;
  private String baseUrl;
  private final AtomicReference<String> lastBody = new AtomicReference<>();

  @BeforeEach
  void startStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          lastBody.set(body);
          boolean streaming = body.contains("\"stream\":true");
          String question = body.contains("\"content\":\"filter\"") ? "filter" : "tool";
          String payload = streaming ? streamingBodyFor(question) : nonStreamingBodyFor(question);
          byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
          if (streaming) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          } else {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
          }
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
  }

  @AfterEach
  void stopStub() {
    server.stop(0);
  }

  @Test
  void toolCallsComeBackAsAssistantToolCalls() {
    ChatResponse response = model().call(new Prompt(List.of(new UserMessage("tool"))));

    assertThat(response.getResults()).hasSize(1);
    var generation = response.getResults().get(0);
    assertThat(generation.getOutput().getText()).as("纯工具调用这一轮没有正文").isEmpty();
    assertThat(generation.getOutput().getToolCalls())
        .as("模型发起的工具调用必须读出来，而不是当成空响应")
        .hasSize(1)
        .first()
        .satisfies(
            call -> {
              assertThat(call.id()).isEqualTo("call_1");
              assertThat(call.name()).isEqualTo("echo");
              assertThat(call.arguments()).isEqualTo("{\"text\":\"hi\"}");
            });
    assertThat(generation.getMetadata().getFinishReason()).isEqualTo("tool_calls");
  }

  @Test
  void contentFilterWithoutTextIsNotAnUpstreamError() {
    ChatResponse[] response = new ChatResponse[1];
    assertThatCode(() -> response[0] = model().call(new Prompt(List.of(new UserMessage("filter")))))
        .as("被内容过滤拦下是上游的结论，不是连接失败")
        .doesNotThrowAnyException();

    assertThat(response[0].getResults().get(0).getOutput().getText()).isEmpty();
    assertThat(response[0].getResults().get(0).getMetadata().getFinishReason())
        .isEqualTo("content_filter");
  }

  @Test
  void streamingToolCallsAreEmitted() {
    List<ToolCall> seen = new ArrayList<>();
    model().stream(new Prompt(List.of(new UserMessage("tool"))))
        .toStream()
        .forEach(
            response ->
                response.getResults().stream()
                    .flatMap(generation -> generation.getOutput().getToolCalls().stream())
                    .forEach(seen::add));

    assertThat(seen)
        .as("流式增量里的 tool_calls 必须逐帧交出去（否则工具调用在流式路径上丢失）")
        .hasSize(1)
        .first()
        .satisfies(
            call -> {
              assertThat(call.id()).isEqualTo("call_1");
              assertThat(call.name()).isEqualTo("echo");
            });
  }

  /** 反向判据：不带工具时，请求体<b>只有</b>旧有的四个键 —— 不许多出 tools/tool_choice。 */
  @Test
  void payloadWithoutToolsKeepsExactlyTheOldKeys() {
    model().call(new Prompt(List.of(new UserMessage("tool"))));

    String body = lastBody.get();
    assertThat(body)
        .contains("\"model\"")
        .contains("\"messages\"")
        .contains("\"stream\":false")
        .doesNotContain("\"tools\"")
        .doesNotContain("\"tool_choice\"");
  }

  private NativeSpringAiChatModel model() {
    return new NativeSpringAiChatModel(
        baseUrl, baseUrl, "test-key", "m1", AuthStyle.BEARER, Duration.ofSeconds(5));
  }

  private static String nonStreamingBodyFor(String question) {
    if ("filter".equals(question)) {
      return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null},"
          + "\"finish_reason\":\"content_filter\"}]}";
    }
    return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,"
        + "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
        + "\"function\":{\"name\":\"echo\",\"arguments\":\"{\\\"text\\\":\\\"hi\\\"}\"}}]},"
        + "\"finish_reason\":\"tool_calls\"}]}";
  }

  private static String streamingBodyFor(String question) {
    if ("filter".equals(question)) {
      return "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"content_filter\"}]}\n\n"
          + "data: [DONE]\n\n";
    }
    return "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{"
        + "\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
        + "\"function\":{\"name\":\"echo\",\"arguments\":\"{\\\"text\\\":\\\"hi\\\"}\"}}]}}]}\n\n"
        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
        + "data: [DONE]\n\n";
  }
}
