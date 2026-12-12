package cn.lincoln.aiplatform.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.support.PostgresImage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code #198} 第四块（发布编排版本）的真 HTTP 读数（真 PostgreSQL，不 mock 仓储）。
 *
 * <h3>为什么必须走真库</h3>
 *
 * <p>这个端点的三条判据里有两条<strong>只存在于数据库里</strong>：① "校验不过不能留下任何行"是一次事务边界读数； ② 版本号递增靠 {@code unique
 * (assistant_id, version)} 兜底。两者在假仓储里都会退化成"内存里加一"， 那正好把最值得验的东西（取号与约束有没有配上）验成绿。
 *
 * <h3>读数</h3>
 *
 * <ol>
 *   <li>校验不过 ⇒ <b>400</b>，且 {@code as_workflow_version} 里 <b>0 行</b>；
 *   <li>同一张图连发两次 ⇒ {@code version} 依次是 1、2，每条发布在审计表里各留一行；
 *   <li>★ 发布后再改草稿，<b>已发布版本仍是旧图</b>（快照不跟随草稿）；
 *   <li>应用不存在 ⇒ 404「应用不存在」，与草稿端点同一句文案。
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestPropertySource(properties = "app.security.captcha.enabled=false")
class WorkflowPublishHttpTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = PostgresImage.container();

  private static final String EMPTY_GRAPH = "{\"nodes\":[],\"edges\":[]}";

  /** 合法图：一个开始节点 → 一个 AI 对话节点（starts=1、有可达输出、无 ERROR）。 */
  private static final String GRAPH =
      "{\"nodes\":["
          + "{\"id\":\"s1\",\"type\":\"START_NODE\",\"title\":\"开始\"},"
          + "{\"id\":\"a1\",\"type\":\"AI_CHAT_NODE\",\"title\":\"AI 对话\"}"
          + "],\"edges\":[{\"id\":\"e1\",\"source\":\"s1\",\"target\":\"a1\"}]}";

  private final HttpClient http = HttpClient.newHttpClient();

  private final ObjectMapper mapper = new ObjectMapper();

  @LocalServerPort int port;

  @Autowired JdbcTemplate jdbc;

  @Test
  void rejectedGraphWritesNoRow() throws Exception {
    String admin = login("admin", "admin");
    UUID app = createWorkflowApp(admin, "发布校验");

    HttpResponse<String> response = publish(admin, app, EMPTY_GRAPH, "空图试试");

    assertThat(response.statusCode()).as("校验不过 ⇒ 400：%s", response.body()).isEqualTo(400);
    assertThat(response.body())
        .as("★ 400 要带上 issues 明细，而不是一句「校验失败」")
        .contains("EMPTY_GRAPH")
        .contains("流程里没有任何节点");

    // ★ #260：明细不只是文本。data 必须是结构化的 issue 数组 —— 界面靠 code/nodeId 逐条高亮与跳转，
    //   把它们压进一句话之后，"哪一条、落在哪个节点上"就只剩人去读自然语言。
    Map<String, Object> body = mapper.readValue(response.body(), new TypeReference<>() {});
    Object data = body.get("data");
    assertThat(data)
        .as("★ 失败时 data 里装的是那张清单（不是 null）：%s", response.body())
        .isInstanceOf(List.class);
    List<Map<String, Object>> issues = (List<Map<String, Object>>) data;
    assertThat(issues).as("空图只该有一条 ERROR").hasSize(1);
    assertThat(issues.get(0))
        .as("字段名与前端契约 WorkflowValidationIssue 同名同义")
        .containsEntry("level", "ERROR")
        .containsEntry("code", "EMPTY_GRAPH")
        .containsKey("message")
        .containsKey("nodeId");
    assertThat(issues.get(0).get("nodeId")).as("空图没有节点可指").isNull();

    assertThat(rowCount(app)).as("★ 校验不过不能留下任何行").isZero();
  }

  /**
   * ★ {@code #260} 判据 3 的正题：明细里能按 {@code nodeId} 指到<strong>具体那个节点</strong>。
   *
   * <p>空图那条只能证明"data 里有清单"，而空图恰好是所有 {@code nodeId} 都是 {@code null} 的情形 ——
   * 用它来证明"界面能高亮到节点"是做不到的。这里造一张<strong>有一个能指认的节点</strong>的坏图： 开始节点连一个画布不认识的类型，于是 {@code
   * UNKNOWN_TYPE} 这条 ERROR 必须带着 {@code nodeId = x1}。
   *
   * <p>★ 这张图同时会报 {@code NO_OUTPUT}（未知类型既不是输出节点，也没法往下走），所以断言写成 "在清单里按 code 找得到那一条"，而不是"第 0 条"——
   * 断言不该依赖 error 的排列顺序。
   */
  @Test
  void issuesPointAtTheNodeTheyAreAbout() throws Exception {
    String admin = login("admin", "admin");
    UUID app = createWorkflowApp(admin, "明细指到节点");

    String ghostGraph =
        "{\"nodes\":["
            + "{\"id\":\"s1\",\"type\":\"START_NODE\",\"title\":\"开始\"},"
            + "{\"id\":\"x1\",\"type\":\"GHOST_NODE\",\"title\":\"不存在的节点\"}"
            + "],\"edges\":[{\"id\":\"e1\",\"source\":\"s1\",\"target\":\"x1\"}]}";

    HttpResponse<String> response = publish(admin, app, ghostGraph, "未知类型");

    assertThat(response.statusCode()).as("未知类型是会拦发布的 ERROR：%s", response.body()).isEqualTo(400);
    Map<String, Object> body = mapper.readValue(response.body(), new TypeReference<>() {});
    Object data = body.get("data");
    assertThat(data).as("★ 失败时 data 是清单：%s", response.body()).isInstanceOf(List.class);

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> issues = (List<Map<String, Object>>) data;
    Map<String, Object> unknownType =
        issues.stream()
            .filter(issue -> "UNKNOWN_TYPE".equals(issue.get("code")))
            .findFirst()
            .orElseThrow(() -> new AssertionError("清单里必须有 UNKNOWN_TYPE 这一条（实际：" + issues + "）"));
    assertThat(unknownType.get("nodeId")).as("★ 这条明细指的是哪个节点：界面靠它 focusNode").isEqualTo("x1");

    assertThat(rowCount(app)).as("校验不过不能留下任何行").isZero();
  }

  @Test
  void consecutivePublishesTakeTheNextVersion() throws Exception {
    String admin = login("admin", "admin");
    UUID app = createWorkflowApp(admin, "版本递增");

    HttpResponse<String> first = publish(admin, app, GRAPH, "第一版");
    assertThat(first.statusCode()).as("合法图 ⇒ 200：%s", first.body()).isEqualTo(200);
    assertThat(intField(first.body(), "version")).isEqualTo(1);
    assertThat(intField(first.body(), "nodeCount")).as("图上两个节点").isEqualTo(2);
    assertThat(isPublished(app)).as("★ 发布成功必须同时把应用置为已发布，否则应用市场看不到它").isTrue();

    HttpResponse<String> second = publish(admin, app, GRAPH, "第二版");
    assertThat(second.statusCode()).isEqualTo(200);
    assertThat(intField(second.body(), "version")).as("第二次发布 = 2，不是覆盖第一版").isEqualTo(2);

    assertThat(rowCount(app)).as("两条版本行").isEqualTo(2);
    assertThat(rowCount(app, 1)).as("version=1 的行只有一条").isEqualTo(1);
    assertThat(auditCount(app)).as("★ 每次发布各留一条审计（同事务写入，不吞异常）").isEqualTo(2);
  }

  @Test
  void publishedSnapshotDoesNotFollowLaterDraftEdits() throws Exception {
    String admin = login("admin", "admin");
    UUID app = createWorkflowApp(admin, "快照不跟随");

    HttpResponse<String> first = publish(admin, app, GRAPH, "发布旧图");
    assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
    assertThat(intField(first.body(), "version")).isEqualTo(1);

    String edited = GRAPH.replace("AI 对话", "AI 对话（改过）").replace("\"开始\"", "\"开始（改过）\"");
    HttpResponse<String> saved = saveDraft(admin, app, edited);
    assertThat(saved.statusCode()).as("改草稿必须成功：%s", saved.body()).isEqualTo(200);

    String publishedV1 = publishedGraph(app, 1);
    assertThat(publishedV1).as("★ 已发布版本是快照：草稿改了它不动").contains("AI 对话").doesNotContain("改过");

    HttpResponse<String> second = publish(admin, app, edited, "发布新图");
    assertThat(second.statusCode()).as(second.body()).isEqualTo(200);
    // 同一个应用里草稿只存最新一份，所以这里发的就是草稿当前的样子 —— v1 仍应是旧图。
    assertThat(publishedGraph(app, 2)).as("新一版才带上改动").contains("改过");
    assertThat(publishedGraph(app, 1)).as("★ 回过头再看 v1，还是旧图").doesNotContain("改过");
  }

  @Test
  void unknownAssistantIsTheSame404AsDraft() throws Exception {
    String admin = login("admin", "admin");
    UUID missing = UUID.randomUUID();

    HttpResponse<String> response = publish(admin, missing, GRAPH, "");

    assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
    assertThat(response.body()).contains("应用不存在：" + missing);
  }

  // ────────────────────────── helpers ──────────────────────────

  private HttpResponse<String> publish(String token, UUID app, String graph, String note)
      throws Exception {
    return send(
        token,
        "POST",
        "/api/v1/assistants/" + app + "/workflow/publish",
        "{\"graph\":" + graph + ",\"note\":\"" + note + "\"}");
  }

  /**
   * 保存草稿。
   *
   * <p>★ body 是<strong>对象</strong>（{@code {"graph":{...}}}）—— 与契约 {@code saveWorkflowDraft} 一致。
   * 这里曾经不得不发字符串形状，因为后端 {@code SaveBody} 的字段是 {@code String}（{@code #262}）；
   * 改成对象之后，这条辅助方法才和画布真正走的形状一致 —— 否则本类验的是一条没人走的路。
   */
  private HttpResponse<String> saveDraft(String token, UUID app, String graph) throws Exception {
    return send(
        token, "PUT", "/api/v1/assistants/" + app + "/workflow/draft", "{\"graph\":" + graph + "}");
  }

  /**
   * 建一个<b>编排</b>应用。
   *
   * <p>★ 请求体里<b>没有</b> {@code modelId}：编排应用没有应用级模型（模型在各节点里），{@code Assistant.requireTypeModelPair}
   * 与库里的 {@code chk_as_model_by_type} 都按这条规则拦，带上它会被 400 拒掉。
   */
  @Test
  void userMessageBumpsAssistantCallCount() throws Exception {
    String admin = login("admin", "admin");
    UUID app = createWorkflowApp(admin, "调用计数");
    UUID userId =
        jdbc.queryForObject("select id from iam_user where username = 'admin'", UUID.class);
    long before =
        jdbc.queryForObject(
            "select call_count from as_assistant where id = ?::uuid", Long.class, app.toString());
    UUID conversation = UUID.randomUUID();
    jdbc.update(
        "insert into cv_conversation(id, user_id, assistant_id, title, created_at, updated_at)"
            + " values (?::uuid, ?::uuid, ?::uuid, '计数', now(), now())",
        conversation.toString(),
        userId.toString(),
        app.toString());
    jdbc.update(
        "insert into cv_message(id, conversation_id, role, status, created_at, updated_at)"
            + " values (?::uuid, ?::uuid, 'USER', 'GENERATED', now(), now())",
        UUID.randomUUID().toString(),
        conversation.toString());
    long after =
        jdbc.queryForObject(
            "select call_count from as_assistant where id = ?::uuid", Long.class, app.toString());
    assertThat(after).as("USER 消息落库后应用 call_count 必须 +1").isEqualTo(before + 1);
  }

  private UUID createWorkflowApp(String token, String prefix) throws Exception {
    String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    HttpResponse<String> response =
        send(
            token,
            "POST",
            "/api/v1/assistants",
            "{\"name\":\""
                + name
                + "\",\"icon\":\"🧩\",\"description\":\"发布编排版本读数\","
                + "\"type\":\"WORKFLOW\",\"rolePrompt\":\"你是编排读数助手\"}");
    assertThat(response.statusCode()).as("建应用：%s", response.body()).isEqualTo(200);
    String id = stringField(response.body(), "id");
    assertThat(id).as("建应用必须回 id：%s", response.body()).isNotNull();
    return UUID.fromString(id);
  }

  private boolean isPublished(UUID app) {
    Boolean published =
        jdbc.queryForObject(
            "select published from as_assistant where id = ?::uuid", Boolean.class, app.toString());
    return Boolean.TRUE.equals(published);
  }

  private int rowCount(UUID app) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from as_workflow_version where assistant_id = ?::uuid",
            Integer.class,
            app.toString());
    return count == null ? 0 : count;
  }

  private int rowCount(UUID app, int version) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from as_workflow_version where assistant_id = ?::uuid and version = ?",
            Integer.class,
            app.toString(),
            version);
    return count == null ? 0 : count;
  }

  private int auditCount(UUID app) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from pf_audit_log where action = 'workflow.publish' and resource_id ="
                + " ?",
            Integer.class,
            app.toString());
    return count == null ? 0 : count;
  }

  private String publishedGraph(UUID app, int version) {
    return jdbc.queryForObject(
        "select graph::text from as_workflow_version where assistant_id = ?::uuid and version = ?",
        String.class,
        app.toString(),
        version);
  }

  private HttpResponse<String> send(String token, String method, String path, String body)
      throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(20));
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

  private String login(String username, String password) throws Exception {
    HttpResponse<String> response =
        send(
            null,
            "POST",
            "/api/v1/auth/login",
            "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
    assertThat(response.statusCode()).as("%s 必须能登录：%s", username, response.body()).isEqualTo(200);
    return stringField(response.body(), "accessToken");
  }

  private String base() {
    return "http://localhost:" + port;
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

  private static Integer intField(String json, String field) {
    int keyAt = json.indexOf("\"" + field + "\"");
    if (keyAt < 0) {
      return null;
    }
    int at = json.indexOf(':', keyAt) + 1;
    while (at < json.length() && json.charAt(at) == ' ') {
      at++;
    }
    int end = at;
    while (end < json.length()
        && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
      end++;
    }
    return end == at ? null : Integer.valueOf(json.substring(at, end));
  }
}
