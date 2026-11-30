package cn.lincoln.aiplatform.conversation.web;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.support.PostgresImage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 记忆计数与列表的形态一致性读数。
 *
 * <p>这是一道**回归闸门**，不是新功能：2026-12-01 之前 {@code /memories/counts} 返回枚举名（{@code USER}）， 而 {@code GET
 * /memories} 返回短码（{@code user}），前端按 {@code level === 'user'} 匹配 ⇒ 分层卡片全 0 条、 清单却有数据。两个接口各自都是"合法
 * JSON"，所以只有把两边放在一起比才看得出来。
 *
 * <p>判据（每条都能红）：
 *
 * <ol>
 *   <li>四层都出现，且全是小写短码 —— 改回枚举名这一条就红；
 *   <li>新增一条 user 层记忆后，{@code /counts} 的 user 值 +1 —— 计数没算上新增就红；
 *   <li>该条在 {@code GET /memories?level=user} 里可查到，且 level 与统计同形 —— 两边不同形就红；
 *   <li>按层的条数与 {@code /counts} 的值一致 —— 任意一边另有过滤条件就红。
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class MemoryHttpTest {

  private static final String CONTENT = "计数与列表必须同形（回归闸门造的数）";

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  @LocalServerPort int port;

  @Test
  void countsUseTheSameLevelCodesAsTheList() throws Exception {
    String token = login();

    Map<String, Long> before = countsByLevel(token);
    assertThat(before.keySet())
        .as("四层都要出现，且必须是小写短码（枚举名 USER 会让前端匹配落空）")
        .containsExactlyInAnyOrder("user", "conversation", "persona", "cross_session");

    long base = before.getOrDefault("user", 0L);

    HttpResponse<String> created =
        send(
            token,
            "POST",
            "/api/v1/memories",
            "{\"level\":\"user\",\"kind\":\"fact\",\"content\":\""
                + CONTENT
                + "\",\"importance\":4}");
    assertThat(created.statusCode()).as("新增记忆应 200，实际：%s", created.body()).isEqualTo(200);

    Map<String, Long> after = countsByLevel(token);
    assertThat(after.get("user")).as("新增一条 user 层记忆后计数必须 +1").isEqualTo(base + 1);

    HttpResponse<String> list = send(token, "GET", "/api/v1/memories?level=user&limit=100", null);
    assertThat(list.statusCode()).as("按层列记忆应 200，实际：%s", list.body()).isEqualTo(200);
    JsonNode items = json.readTree(list.body()).path("data");
    String createdId = null;
    for (JsonNode item : items) {
      assertThat(item.path("level").asText()).as("列表里的 level 必须与统计同形：%s", item).isEqualTo("user");
      if (CONTENT.equals(item.path("content").asText())) {
        createdId = item.path("id").asText();
      }
    }
    assertThat(items.size()).as("user 层的条数必须与 /counts 的 user 值一致").isEqualTo((int) (base + 1));
    assertThat(createdId).as("刚写入的那条必须能在列表里找到").isNotNull();

    HttpResponse<String> deleted = send(token, "DELETE", "/api/v1/memories/" + createdId, null);
    assertThat(deleted.statusCode()).as("清理应成功（200/204），实际：%s", deleted.body()).isIn(200, 204);
  }

  private Map<String, Long> countsByLevel(String token) throws Exception {
    HttpResponse<String> response = send(token, "GET", "/api/v1/memories/counts", null);
    assertThat(response.statusCode()).as("计数接口应 200，实际：%s", response.body()).isEqualTo(200);
    Map<String, Long> out = new LinkedHashMap<>();
    for (JsonNode row : json.readTree(response.body()).path("data")) {
      out.put(row.path("level").asText(), row.path("count").asLong());
    }
    return out;
  }

  private HttpResponse<String> send(String token, String method, String path, String body)
      throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    builder.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (body != null) {
      builder.header("Content-Type", "application/json");
    }
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private String login() throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"username\":\"admin\",\"password\":\"admin\"}", StandardCharsets.UTF_8))
            .build();
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).as("admin 必须能登录").isEqualTo(200);
    String body = response.body();
    int keyAt = body.indexOf("\"accessToken\"");
    int start = body.indexOf('"', body.indexOf(':', keyAt) + 1) + 1;
    return body.substring(start, body.indexOf('"', start));
  }
}
