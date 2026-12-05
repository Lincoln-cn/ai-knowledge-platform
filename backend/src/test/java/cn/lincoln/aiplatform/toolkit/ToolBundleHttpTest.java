package cn.lincoln.aiplatform.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.support.PostgresImage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 工具包（{@code 0.13.x} · 1.1）的 CRUD 读数。
 *
 * <p>★ 这里只测包本身的边界（标识唯一、工具必须存在且启用、删包级联包内项）； "应用选包后展开成单个工具名"由 {@code AssistantToolService#bind}
 * 的三参重载负责， 真栈手工验证过（选包 → 应用工具集合多出包内两件 → 删包后仍在）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class ToolBundleHttpTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  @LocalServerPort int port;

  @Autowired JdbcTemplate jdbc;

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @Test
  void bundleLifecycleAndValidation() throws Exception {
    String admin = login("admin", "admin");
    String code = "qa-bundle-" + UUID.randomUUID().toString().substring(0, 8);

    HttpResponse<String> created =
        send(
            admin,
            "POST",
            "/api/v1/tool-registry/bundles",
            "{\"code\":\""
                + code
                + "\",\"name\":\"测试包\",\"description\":\"\",\"toolCodes\":[\"echo\",\"python\"]}");
    assertThat(created.statusCode()).as("body=%s", created.body()).isEqualTo(200);
    String bundleId = stringField(created.body(), "id");
    assertThat(created.body()).contains("\"toolCodes\":[\"echo\",\"python\"]");

    // 标识唯一：同一个 code 再建一次必须是 409。
    HttpResponse<String> dup =
        send(
            admin,
            "POST",
            "/api/v1/tool-registry/bundles",
            "{\"code\":\"" + code + "\",\"name\":\"x\",\"description\":\"\",\"toolCodes\":[]}");
    assertThat(dup.statusCode()).isEqualTo(409);

    // 停用不存在的工具：400（包不允许放一件平台上没有的工具）。
    HttpResponse<String> badTool =
        send(
            admin,
            "POST",
            "/api/v1/tool-registry/bundles",
            "{\"code\":\"bad-"
                + UUID.randomUUID().toString().substring(0, 8)
                + "\",\"name\":\"x\",\"description\":\"\",\"toolCodes\":[\"not-a-tool\"]}");
    assertThat(badTool.statusCode()).isEqualTo(400);
    assertThat(badTool.body()).contains("不存在或已停用");

    // 删包：包内项级联删。
    HttpResponse<String> deleted =
        send(admin, "DELETE", "/api/v1/tool-registry/bundles/" + bundleId, null);
    assertThat(deleted.statusCode()).isEqualTo(200);
    Integer items =
        jdbc.queryForObject(
            "select count(*) from tk_tool_bundle_item where bundle_id = ?",
            Integer.class,
            UUID.fromString(bundleId));
    assertThat(items).isZero();
  }

  // ── 辅助 ──────────────────────────────────────────────────────────────

  private String login(String username, String password) throws Exception {
    HttpResponse<String> res =
        send(
            null,
            "POST",
            "/api/v1/auth/login",
            "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
    return stringField(res.body(), "accessToken");
  }

  private HttpResponse<String> send(String token, String method, String path, String body)
      throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(120))
            .header("Content-Type", "application/json");
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    HttpRequest request =
        "GET".equals(method)
            ? builder.GET().build()
            : builder
                .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body))
                .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static String stringField(String json, String name) {
    int at = json.indexOf("\"" + name + "\"");
    if (at < 0) {
      return "";
    }
    int colon = json.indexOf(':', at);
    int start = json.indexOf('"', colon) + 1;
    int end = json.indexOf('"', start);
    return json.substring(start, end);
  }
}
