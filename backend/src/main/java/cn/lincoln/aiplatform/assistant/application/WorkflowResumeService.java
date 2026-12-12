package cn.lincoln.aiplatform.assistant.application;

import cn.lincoln.aiplatform.assistant.domain.WorkflowPause;
import cn.lincoln.aiplatform.assistant.domain.WorkflowPauseRepository;
import cn.lincoln.aiplatform.assistant.domain.WorkflowRecord;
import cn.lincoln.aiplatform.assistant.domain.WorkflowRecordRepository;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 从暂停点恢复一次执行。
 *
 * <p>★ 它要回答的问题：一个停在「提问 / 表单」节点的执行，拿到用户的补充信息之后能不能接着跑完。
 *
 * <p>★ 与 {@link WorkflowDebugService} 是一对：那个负责「停下来并存住」，这个负责「读回来接着跑」。
 * 分成两个类而不是一个：它们的输入不同（一个是图与问题、一个是执行 id 与答案）， 硬塞进一个类会让「恢复」必须依赖「编译」的全部参数。
 */
@Service
public class WorkflowResumeService {

  private final WorkflowPauseRepository pauses;
  private final WorkflowRecordRepository records;
  private final LinearWorkflowExecutor executor;
  private final WorkflowCompiler compiler;
  private final NodeTypeCatalog catalog;
  private final ChatPort chatPort;

  public WorkflowResumeService(
      WorkflowPauseRepository pauses,
      WorkflowRecordRepository records,
      LinearWorkflowExecutor executor,
      NodeTypeCatalog catalog,
      ChatPort chatPort) {
    this.pauses = pauses;
    this.records = records;
    this.executor = executor;
    this.catalog = catalog;
    this.chatPort = chatPort;
    this.compiler = new WorkflowCompiler(catalog);
  }

  /** 兼容旧调用：不跳过，按用户真实回答恢复。 */
  public Result resume(
      UUID assistantId, UUID executionId, WorkflowCompiler.Graph graph, String answer) {
    return resume(assistantId, executionId, graph, answer, false);
  }

  /**
   * 结果。
   *
   * <p>★ 四档而不是两档：{@code notFound} 与 {@code rejected} 是「这次恢复根本没开始」， 而 {@code ok=false}
   * 是「开始了但跑挂了」。调用方对它们的处置不同 —— 前者让用户刷新， 后者要让用户看图。
   */
  public record Result(
      boolean ok,
      boolean notFound,
      List<String> errors,
      String finalOutput,
      int elapsedMs,
      UUID executionId,
      boolean pausedAgain,
      String pausedAtNode,
      String pausedAtType,
      WorkflowFormSpec form) {

    static Result notFoundResult() {
      return new Result(
          false, true, List.of("这次执行已经不存在了，或者已经被恢复过"), null, 0, null, false, null, null, null);
    }

    static Result rejectedResult(List<String> errors) {
      return new Result(false, false, errors, null, 0, null, false, null, null, null);
    }
  }

