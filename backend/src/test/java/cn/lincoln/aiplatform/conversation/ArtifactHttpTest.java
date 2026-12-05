package cn.lincoln.aiplatform.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.conversation.application.AgentTaskPort;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 工具产物下载的真 HTTP 读数（{@code 0.10.x} · S5）。
 *
 * <p>★ 判据三条，逐条对应计划 S5 的验收：
 *
 * <ol>
 *   <li>"停止后产物可下载" —— 本人会话 + 存在的产物 ⇒ 200 且<strong>字节与原文件一致</strong> （只断言状态码会把"下载到 0 字节"放过）；
 *   <li>"越权 404" —— 别人的会话 ⇒ 404（<strong>不是 403</strong>：403 等于告诉对方这个 id 存在）；
 *   <li>产物不属于该会话 / 不存在 ⇒ 同样 404，文案同一句。
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class ArtifactHttpTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private final HttpClient http = HttpClient.newHttpClient();

  @LocalServerPort int port;

  @Autowired JdbcTemplate jdbc;

  @Autowired AgentTaskPort agentTasks;

  /** 0.14.0 · B2：产物列表带任务归属，显式挂载只认本会话且保持选择顺序。 */
  @Test
  void artifactsCarryTheirTaskAndMountedIdsResolveInOrder() throws Exception {
    UUID adminId =
        jdbc.queryForObject("select id from iam_user where username = 'admin'", UUID.class);
    UUID conversationId = UUID.randomUUID();
    UUID otherConversationId = UUID.randomUUID();
    UUID taskId = UUID.randomUUID();
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    UUID foreign = UUID.randomUUID();

    jdbc.update(
        "insert into cv_conversation (id, user_id, title, created_at, updated_at)"
            + " values (?, ?, ?, now(), now())",
        conversationId,
        adminId,
        "挂载产物测试会话");
    jdbc.update(
        "insert into cv_conversation (id, user_id, title, created_at, updated_at)"
            + " values (?, ?, ?, now(), now())",
        otherConversationId,
        adminId,
        "另一条会话");
    jdbc.update(
        "insert into tk_task (id, conversation_id, goal, status, created_at)"
            + " values (?, ?, ?, 'SUCCEEDED', now())",
        taskId,
        conversationId,
        "collect logs");
    insertArtifact(first, conversationId, taskId, "first.txt");
    insertArtifact(second, conversationId, taskId, "second.txt");
    insertArtifact(foreign, otherConversationId, null, "foreign.txt");

    String admin = login("admin", "admin");
    HttpResponse<String> list =
        getJson(admin, "/api/v1/conversations/" + conversationId + "/artifacts");
    assertThat(list.statusCode()).isEqualTo(200);
    assertThat(list.body())
        .as("列表必须带任务归属，前端才能按任务分组")
        .contains("\"taskId\":\"" + taskId + "\"")
        .contains("\"taskGoal\":\"collect logs\"");

    // ★ 顺序 = 用户勾选顺序；别的会话的 id 必须被丢掉。
    assertThat(
            agentTasks.resolveArtifactNames(
                conversationId, java.util.List.of(second, foreign, first)))
        .containsExactly("second.txt", "first.txt");
  }

  /** 0.14.0 · B1：删任务只解开归属，不删用户已经能下载的产物。 */
  @Test
  void deletingTaskKeepsItsArtifacts() {
    UUID adminId =
        jdbc.queryForObject("select id from iam_user where username = 'admin'", UUID.class);
    UUID conversationId = UUID.randomUUID();
    UUID taskId = UUID.randomUUID();
    UUID artifactId = UUID.randomUUID();

    jdbc.update(
        "insert into cv_conversation (id, user_id, title, created_at, updated_at)"
            + " values (?, ?, ?, now(), now())",
        conversationId,
        adminId,
        "删任务留产物测试");
    jdbc.update(
        "insert into tk_task (id, conversation_id, goal, status, created_at)"
            + " values (?, ?, ?, 'SUCCEEDED', now())",
        taskId,
        conversationId,
        "produce report");
    insertArtifact(artifactId, conversationId, taskId, "report.txt");

    jdbc.update("delete from tk_task where id = ?", taskId);

    assertThat(
            jdbc.queryForObject(
                "select count(*) from tk_artifact where id = ? and task_id is null",
                Integer.class,
                artifactId))
        .as("删任务只能置空 task_id，产物行本身必须还在")
        .isEqualTo(1);
  }

  private void insertArtifact(UUID id, UUID conversationId, UUID taskId, String name) {
    UUID invocationId = UUID.randomUUID();
    jdbc.update(
        "insert into tk_tool_invocation (id, call_id, conversation_id, tool_name, status)"
            + " values (?, ?, ?, 'python', 'SUCCEEDED')",
        invocationId,
        "call-" + id,
        conversationId);
    jdbc.update(
        "insert into tk_artifact (id, invocation_id, conversation_id, task_id, name, media_type,"
            + " size_bytes, content) values (?, ?, ?, ?, ?, 'text/plain', 0, ?)",
        id,
        invocationId,
        conversationId,
        taskId,
        name,
        new byte[0]);
  }

  private HttpResponse<String> getJson(String token, String path) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  @Test
  void ownerDownloadsTheExactBytesOtherUsersSee404() throws Exception {
    UUID adminId =
        jdbc.queryForObject("select id from iam_user where username = 'admin'", UUID.class);
    UUID conversationId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    UUID artifactId = UUID.randomUUID();
    byte[] content = "17×23 = 391".getBytes(StandardCharsets.UTF_8);

    jdbc.update(
        "insert into cv_conversation (id, user_id, title, created_at, updated_at)"
            + " values (?, ?, ?, now(), now())",
        conversationId,
        adminId,
        "产物下载测试会话");
    jdbc.update(
        "insert into tk_tool_invocation (id, call_id, conversation_id, tool_name, status,"
            + " subject_id) values (?, ?, ?, 'python', 'SUCCEEDED', ?)",
        invocationId,
        "call-artifact-test",
        conversationId,
        adminId);
    jdbc.update(
        "insert into tk_artifact (id, invocation_id, conversation_id, name, media_type, size_bytes,"
            + " content) values (?, ?, ?, '结果.txt', 'text/plain', ?, ?)",
        artifactId,
        invocationId,
        conversationId,
        content.length,
        content);

    String admin = login("admin", "admin");
    HttpResponse<byte[]> downloaded = get(admin, conversationId, artifactId);

    assertThat(downloaded.statusCode())
        .as("本人下载应 200，实际：%s", downloaded.statusCode())
        .isEqualTo(200);
    assertThat(downloaded.body()).isEqualTo(content);
    assertThat(downloaded.headers().firstValue("content-disposition").orElse(""))
        .as("下载必须带 attachment 头，否则浏览器会就地打开")
        .contains("attachment");

    // ★ 越权：另一个用户拿同一个 URL ⇒ 404（不是 403）
    String zhangyun = login("zhangyun", "123456");
    HttpResponse<byte[]> forbidden = get(zhangyun, conversationId, artifactId);
    assertThat(forbidden.statusCode())
        .as("别人的会话应 404，实际：%s", forbidden.statusCode())
        .isEqualTo(404);

    // ★ 产物不存在 ⇒ 同样 404（同一段文案，不泄露"有没有这条记录"）
    HttpResponse<byte[]> unknown = get(admin, conversationId, UUID.randomUUID());
    assertThat(unknown.statusCode()).isEqualTo(404);

    // ★ 会话不存在 ⇒ 同样 404
    HttpResponse<byte[]> noConversation = get(admin, UUID.randomUUID(), artifactId);
    assertThat(noConversation.statusCode()).isEqualTo(404);
  }

  /**
   * 0.12 · A：公开分享不开放产物下载。
   *
   * <p>分享链接是"会话文本的受限只读凭证"，不是"产物的下载权"——产物是文件，内容比正文更容易被整段搬走。 这条断言钉住"门控没有被分享悄悄放宽"（放宽比收紧难发现）。
   */
  @Test
  void sharingTheConversationStillDoesNotOpenItsArtifacts() throws Exception {
    UUID adminId =
        jdbc.queryForObject("select id from iam_user where username = 'admin'", UUID.class);
    UUID conversationId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    UUID artifactId = UUID.randomUUID();
    byte[] content = "分享不等于交出产物".getBytes(StandardCharsets.UTF_8);

    jdbc.update(
        "insert into cv_conversation (id, user_id, title, created_at, updated_at)"
            + " values (?, ?, ?, now(), now())",
        conversationId,
        adminId,
        "产物门控测试会话");
    jdbc.update(
        "insert into tk_tool_invocation (id, call_id, conversation_id, tool_name, status,"
            + " subject_id) values (?, ?, ?, 'python', 'SUCCEEDED', ?)",
        invocationId,
        "call-artifact-share",
        conversationId,
        adminId);
    jdbc.update(
        "insert into tk_artifact (id, invocation_id, conversation_id, name, media_type, size_bytes,"
            + " content) values (?, ?, ?, '共享测试.txt', 'text/plain', ?, ?)",
        artifactId,
        invocationId,
        conversationId,
        content.length,
        content);

    String admin = login("admin", "admin");
    HttpResponse<String> share =
        post(
            admin,
            "/api/v1/conversations/" + conversationId + "/shares",
            "{\"scope\":\"CONVERSATION\"}");
    assertThat(share.statusCode()).as("分享必须能建：%s", share.body()).isEqualTo(200);

    String stranger = login("zhangyun", "123456");
    assertThat(get(stranger, conversationId, artifactId).statusCode())
        .as("被分享者不是产物所有者，仍应 404")
        .isEqualTo(404);
    assertThat(get(admin, conversationId, artifactId).statusCode())
        .as("所有者自己的下载不受分享影响")
        .isEqualTo(200);
  }

  /**
   * 定向共享（0.12 · A 的另一半）：被指定的那个人能下产物，别人不能；撤销后连他也不能。
   *
   * <p>★ 这条与上一条是一对：上一条验"公开链接不交产物"，这一条验"定向共享才交"—— 少了任何一条， "产物门控"都只做了一半。
   */
  @Test
  void directedSharingOpensArtifactsToThatUserOnly() throws Exception {
    UUID adminId =
        jdbc.queryForObject("select id from iam_user where username = 'admin'", UUID.class);
    UUID zhangyunId =
        jdbc.queryForObject("select id from iam_user where username = 'zhangyun'", UUID.class);
    UUID conversationId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    UUID artifactId = UUID.randomUUID();
    byte[] content = "定向共享后可以下载".getBytes(StandardCharsets.UTF_8);

    jdbc.update(
        "insert into cv_conversation (id, user_id, title, created_at, updated_at)"
            + " values (?, ?, ?, now(), now())",
        conversationId,
        adminId,
        "定向共享产物测试");
    jdbc.update(
        "insert into tk_tool_invocation (id, call_id, conversation_id, tool_name, status,"
            + " subject_id) values (?, ?, ?, 'python', 'SUCCEEDED', ?)",
        invocationId,
        "call-artifact-directed",
        conversationId,
        adminId);
    jdbc.update(
        "insert into tk_artifact (id, invocation_id, conversation_id, name, media_type, size_bytes,"
            + " content) values (?, ?, ?, '定向测试.txt', 'text/plain', ?, ?)",
        artifactId,
        invocationId,
        conversationId,
        content.length,
        content);

    String admin = login("admin", "admin");
    HttpResponse<String> share =
        post(
            admin,
            "/api/v1/conversations/" + conversationId + "/shares",
            "{\"scope\":\"CONVERSATION\",\"sharedWith\":\"" + zhangyunId + "\"}");
    assertThat(share.statusCode()).as("定向分享必须能建：%s", share.body()).isEqualTo(200);
    String token =
        java.util.regex.Pattern.compile("\"token\":\"([^\"]+)\"")
            .matcher(share.body())
            .results()
            .findFirst()
            .orElseThrow()
            .group(1);

    String zhangyun = login("zhangyun", "123456");
    assertThat(get(zhangyun, conversationId, artifactId).statusCode())
        .as("被定向共享的人可以下产物")
        .isEqualTo(200);

    String liwei = login("liwei", "123456");
    assertThat(get(liwei, conversationId, artifactId).statusCode())
        .as("没被共享的人仍然 404")
        .isEqualTo(404);

    HttpResponse<String> revoked =
        delete(admin, "/api/v1/conversations/" + conversationId + "/shares/" + token);
    assertThat(revoked.statusCode()).as("撤销必须成功：%s", revoked.body()).isEqualTo(200);
    assertThat(get(zhangyun, conversationId, artifactId).statusCode()).as("撤销后不能再下").isEqualTo(404);
  }

  private HttpResponse<String> delete(String token, String path) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token)
            .DELETE()
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private HttpResponse<byte[]> get(String token, UUID conversationId, UUID artifactId)
      throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + port
                        + "/api/v1/conversations/"
                        + conversationId
                        + "/artifacts/"
                        + artifactId))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
  }

  private HttpResponse<String> post(String token, String path, String body) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private String login(String username, String password) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}",
                    StandardCharsets.UTF_8))
            .build();
    HttpResponse<String> response =
        http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    assertThat(response.statusCode()).as("%s 必须能登录：%s", username, response.body()).isEqualTo(200);
    int keyAt = response.body().indexOf("\"accessToken\"");
    int start = response.body().indexOf('"', response.body().indexOf(':', keyAt) + 1) + 1;
    int end = response.body().indexOf('"', start);
    return response.body().substring(start, end);
  }
}
