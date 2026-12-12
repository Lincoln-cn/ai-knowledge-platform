package cn.lincoln.aiplatform.feedback;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.support.PostgresImage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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
 * {@code #194}：反馈管理六个端点的真 HTTP 读数。
 *
 * <p>判据：① 列表能从 {@code cv_message.feedback} 读出问题/答案与默认 PENDING；② 统计四态齐全；③ 单条办理 落状态/处理人/说明；④ 重开回到
 * PROCESSING 且清处理时间；⑤ 批量逐条回执（一条成功、一条失败）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class FeedbackHttpTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private final HttpClient http = HttpClient.newHttpClient();

  @LocalServerPort int port;

  @Autowired JdbcTemplate jdbc;

  @Test
  void feedbackListRequiresHandlePermission() throws Exception {
    String admin = login("admin", "admin");
    assertThat(send(admin, "GET", "/api/v1/feedbacks", null).statusCode())
        .as("admin 有 feedback:handle")
        .isEqualTo(200);

    String appConfigurator = login("liwei", "123456");
    HttpResponse<String> denied = send(appConfigurator, "GET", "/api/v1/feedbacks", null);
    assertThat(denied.statusCode())
        .as("liwei 没有 feedback:handle，应 403：%s", denied.body())
        .isEqualTo(403);
    assertThat(denied.body()).contains("无权限");
  }

  @Test
  void feedbackManagementLifecycleIsServedFromMessageFeedback() throws Exception {
    UUID conversationId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID questionId = UUID.randomUUID();
    UUID answerId = UUID.randomUUID();
    Instant now = Instant.now();
    jdbc.update(
        """
        insert into cv_conversation
          (id, user_id, title, message_count, max_classification, created_at, updated_at)
        values (?, ?, ?, 2, 'PUBLIC', ?, ?)
        """,
        conversationId,
        userId,
        "反馈测试会话",
        Timestamp.from(now),
        Timestamp.from(now));
    jdbc.update(
        """
        insert into cv_message (id, conversation_id, role, content, status, created_at, updated_at)
        values (?, ?, 'USER', ?, 'GENERATED', ?, ?)
        """,
        questionId,
        conversationId,
        "报销标准是多少？",
        Timestamp.from(now.minusSeconds(120)),
        Timestamp.from(now.minusSeconds(120)));
    jdbc.update(
        """
        insert into cv_message
          (id, conversation_id, role, content, status, feedback, created_at, updated_at)
        values (?, ?, 'ASSISTANT', ?, 'GENERATED', 'DOWN', ?, ?)
        """,
        answerId,
        conversationId,
        "报销标准见附件。",
        Timestamp.from(now.minusSeconds(60)),
        Timestamp.from(now.minusSeconds(60)));

    String token = login();

    HttpResponse<String> list = send(token, "GET", "/api/v1/feedbacks?status=PENDING", null);
    assertThat(list.statusCode()).as("列表应 200，实际：%s", list.body()).isEqualTo(200);
    assertThat(list.body())
        .contains("\"total\":1")
        .contains("报销标准是多少？")
        .contains("报销标准见附件。")
        .contains("\"status\":\"PENDING\"")
        .contains("\"type\":\"DOWN\"");

    HttpResponse<String> stats = send(token, "GET", "/api/v1/feedbacks/stats", null);
    assertThat(stats.statusCode()).isEqualTo(200);
    assertThat(stats.body())
        .contains("\"PENDING\":1")
        .contains("\"PROCESSING\":0")
        .contains("\"RESOLVED\":0")
        .contains("\"IGNORED\":0");

    HttpResponse<String> noResolution =
        send(
            token,
            "PATCH",
            "/api/v1/feedbacks/" + answerId,
            "{\"status\":\"RESOLVED\",\"assignee\":\"张三\",\"resolution\":\"\"}");
    assertThat(noResolution.statusCode()).as("RESOLVED 无处理说明应 400").isEqualTo(400);

    HttpResponse<String> handled =
        send(
            token,
            "PATCH",
            "/api/v1/feedbacks/" + answerId,
            "{\"status\":\"RESOLVED\",\"assignee\":\"张三\",\"resolution\":\"已回复用户\"}");
    assertThat(handled.statusCode()).as("办理应 200，实际：%s", handled.body()).isEqualTo(200);
    assertThat(handled.body())
        .contains("\"status\":\"RESOLVED\"")
        .contains("\"assignee\":\"张三\"")
        .contains("\"resolution\":\"已回复用户\"")
        .contains("\"handledAt\":\"");

    HttpResponse<String> reopened =
        send(token, "POST", "/api/v1/feedbacks/" + answerId + "/reopen", null);
    assertThat(reopened.statusCode()).isEqualTo(200);
    assertThat(reopened.body())
        .contains("\"status\":\"PROCESSING\"")
        .contains("\"handledAt\":null");

    // ★ #208：重开把 handled_at 清了，但流转历史必须还在 —— 这正是「只留终态」会丢掉的东西。
    Integer eventCount =
        jdbc.queryForObject(
            "select count(*) from cv_feedback_event where message_id = ?", Integer.class, answerId);
    assertThat(eventCount).as("办理 + 重开各一行历史，重开不能抹掉历史").isEqualTo(2);

    HttpResponse<String> events =
        send(token, "GET", "/api/v1/feedbacks/" + answerId + "/events", null);
    assertThat(events.statusCode()).as("流转记录应 200，实际：%s", events.body()).isEqualTo(200);
    assertThat(events.body())
        .contains("\"fromStatus\":null")
        .contains("\"toStatus\":\"RESOLVED\"")
        .contains("\"fromStatus\":\"RESOLVED\"")
        .contains("\"toStatus\":\"PROCESSING\"")
        .contains("\"note\":\"重新打开\"")
        .contains("\"resolution\":\"已回复用户\"");

    UUID kbId = UUID.randomUUID();
    jdbc.update(
        """
        insert into kb_knowledge_base
          (id, name, category, import_type, embedding_model_id, max_classification,
           owner_id, created_at, updated_at)
        values (?, '反馈沉淀测试库', 'GENERAL', 'LOCAL', ?, 'INTERNAL', ?, ?, ?)
        """,
        kbId,
        UUID.randomUUID(),
        userId,
        Timestamp.from(now),
        Timestamp.from(now));
    String promoteBody =
        "{\"status\":\"RESOLVED\",\"resolution\":\"沉淀到知识库\",\"promoteToKbId\":\"" + kbId + "\"}";
    HttpResponse<String> promoted =
        send(token, "PATCH", "/api/v1/feedbacks/" + answerId, promoteBody);
    assertThat(promoted.statusCode()).as("沉淀应 200，实际：%s", promoted.body()).isEqualTo(200);
    assertThat(promoted.body())
        .contains("\"promotedToKbId\":\"" + kbId + "\"")
        .contains("\"promotedToKbName\":\"反馈沉淀测试库\"");
    Integer pairs =
        jdbc.queryForObject(
            "select count(*) from kb_qa_pair where source_ref = ?",
            Integer.class,
            "feedback:" + answerId);
    assertThat(pairs).as("沉淀必须真的写入 kb_qa_pair").isEqualTo(1);

    HttpResponse<String> promotedAgain =
        send(token, "PATCH", "/api/v1/feedbacks/" + answerId, promoteBody);
    assertThat(promotedAgain.statusCode()).isEqualTo(200);
    Integer pairsAfterRetry =
        jdbc.queryForObject(
            "select count(*) from kb_qa_pair where source_ref = ?",
            Integer.class,
            "feedback:" + answerId);
    assertThat(pairsAfterRetry).as("重复沉淀不能产生第二条问答对").isEqualTo(1);

    HttpResponse<String> batch =
        send(
            token,
            "PATCH",
            "/api/v1/feedbacks/batch",
            "{\"ids\":[\""
                + answerId
                + "\",\"00000000-0000-0000-0000-000000000000\"],\"status\":\"IGNORED\"}");
    assertThat(batch.statusCode()).as("批量应 200，实际：%s", batch.body()).isEqualTo(200);
    assertThat(batch.body()).contains("\"accepted\":[").contains("\"rejected\":[");
    assertThat(batch.body()).contains("反馈不存在");
  }

  private HttpResponse<String> send(String token, String method, String path, String body)
      throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20));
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

  private String login() throws Exception {
    return login("admin", "admin");
  }

  private String login(String username, String password) throws Exception {
    HttpResponse<String> response =
        send(
            null,
            "POST",
            "/api/v1/auth/login",
            "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
    assertThat(response.statusCode()).as("%s 必须能登录", username).isEqualTo(200);
    return stringField(response.body(), "accessToken");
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
