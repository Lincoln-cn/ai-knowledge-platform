package cn.lincoln.aiplatform.modelcatalog.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.modelcatalog.domain.AuthStyle;
import cn.lincoln.aiplatform.platform.infrastructure.NoopToolProvider;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 工具调用在请求体里的"有"与"没有"。{@code ROADMAP §11.45.4}（0.8.3）起第一条断言是 <strong>发出去的请求体里不存在 {@code tools}
 * 键</strong>；0.10.0（S3）起它有了另一半： <strong>声明了工具时必须发出去</strong>。
 *
 * <p>★ 这条测试存在的理由，是"没有工具调用"这句话在加接口之前<strong>无法被证伪</strong> ——
 * 它只是在陈述"没人写过那行代码"，而没人写过的事随时可能被别人顺手写出来。所以判据不是 "我们没做工具调用"，而是<strong>"没声明工具时，发出去的请求体里不存在 {@code
 * tools} 键"</strong>：
 *
 * <ul>
 *   <li>它读的是<strong>真正上网的那一字节</strong>（桩服务收到的请求体），不是我们以为发了什么；
 *   <li>它<strong>能红</strong>：任何一处无声明地往 payload 里加 {@code payload.put("tools", …)}， 这两条立刻失败。
 * </ul>
 *
 * <p>★ 0.10.0 的改写方式：两条 {@code doesNotContain} 原样保留（它们钉的是"没声明的路径"）， 另加两条 {@code
 * contains}（声明之后必须出现）。只断"没有 tools"而不去断"应该有工具"是刻意的 —— 前者能过而工具发不出去，正是 S3 之前的状态。
 */
class NoToolCallingTest {

  private HttpServer server;
  private String baseUrl;
  private final AtomicReference<String> requestBody = new AtomicReference<>();

  @BeforeEach
  void startStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          requestBody.set(body);
          // 同一路径两种形态：流式请求返回 SSE，其余返回一次性 JSON。
          if (body.contains("\"stream\":true")) {
            String sse =
                "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\n" + "data: [DONE]\n\n";
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          } else {
            byte[] bytes =
                "{\"choices\":[{\"message\":{\"content\":\"答案\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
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
  void nonStreamingRequestCarriesNoTools() {
    UpstreamGateway gateway = new UpstreamGateway(baseUrl, "default-key");

    gateway.chatCompletion(
        "m1",
        baseUrl,
        null,
        List.of(Map.of("role", "user", "content", "你好")),
        Duration.ofSeconds(5),
        AuthStyle.BEARER);

    String body = requestBody.get();
    assertThat(body).as("非流式对话请求体").contains("\"model\"").contains("\"messages\"");
    // ★ 判据本身：两个键都不出现。tools 与 tool_choice 是协议里仅有的两个"声明工具"的入口。
    assertThat(body).doesNotContain("\"tools\"").doesNotContain("\"tool_choice\"");
  }

  @Test
  void streamingRequestCarriesNoTools() {
    UpstreamGateway gateway = new UpstreamGateway(baseUrl, "default-key");

    gateway.streamChatCompletion(
        "m1",
        baseUrl,
        null,
        List.of(Map.of("role", "user", "content", "你好")),
        Duration.ofSeconds(5),
        delta -> {},
        AuthStyle.BEARER);

    String body = requestBody.get();
    assertThat(body)
        .as("流式对话请求体")
        .contains("\"model\"")
        .contains("\"messages\"")
        .contains("\"stream\":true");
    assertThat(body).doesNotContain("\"tools\"").doesNotContain("\"tool_choice\"");
  }

  /**
   * 端口今天唯一允许的实现是"空表"。
   *
   * <p>★ 这条不是为了覆盖 {@link NoopToolProvider} 的两行代码，而是为了钉住
   * <strong>"没有工具"是一种被写下来的决定</strong>，而不是"恰好没有实现"。
   */
  @Test
  void theOnlyProviderTodayOffersNothing() {
    assertThat(new NoopToolProvider().toolsFor(UUID.randomUUID())).isEmpty();
  }

  /** 0.10.0（S3）：声明了工具时，非流式请求体里必须同时有 {@code tools} 与 {@code tool_choice}。 */
  @Test
  void nonStreamingRequestCarriesToolsWhenDeclared() {
    nativeModel().call(promptWithEchoTool());

    String body = requestBody.get();
    assertThat(body)
        .as("带工具的请求体")
        .contains("\"tools\"")
        .contains("\"tool_choice\":\"auto\"")
        .contains("\"name\":\"echo\"");
  }

  /** 0.10.0（S3）：流式路径同样要带工具声明 —— 两条路径共用一个 {@code payload}，但只测一条会漏。 */
  @Test
  void streamingRequestCarriesToolsWhenDeclared() {
    nativeModel().stream(promptWithEchoTool()).blockLast();

    String body = requestBody.get();
    assertThat(body)
        .as("带工具的流式请求体")
        .contains("\"stream\":true")
        .contains("\"tools\"")
        .contains("\"tool_choice\":\"auto\"")
        .contains("\"name\":\"echo\"");
  }

  private NativeSpringAiChatModel nativeModel() {
    return new NativeSpringAiChatModel(
        baseUrl, baseUrl, "test-key", "m1", AuthStyle.BEARER, Duration.ofSeconds(5));
  }

  /**
   * 一个最小工具（声明 + 回显），只用来验请求体。
   *
   * <p>★ 不引 {@code @Tool} 注解体系：那会顺带验 Spring AI 的扫描与反射，与"请求体里有没有 tools" 是两个不同的判据，混在一起失败时说不清是谁坏了。
   */
  private static Prompt promptWithEchoTool() {
    ToolCallback echo =
        new ToolCallback() {
          @Override
          public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder()
                .name("echo")
                .description("回显参数")
                .inputSchema(
                    "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
                .build();
          }

          @Override
          public String call(String toolInput) {
            return toolInput;
          }
        };
    return new Prompt(
        List.of(new org.springframework.ai.chat.messages.UserMessage("你好")),
        org.springframework.ai.model.tool.DefaultToolCallingChatOptions.builder()
            .toolCallbacks(List.of(echo))
            .build());
  }
}
