package cn.lincoln.aiplatform.analytics.web;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.support.PostgresImage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 错误日志查询的真 HTTP 读数。
 *
 * <p>这是一道**回归闸门**，不是新功能：2026-12-01 之前带 {@code source} 过滤的查询必 500 —— {@code ErrorLogService}
 * 把过滤参数拼到了 {@code limit / offset} 之后，Postgres 报 {@code operator does not exist: text = integer}。
 *
 * <p>判据（每条都能红）：
 *
 * <ol>
 *   <li>带 {@code source} 过滤返回 200（参数顺序错位时是 500）；
 *   <li>换一个来源同样 200（防"只把某一支改成常量"这种假绿）；
 *   <li>不带过滤也 200（对照：过滤能力不是靠删掉 source 条件换来的）。
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class ErrorLogHttpTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private final HttpClient http = HttpClient.newHttpClient();

  @LocalServerPort int port;

  @Test
  void sourceFilterIsBoundInTheRightSlot() throws Exception {
    String token = login();

    HttpResponse<String> all = send(token, "GET", "/api/v1/ops-zone/error-logs?days=7");
    assertThat(all.statusCode()).as("不带来源过滤应 200，实际：%s", all.body()).isEqualTo(200);

    HttpResponse<String> chat =
        send(token, "GET", "/api/v1/ops-zone/error-logs?days=7&source=CHAT");
    assertThat(chat.statusCode()).as("按对话来源过滤应 200（参数错位时会 500），实际：%s", chat.body()).isEqualTo(200);

    HttpResponse<String> document =
        send(token, "GET", "/api/v1/ops-zone/error-logs?days=7&source=DOCUMENT");
    assertThat(document.statusCode())
        .as("按文档来源过滤应 200（参数错位时会 500），实际：%s", document.body())
        .isEqualTo(200);
  }

  private HttpResponse<String> send(String token, String method, String path) throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20));
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    builder.method(method, HttpRequest.BodyPublishers.noBody());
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