  /**
   * 接着跑。
   *
   * <p>★ 三个前置条件都必须在**开跑之前**查完，不能让「跑了一半才发现图改过」这种事发生：
   *
   * <ol>
   *   <li>暂停快照还在
   *   <li>它还没被恢复过
   *   <li><b>当前的图与暂停时是同一份计划</b> —— 用 {@code stepsDone} 比：暂停时走了 N 步， 现在编译出来的计划第 N
   *       步必须仍存在，**且仍是快照里那个中断点**（{@code #338}：只比步数等于「位置还在」，比不出「那个位置换了节点」）。 图被改过之后同一个 N 会指向另一个节点，
   *       硬跑等于把状态灌进一张陌生的图。
   * </ol>
   *
   * <p>★ 恢复点传的是 {@code stepsDone + 1}：暂停点那一步就是中断点本身，用户这一次的答复把它「走完」了。 传 {@code stepsDone}
   * 原值会让执行器从同一个中断点重来，答复永远到不了下游。
   */
  public Result resume(
      UUID assistantId,
      UUID executionId,
      WorkflowCompiler.Graph graph,
      String answer,
      boolean skip) {
    Optional<WorkflowPause> found = pauses.find(executionId);
    if (found.isEmpty()) {
      return Result.notFoundResult();
    }
    WorkflowPause pause = found.get();
    if (!pause.waiting()) {
      // 已经恢复过 ⇒ 同一份快照不许用第二次：那会让一次执行被算成两次。
      return Result.rejectedResult(List.of("这次执行已经恢复过了，不能重复恢复"));
    }
    if (!pause.assistantId().equals(assistantId)) {
      // 快照属于另一个应用 ⇒ 换一张图去接着跑它，等于把 A 的变量灌进 B。
      return Result.rejectedResult(List.of("这次执行不属于当前应用"));
    }

    WorkflowCompiler.CompileResult compiled = compiler.compile(graph);
    if (!compiled.ok()) {
      return Result.rejectedResult(compiled.errors());
    }
    List<WorkflowCompiler.PlanStep> steps = compiled.plan().steps();
    if (pause.stepsDone() >= steps.size()) {
      return Result.rejectedResult(
          List.of(
              "图改过了：这次执行停在走了 "
                  + pause.stepsDone()
                  + " 步的位置，而当前这张图只有 "
                  + steps.size()
                  + " 步。"
                  + "换一份计划去接着跑会把状态灌进一张陌生的图，所以拒绝。"));
    }
    // ★ 第 stepsDone 步必须仍是快照里那个中断点（#338）：比步数只证明「位置还在」，不证明「那个位置还是
    //   同一个节点」—— 图被改过之后步数相同、节点不同是常有的事，而那样接下去跑等于把答复灌给另一个节点。
    WorkflowCompiler.PlanStep interruptStep = steps.get(pause.stepsDone());
    if (!interruptStep.nodeId().equals(pause.nodeId())) {
      return Result.rejectedResult(
          List.of(
              "图改过了：这次执行停在第 "
                  + pause.stepsDone()
                  + " 步「"
                  + pause.nodeId()
                  + "」上，而当前这张图那一步是「"
                  + interruptStep.nodeId()
                  + "」。换一份计划接着跑会把状态灌进一张陌生的图，所以拒绝。"));
    }

    FlowState state = new FlowState();
    pause.state().forEach((k, v) -> state.write(k, v, KeyUpdate.REPLACE));

    if (skip) {
      if (!"QUESTION_NODE".equals(pause.nodeType())) {
        return Result.rejectedResult(List.of("只有追问节点可以跳过；表单的必填字段要填写后才能继续"));
      }
      try {
        answer = supplement(interruptStep, state);
      } catch (RuntimeException e) {
        return Result.rejectedResult(
            List.of("跳过需要模型补充，但补充失败：" + (e.getMessage() == null ? "模型调用失败" : e.getMessage())));
      }
      if (answer == null || answer.isBlank()) {
        return Result.rejectedResult(List.of("跳过需要模型补充，但模型没有给出可用内容，请手动填写或重试"));
      }
    }

    if ("FORM_NODE".equals(pause.nodeType())) {
      List<String> missing = missingRequiredFields(WorkflowFormSpec.of(interruptStep), answer);
      if (!missing.isEmpty()) {
        return Result.rejectedResult(List.of("请填写必填字段：" + String.join("、", missing)));
      }
    }

    // ★ 把用户这次的回答也灌进去 —— 中断点要的就是它。键名与 QUESTION_NODE 的约定一致（见下）。
    String key = answerKey(pause.nodeType());
    if (key != null && answer != null && !answer.isBlank()) {
      // ★ QUESTION 的前端与表单共用提交通道，交上来的是 {"query":"..."}；
      //   下游 ${query} 要的是一句话，不是整段 JSON —— 这里拆一次，旧客户端交纯文本也照旧放行。
      String value = "QUESTION_NODE".equals(pause.nodeType()) ? questionAnswer(answer) : answer;
      state.write(key, value, KeyUpdate.REPLACE);
      if ("QUESTION_NODE".equals(pause.nodeType())) {
        // ★ 下游要能分辨这句话是谁说的：模型补充不是用户回答，不能在同一变量里冒充。
        state.write("query_source", skip ? "model" : "user", KeyUpdate.REPLACE);
      }
      if ("FORM_NODE".equals(pause.nodeType())) {
        writeFormFields(state, answer);
      }
    }

    Instant began = Instant.now();
    String failReason = null;
    String output = null;
    boolean pausedAgain = false;
    String pausedAt = null;
    String pausedAtType = null;
    WorkflowFormSpec form = null;
    try {
      // ★ +1：暂停点那一步就是中断点本身，用户这一次的答复把它「走完」了。
      //   传 stepsDone 原值会让执行器从同一个中断点重来 ⇒ 立刻又抛一次 WorkflowInterrupted，
      //   答复永远到不了下游（#338：原来那四条测试只覆盖「还没开始跑就被挡下」的路径，
      //   所以这条一直没被发现 —— 恢复一次，图上什么都不会发生，只是又多了一张暂停快照）。
      FlowState finished =
          executor.resumeAndReturn(
              executionId, compiled.plan(), answer, pause.stepsDone() + 1, state);
      // ★ 0.19.1 修复：AI 节点把正文写在 answer，只有 REPLY_NODE 才写 reply。
      //   这里原来只读 reply ⇒ 停在表单、恢复后由 AI 节点收尾的图会"跑成功但输出为空"。
      output = finished.read(ReplyNodeExecutor.REPLY_KEY);
      if (output == null || output.isBlank()) {
        output = finished.read(AiChatNodeExecutor.ANSWER_KEY);
      }
    } catch (WorkflowInterrupted again) {
      // 图里还有第二个人工介入节点 ⇒ 停在新位置，把新快照覆盖上去（同一次执行）。
      pausedAgain = true;
      pausedAt = again.nodeId();
      pausedAtType = again.nodeType();
      if (again.stepsDone() < steps.size()) {
        WorkflowCompiler.PlanStep step = steps.get(again.stepsDone());
        if ("FORM_NODE".equals(step.type())) {
          form = WorkflowFormSpec.of(step);
        }
      }
      pauses.save(
          new WorkflowPause(
              executionId,
              assistantId,
              again.nodeId(),
              again.nodeType(),
              again.stateSnapshot(),
              again.stepsDone(),
              Instant.now(),
              null));
    } catch (RuntimeException ex) {
      failReason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    int elapsedMs = (int) Duration.between(began, Instant.now()).toMillis();
    records.save(
        new WorkflowRecord(
            UUID.randomUUID(),
            assistantId,
            null,
            answer,
            "[]",
            output == null ? "" : output,
            pausedAgain ? "PAUSED" : (failReason == null ? "SUCCEEDED" : "FAILED"),
            failReason,
            elapsedMs,
            began,
            Instant.now()));

    // ★ 只有「跑完了」才标 resumed；「又停了」要留着 waiting 让下一次恢复能继续用它。
    if (!pausedAgain) {
      pauses.save(pause.resumed(Instant.now()));
    }

    return new Result(
        failReason == null && !pausedAgain,
        false,
        failReason == null ? null : List.of(failReason),
        output,
        elapsedMs,
        executionId,
        pausedAgain,
        pausedAt,
        pausedAtType,
        form);
  }

  /**
   * 中断点的回答写进哪个键。
   *
   * <p>★ 两类节点各一个键，且必须是**下游真会读**的那个：{@code QUESTION_NODE} 的下游用 {@code query}
   * （与入口输入同一格，因为「追问」在语义上就是"把问题换成一个更具体的"）；{@code FORM_NODE} 用 {@code form_data}（一组字段，而不是一个问题）。
   *
   * <p>未知类型返回 {@code null} —— 不硬塞一个没人读的键。
   */
  /**
   * 用户跳过追问时，让模型补一句。
   *
   * <p>★ 补出来的内容不是「用户回答」，而是「模型建议」：这条路径只用于 QUESTION_NODE（表单必填字段不允许跳过），
   * 且必须有人工可读的痕迹（回复正文会直接展示它）。模型失败或空内容一律不前进，不能拿占位串糊弄下游。
   */
  private String supplement(WorkflowCompiler.PlanStep step, FlowState state) {
    Object configured =
        step.config() == null ? null : step.config().get(WorkflowNodeKeys.Config.MODEL_ID);
    UUID modelId =
        configured instanceof String text && !text.isBlank()
            ? UUID.fromString(text)
            : chatPort.pickChatModel().orElse(null);
    if (modelId == null) {
      throw new IllegalStateException("当前没有可用的对话模型");
    }
    String question = textOf(state.read(StartNodeExecutor.QUERY_KEY));
    String ask =
        textOf(
            step.config() == null
                ? null
                : step.config().get(WorkflowNodeKeys.Config.REWRITE_PROMPT));
    StringBuilder prompt = new StringBuilder("流程需要用户补充信息，但用户选择跳过。请根据最初的问题给出一个合理的补充回答，只输出补充内容。");
    if (!question.isBlank()) {
      prompt.append("\n最初的问题：").append(question);
    }
    if (!ask.isBlank()) {
      prompt.append("\n追问：").append(ask);
    }
    String output = chatPort.complete(modelId, prompt.toString(), Duration.ofSeconds(30));
    return output == null ? null : output.trim();
  }

  private static String textOf(Object value) {
    return value instanceof String text ? text : "";
  }

  static String questionAnswer(String answer) {
    if (answer == null) {
      return null;
    }
    try {
      JsonNode root = JSON.readTree(answer);
      if (root != null && root.isObject() && root.get("query") != null) {
        return root.get("query").asText();
      }
    } catch (Exception ignored) {
      // 不是 JSON 就是旧客户端交来的一句话，原样用。
    }
    return answer;
  }

  static String answerKey(String nodeType) {
    if ("QUESTION_NODE".equals(nodeType)) {
      return "query";
    }
    if ("FORM_NODE".equals(nodeType)) {
      return "form_data";
    }
    return null;
  }

  /** 单入口图的起点：一次恢复只带一个答案。 */
  static final Set<String> KNOWN_TYPES = Set.of("QUESTION_NODE", "FORM_NODE");

  /** 表单字段的平铺键前缀：{@code form_data.name} 也认这个（见 {@link WorkflowVariables#resolve}）。 */
  static final String FORM_FIELD_PREFIX = "form_data_";

  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * 把表单答案拆成逐字段的平铺键（{@code form_data_<字段>}），整串仍保留在 {@code form_data}。
   *
   * <p>★ 为什么要拆：{@code FlowState} 是平铺的字符串表。只写整串时，画布上「下游用 {@code ${form_data.name}} 取值」这句设计无法成立 ——
   * 复现出来的现象是下游拿到整串 JSON（或占位符原样）。 拆成平铺键后 {@link WorkflowVariables}
   * 才能按点号形式取到值；整串继续留着，给"直接展示整张表单"的用法兼容。
   *
   * <p>★ 解析失败只当"用户填的是一段文本"处理（保留整串、不写子键），不抛 —— 表单节点也允许纯文本填写。
   */
  /**
   * 必填字段在服务端也要校验。
   *
   * <p>★ 前端禁用提交只是体验，不是边界：直接打端点、旧客户端、脚本都会绕过它。这里返回的是字段的 {@code label}，因为用户看到的是表单，不是 JSON key。
   */
  /** QUESTION 只有一个 query 字段：纯文本答复就是它的值，不该按 JSON 表单判空。 */
  private static boolean singleQueryField(List<WorkflowFormSpec.Field> required) {
    return required.size() == 1 && "query".equals(required.get(0).key());
  }

  private static List<String> labels(List<WorkflowFormSpec.Field> required) {
    return required.stream().map(WorkflowFormSpec.Field::label).toList();
  }

  private static List<String> missingRequiredFields(WorkflowFormSpec form, String answer) {
    List<WorkflowFormSpec.Field> required =
        form.fields().stream().filter(WorkflowFormSpec.Field::required).toList();
    if (required.isEmpty()) {
      // 允许「只做一段说明 + 确认」的表单：没有必填字段时，空答案/纯文本答案仍然合法。
      return List.of();
    }
    if (answer == null || answer.isBlank()) {
      return required.stream().map(WorkflowFormSpec.Field::label).toList();
    }
    JsonNode root;
    try {
      root = JSON.readTree(answer);
    } catch (Exception e) {
      return singleQueryField(required) ? List.of() : labels(required);
    }
    if (root == null || !root.isObject()) {
      return singleQueryField(required) ? List.of() : labels(required);
    }
    return required.stream()
        .filter(
            field -> {
              JsonNode value = root.get(field.key());
              return value == null || value.isNull() || value.asText().isBlank();
            })
        .map(WorkflowFormSpec.Field::label)
        .toList();
  }

  private static void writeFormFields(FlowState state, String answer) {
    try {
      JsonNode root = JSON.readTree(answer);
      if (root == null || !root.isObject()) {
        return;
      }
      root.properties()
          .forEach(
              entry -> {
                JsonNode value = entry.getValue();
                if (value != null && value.isValueNode() && !value.isNull()) {
                  state.write(
                      FORM_FIELD_PREFIX + entry.getKey(), value.asString(), KeyUpdate.REPLACE);
                }
              });
    } catch (RuntimeException e) {
      // 不是 JSON（用户填的整段文本）⇒ 只保留整串
    }
  }

  /** 便于测试：把快照读成一份普通 map。 */
  static Map<String, String> snapshotOf(WorkflowPause pause) {
    return pause.state();
  }
}
