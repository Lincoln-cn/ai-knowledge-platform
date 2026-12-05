package cn.lincoln.aiplatform.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.conversation.application.AssistantToolPort;
import cn.lincoln.aiplatform.support.PostgresImage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 0.13.2 · A1：提示词侧工具绑定 + 应用并集。
 *
 * <p>五条判据：① 角色提示词能选工具/选包，落库展开成单个工具名；② 应用选用该提示词后，运行期 {@link AssistantToolPort#boundCodes} 是「应用直接绑定 ∪
 * 提示词绑定」；③ 改提示词即时影响应用（不必重存应用）； ④ 提问模板不能挂工具；⑤ 不存在的工具/包是 400，不静默丢。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class PromptToolBindingHttpTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private static final UUID MODEL = UUID.fromString("00000000-0000-4000-8000-0000000000e6");

  @LocalServerPort int port;

  @Autowired AssistantToolPort assistantToolPort;

  private final HttpClient http = HttpClient.newHttpClient();

  @Test
  void promptToolsJoinTheApplicationToolSet() throws Exception {
    String token = login();
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String typeId = createType(token, suffix);

    // ① 角色提示词工具落库：toolCodes 原样回显。
    String promptId = createRolePrompt(token, suffix, typeId, "[\"python\"]", "[]");
    HttpResponse<String> promptView = send(token, "GET", "/api/v1/prompt-configs?kind=ROLE", null);
    assertThat(promptView.statusCode()).isEqualTo(200);
    assertThat(promptView.body()).contains("\"toolCodes\":[\"python\"]");

    // ② 应用直接绑 echo + 选用上面的提示词 ⇒ 运行期并集。
    String appId = createApp(token, suffix, promptId);
    HttpResponse<String> bind =
        send(
            token,
            "PUT",
            "/api/v1/assistants/" + appId + "/tools",
            "{\"codes\":[\"echo\"],\"bundleIds\":[]}");
    assertThat(bind.statusCode()).as("绑定直接工具：%s", bind.body()).isEqualTo(200);

    HttpResponse<String> tools = send(token, "GET", "/api/v1/assistants/" + appId + "/tools", null);
    assertThat(tools.statusCode()).isEqualTo(200);
    assertThat(tools.body())
        .as("direct 绑定仍是独立的可勾选层")
        .contains("\"bound\":[\"echo\"]")
        .contains("\"boundBundleIds\":[]")
        .contains("\"code\":\"python\"")
        .contains("\"promptId\":\"" + promptId + "\"");
    assertThat(assistantToolPort.boundCodes(UUID.fromString(appId)))
        .as("★ 运行期必须是并集，不能是提示词覆盖应用")
        .containsExactlyInAnyOrder("echo", "python");

    // ③ 改提示词即时生效：不需要重存应用。
    updateRolePrompt(token, suffix, typeId, promptId, "[]", "[]");
    HttpResponse<String> afterClear =
        send(token, "GET", "/api/v1/assistants/" + appId + "/tools", null);
    assertThat(afterClear.body()).contains("\"promptTools\":[]");
    assertThat(assistantToolPort.boundCodes(UUID.fromString(appId)))
        .as("提示词撤掉工具后，应用只剩自己绑的那件")
        .containsExactly("echo");

    // ① 的包维度：只选包、不列工具，落库仍展开成工具名，包 id 用于回显。
    String bundleId = createBundle(token, suffix);
    updateRolePrompt(token, suffix, typeId, promptId, "[]", "[\"" + bundleId + "\"]");
    HttpResponse<String> bundled = send(token, "GET", "/api/v1/prompt-configs?kind=ROLE", null);
    assertThat(bundled.body())
        .contains("\"toolCodes\":[\"graph_neighbors\"]")
        .contains("\"bundleIds\":[\"" + bundleId + "\"]");
    HttpResponse<String> bundles = send(token, "GET", "/api/v1/tool-registry/bundles", null);
    assertThat(bundles.statusCode()).isEqualTo(200);
    assertThat(bundles.body()).contains("\"promptRefCount\":1");

    // ④ 提问模板不能挂工具。
    HttpResponse<String> question =
        send(
            token,
            "POST",
            "/api/v1/prompt-configs",
            """
            {"kind":"QUESTION","roleName":"提问模板-%s","callWord":"演示问题","typeId":"%s",
             "description":"不该带工具","icon":"📝","toolCodes":["echo"],"bundleIds":[]}
            """
                .formatted(suffix, typeId));
    assertThat(question.statusCode()).as("提问模板挂工具必须被拒：%s", question.body()).isEqualTo(400);
    assertThat(question.body()).contains("提问模板不能绑定工具");

    // ⑤ 不存在的工具/包：400，不静默丢。
    HttpResponse<String> unknownTool =
        send(
            token,
            "PUT",
            "/api/v1/prompt-configs/" + promptId,
            """
            {"roleName":"提示词-%s","callWord":"你是工具联调助手","toolCodes":["not-a-tool"],"bundleIds":[]}
            """
                .formatted(suffix));
    assertThat(unknownTool.statusCode()).isEqualTo(400);
    assertThat(unknownTool.body()).contains("不存在或已停用");

    HttpResponse<String> unknownBundle =
        send(
            token,
            "PUT",
            "/api/v1/prompt-configs/" + promptId,
            """
            {"roleName":"提示词-%s","callWord":"你是工具联调助手","toolCodes":[],"bundleIds":["%s"]}
            """
                .formatted(suffix, UUID.randomUUID()));
    assertThat(unknownBundle.statusCode()).isEqualTo(400);
    assertThat(unknownBundle.body()).contains("工具包不存在");
  }

  // ────────────────────────── 辅助 ──────────────────────────

  private String createType(String token, String suffix) throws Exception {
    HttpResponse<String> response =
        send(
            token,
            "POST",
            "/api/v1/prompt-types",
            "{\"typeName\":\"工具联调类-" + suffix + "\",\"icon\":\"🔧\"}");
    assertThat(response.statusCode()).as("建类别：%s", response.body()).isEqualTo(201);
    return stringField(response.body(), "id");
  }

  private String createRolePrompt(
      String token, String suffix, String typeId, String toolCodes, String bundleIds)
      throws Exception {
    HttpResponse<String> response =
        send(
            token,
            "POST",
            "/api/v1/prompt-configs",
            """
            {"kind":"ROLE","roleName":"提示词-%s","callWord":"你是工具联调助手","typeId":"%s",
             "description":"验证提示词工具并集","icon":"🔧","toolCodes":%s,"bundleIds":%s}
            """
                .formatted(suffix, typeId, toolCodes, bundleIds));
    assertThat(response.statusCode()).as("建角色提示词：%s", response.body()).isEqualTo(201);
    return stringField(response.body(), "id");
  }

  private void updateRolePrompt(
      String token,
      String suffix,
      String typeId,
      String promptId,
      String toolCodes,
      String bundleIds)
      throws Exception {
    HttpResponse<String> response =
        send(
            token,
            "PUT",
            "/api/v1/prompt-configs/" + promptId,
            """
            {"roleName":"提示词-%s","callWord":"你是工具联调助手","typeId":"%s",
             "toolCodes":%s,"bundleIds":%s}
            """
                .formatted(suffix, typeId, toolCodes, bundleIds));
    assertThat(response.statusCode()).as("改提示词工具：%s", response.body()).isEqualTo(200);
  }

  private String createApp(String token, String suffix, String promptId) throws Exception {
    HttpResponse<String> response =
        send(
            token,
            "POST",
            "/api/v1/assistants",
            """
            {"name":"提示词并集-%s","icon":"🔧","description":"验证提示词工具并集","type":"SIMPLE",
             "modelId":"%s","rolePrompt":"你是工具联调助手","promptIds":["%s"]}
            """
                .formatted(suffix, MODEL, promptId));
    assertThat(response.statusCode()).as("建应用：%s", response.body()).isEqualTo(200);
    return stringField(response.body(), "id");
  }

  private String createBundle(String token, String suffix) throws Exception {
    HttpResponse<String> response =
        send(
            token,
            "POST",
            "/api/v1/tool-registry/bundles",
            """
            {"code":"prompt-bundle-%s","name":"提示词包","description":"","toolCodes":["graph_neighbors"]}
            """
                .formatted(suffix));
    assertThat(response.statusCode()).as("建工具包：%s", response.body()).isEqualTo(200);
    return stringField(response.body(), "id");
  }

  private String login() throws Exception {
    HttpResponse<String> response =
        send(null, "POST", "/api/v1/auth/login", "{\"username\":\"admin\",\"password\":\"admin\"}");
    assertThat(response.statusCode()).as("admin 必须能登录").isEqualTo(200);
    return stringField(response.body(), "accessToken");
  }

  private HttpResponse<String> send(String token, String method, String path, String body)
      throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(60));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    if (body != null) {
      builder.header("Content-Type", "application/json");
      builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    } else {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    }
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static String stringField(String json, String field) {
    int keyAt = json.indexOf("\"" + field + "\"");
    if (keyAt < 0) {
      return null;
    }
    int start = json.indexOf('"', json.indexOf(':', keyAt) + 1) + 1;
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }
}
