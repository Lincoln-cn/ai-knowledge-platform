package cn.lincoln.aiplatform.assistant.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.lincoln.aiplatform.assistant.domain.WorkflowNodeExecutionRecord;
import cn.lincoln.aiplatform.assistant.domain.WorkflowNodeExecutionRepository;
import cn.lincoln.aiplatform.assistant.domain.WorkflowPause;
import cn.lincoln.aiplatform.assistant.domain.WorkflowPauseRepository;
import cn.lincoln.aiplatform.assistant.domain.WorkflowRecordRepository;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 恢复端点的前置条件。
 *
 * <p>★ 这一批测的全是「**还没开始跑**就被挡下」的路径 —— 它们比「跑通了」更重要： 恢复一旦跑错，是把上一次的变量表灌进一次新的执行，而用户看到的只是一次「有点怪的运行」。
 *
 * <p>三条前置条件各自能独立拦住一次恢复，所以每一条都要有一个**只会被它拦住**的用例。
 */
class WorkflowResumeServiceTest {

  private final WorkflowPauseRepository pauses = mock(WorkflowPauseRepository.class);
  private final WorkflowRecordRepository records = mock(WorkflowRecordRepository.class);
  private final WorkflowNodeExecutionRepository nodeRecords =
      mock(WorkflowNodeExecutionRepository.class);
  private final LinearWorkflowExecutor executor = mock(LinearWorkflowExecutor.class);
  private final ChatPort chatPort = mock(ChatPort.class);
  private WorkflowResumeService service;

  private final UUID assistantId = UUID.randomUUID();
  private final UUID executionId = UUID.randomUUID();

  private final NodeTypeCatalog catalog =
      new NodeTypeCatalog(tools.jackson.databind.json.JsonMapper.builder().build());

  @BeforeEach
  void setUp() {
    service = new WorkflowResumeService(pauses, records, executor, catalog, chatPort);
  }

  /** 前置条件一：快照不存在。 */
  @Test
  void missingPauseIsNotFoundAndNeverRunsAnything() {
    when(pauses.find(executionId)).thenReturn(Optional.empty());

    WorkflowResumeService.Result result = service.resume(assistantId, executionId, null, "答复");

    assertThat(result.notFound()).as("快照不存在要让调用方知道「刷新一下」，不是「图有问题」").isTrue();
    assertThat(result.ok()).isFalse();
    verify(executor, never()).resumeAndReturn(any(), any(), anyString(), any(Integer.class), any());
  }

  /** 前置条件二：同一份快照恢复两次。 */
  @Test
  void alreadyResumedPauseIsRejected() {
    WorkflowPause done = pause(Instant.now());
    when(pauses.find(executionId)).thenReturn(Optional.of(done));

    WorkflowResumeService.Result result = service.resume(assistantId, executionId, null, "答复");

    assertThat(result.notFound()).as("已恢复过不是「不存在」").isFalse();
    assertThat(result.ok()).isFalse();
    assertThat(result.errors()).anyMatch(e -> e.contains("恢复过"));
    verify(executor, never()).resumeAndReturn(any(), any(), anyString(), any(Integer.class), any());
  }

  /** ★ 前置条件三的前半：A 的快照不能被灌进 B。 */
  @Test
  void pauseOfAnotherAssistantIsRejected() {
    when(pauses.find(executionId)).thenReturn(Optional.of(pause(null)));

    WorkflowResumeService.Result result =
        service.resume(UUID.randomUUID(), executionId, emptyGraph(), "答复");

    assertThat(result.ok()).isFalse();
    assertThat(result.errors()).anyMatch(e -> e.contains("不属于当前应用"));
    verify(executor, never()).resumeAndReturn(any(), any(), anyString(), any(Integer.class), any());
  }

  /** 前置条件三的后半：图被改短了，暂停点已经不存在。 */
  @Test
  void shorterGraphIsRejected() {
    // stepsDone 比新图能提供的位置还大 ⇒ 第 N 步已经不存在。
    when(pauses.find(executionId)).thenReturn(Optional.of(pause(null, 9)));

    WorkflowResumeService.Result result =
        service.resume(assistantId, executionId, emptyGraph(), "答复");

    assertThat(result.ok()).isFalse();
    assertThat(result.errors()).as("空图编译不过，也要给出可读理由（不是静默失败）").isNotEmpty();
    verify(executor, never()).resumeAndReturn(any(), any(), anyString(), any(Integer.class), any());
  }

  /**
   * 成功路径：答复写回 state，且**从中断点的下一步**接着跑 —— 不是从中断点本身重来。
   *
   * <p>★ 这条测试在修 {@code #338} 之前是红的：{@code resume} 把 {@code pause.stepsDone()} 直接当恢复点 传下去，而第 {@code
   * stepsDone} 步正是那个中断点本身 ⇒ 一进恢复就再抛一次 {@code WorkflowInterrupted}， {@code
   * pausedAgain=true}，答复永远走不到下游。原来那四条只测「还没开始跑就被挡下」，没有一条走到这里。
   *
   * <p>★ 用真执行器而不是 mock：这条要钉的正是「服务传给执行器的恢复点对不对」，mock 掉执行器就只剩 断言实现细节，看不出整条链会不会原地打转。
   */
  @Test
  void resumeStartsAfterTheInterruptAndFinishesTheGraph() {
    LinearWorkflowExecutor real =
        new LinearWorkflowExecutor(
            nodeRecords, List.of(new StartNodeExecutor(), new ReplyNodeExecutor()));
    WorkflowResumeService resuming =
        new WorkflowResumeService(pauses, records, real, catalog, chatPort);
    when(pauses.find(executionId)).thenReturn(Optional.of(pause(null)));

    WorkflowResumeService.Result result =
        resuming.resume(assistantId, executionId, graphWithQuestion(), "住宿标准是多少");

    assertThat(result.pausedAgain()).as("答复之后应该从中断点的下一步接着跑，而不是原地又停一次（#338 的 off-by-one）").isFalse();
    assertThat(result.ok()).as("这张图跑得完 ⇒ ok").isTrue();
    assertThat(result.finalOutput()).as("REPLY_NODE 写进 state 的 reply 要成为最终输出").isEqualTo("已为你整理如下");

    ArgumentCaptor<WorkflowNodeExecutionRecord> saved =
        ArgumentCaptor.forClass(WorkflowNodeExecutionRecord.class);
    verify(nodeRecords, times(1)).save(saved.capture());
    assertThat(saved.getValue().nodeType())
        .as("只该跑 REPLY 这一步：START 在暂停前已经跑完，QUESTION 由用户这回的答复完成")
        .isEqualTo("REPLY_NODE");
  }

  /**
   * 现状钉子：{@code FORM_NODE} 续跑时，用户提交的表单内容**整段字符串**写进 {@code form_data}。
   *
   * <p>★ 为什么这条值得钉住：{@link FlowState} 是平铺的 {@code Map<String,String>}，没有点号路径解析；而 {@code
   * WorkflowResumeService#answerKey} 只按节点类型给出一个键名（{@code form_data}）。所以一次提交 <code>
   * {"name":"张三","days":3}</code> 之后，下游看到的是**这一整串 JSON 文本**，不是 {@code form_data.name}
   * 这类按字段拆开的键。断言逐字相等，就是为了让「有人把 form_data 改成按字段解构」这件事在测试里立刻变红。
   */
  @Test
  void formAnswerIsWrittenToFormDataAsTheWholeSubmittedString() {
    String submitted = "{\"name\":\"张三\",\"days\":3}";
    when(pauses.find(executionId))
        .thenReturn(Optional.of(pause(null, 1, "n-form", "FORM_NODE", Map.of())));

    FlowState resumed = captureStateHandedToExecutor(graphWithForm(), submitted);

    assertThat(resumed.read("form_data")).as("整串仍然保留：直接展示整张表单的用法要能拿到原文").isEqualTo(submitted);
    assertThat(resumed.read("form_data_name"))
        .as("逐字段平铺写：下游 ${form_data.name} 靠它解析（FlowState 是平铺的字符串表）")
        .isEqualTo("张三");
    assertThat(resumed.read("form_data_days")).isEqualTo("3");
  }

  /** 必填字段为空时，恢复端点在开跑前就拒绝；否则空表单会一路灌进 AI 节点。 */
  @Test
  void emptyRequiredFormFieldIsRejectedBeforeRunning() {
    when(pauses.find(executionId))
        .thenReturn(Optional.of(pause(null, 1, "n-form", "FORM_NODE", Map.of())));

    WorkflowResumeService.Result result =
        service.resume(assistantId, executionId, graphWithRequiredForm(), "{}");

    assertThat(result.ok()).isFalse();
    assertThat(result.errors()).anyMatch(e -> e.contains("你的问题"));
    verify(executor, never()).resumeAndReturn(any(), any(), anyString(), any(Integer.class), any());
  }

  /** 填了必填字段就放行，并把它平铺成 form_data_<key>。 */
  @Test
  void filledRequiredFormFieldStillResumes() {
    when(pauses.find(executionId))
        .thenReturn(Optional.of(pause(null, 1, "n-form", "FORM_NODE", Map.of())));

    FlowState resumed =
        captureStateHandedToExecutor(graphWithRequiredForm(), "{\"question\":\"住宿标准是多少\"}");

    assertThat(resumed.read("form_data_question")).isEqualTo("住宿标准是多少");
  }

  /** QUESTION 与表单共用提交通道：{"query":"..."} 要先拆成一句话再写 state。 */
  @Test
  void questionJsonAnswerIsUnwrappedBeforeWrite() {
    when(pauses.find(executionId))
        .thenReturn(Optional.of(pause(null, 1, "n-ask", "QUESTION_NODE", Map.of("query", "旧问题"))));

    FlowState resumed =
        captureStateHandedToExecutor(graphWithQuestion(), "{\"query\":\"住宿标准是多少\"}");

    assertThat(resumed.read("query")).as("下游 ${query} 拿到的必须是一句话，不是整段 JSON").isEqualTo("住宿标准是多少");
  }

  /** 表单答复不是 JSON（用户填了一段文本）⇒ 只保留整串，不写子键，也不抛。 */
  @Test
  void aNonJsonFormAnswerOnlyKeepsTheWholeString() {
    when(pauses.find(executionId))
        .thenReturn(Optional.of(pause(null, 1, "n-form", "FORM_NODE", Map.of())));

    FlowState resumed = captureStateHandedToExecutor(graphWithForm(), "这是一段普通文字");

    assertThat(resumed.read("form_data")).isEqualTo("这是一段普通文字");
    assertThat(resumed.asMap()).containsOnlyKeys("form_data");
  }

  /**
   * 现状钉子：{@code QUESTION_NODE} 续跑时，这次的答复**覆盖**上一次的 {@code query}，旧值不残留。
   *
   * <p>★ 与表单那条的区别：{@code query} 在暂停快照里已经有一个旧值（原问题），续跑是 {@code KeyUpdate.REPLACE} 语义 —— 若被改成 {@code
   * APPEND}，这里断言到的会是「旧问题」+「新答复」的拼接。
   */
  @Test
  void questionAnswerReplacesTheOldQueryOnResume() {
    String previous = "原来的问题";
    String submitted = "住宿标准是多少";
    when(pauses.find(executionId))
        .thenReturn(
            Optional.of(pause(null, 1, "n-ask", "QUESTION_NODE", Map.of("query", previous))));

    FlowState resumed = captureStateHandedToExecutor(graphWithQuestion(), submitted);

    assertThat(resumed.read("query")).as("续跑应把 query 换成这次答复，而不是与旧值拼接").isEqualTo(submitted);
    assertThat(resumed.asMap()).as("旧值不残留：整张变量表里不再出现上一次的问题").doesNotContainValue(previous);
  }

  /**
   * 走完 {@code resume} 的前置条件与状态装配，并把交给执行器的那份 {@link FlowState} 捉出来。
   *
   * <p>★ 用 mock 执行器是为了在「服务 → 执行器」这个边界上取样本：{@code resume} 不返回装配后的状态
   * （成功时只把**原快照**标记成已恢复，最终状态不回存），直接断言服务交出去的那份 map 才钉得准。
   */
  /** 跳过只对追问开放：表单的必填字段不能靠 skip 绕过。 */
  @Test
  void formNodeCannotBeSkipped() {
    when(pauses.find(executionId))
        .thenReturn(Optional.of(pause(null, 1, "n-form", "FORM_NODE", Map.of())));

    WorkflowResumeService.Result result =
        service.resume(assistantId, executionId, graphWithRequiredForm(), "{}", true);

    assertThat(result.ok()).isFalse();
    assertThat(result.errors()).anyMatch(e -> e.contains("只有追问节点可以跳过"));
    verify(executor, never()).resumeAndReturn(any(), any(), anyString(), anyInt(), any());
    verify(chatPort, never()).complete(any(), anyString(), any());
  }

  /** 跳过追问时，模型补出来的内容要写进 query 并继续跑。 */
  @Test
  void skippedQuestionUsesModelSupplementAsTheAnswer() {
    when(pauses.find(executionId)).thenReturn(Optional.of(pause(null)));
    UUID modelId = UUID.randomUUID();
    when(chatPort.pickChatModel()).thenReturn(Optional.of(modelId));
    when(chatPort.complete(any(), anyString(), any())).thenReturn("按 500 元/晚的差旅标准执行");

    FlowState resumed = captureStateHandedToExecutorWithSkip(graphWithQuestion(), "{}", true);

    assertThat(resumed.read("query")).isEqualTo("按 500 元/晚的差旅标准执行");
    assertThat(resumed.read("query_source")).as("下游要能分辨这是模型补充，不是用户回答").isEqualTo("model");
    verify(chatPort).pickChatModel();
    verify(chatPort).complete(any(), anyString(), any());
  }

  private FlowState captureStateHandedToExecutorWithSkip(
      WorkflowCompiler.Graph graph, String answer, boolean skip) {
    when(executor.resumeAndReturn(any(), any(), anyString(), anyInt(), any()))
        .thenAnswer(invocation -> invocation.getArgument(4));

    WorkflowResumeService.Result result =
        service.resume(assistantId, executionId, graph, answer, skip);
    assertThat(result.pausedAgain()).isFalse();

    ArgumentCaptor<FlowState> state = ArgumentCaptor.forClass(FlowState.class);
    verify(executor).resumeAndReturn(any(), any(), anyString(), anyInt(), state.capture());
    return state.getValue();
  }

  private FlowState captureStateHandedToExecutor(WorkflowCompiler.Graph graph, String answer) {
    when(executor.resumeAndReturn(any(), any(), anyString(), anyInt(), any()))
        .thenAnswer(invocation -> invocation.getArgument(4));

    WorkflowResumeService.Result result = service.resume(assistantId, executionId, graph, answer);
    assertThat(result.pausedAgain()).as("这张图没有第二个人工介入节点 ⇒ 不该再停一次").isFalse();

    ArgumentCaptor<FlowState> state = ArgumentCaptor.forClass(FlowState.class);
    verify(executor).resumeAndReturn(any(), any(), anyString(), anyInt(), state.capture());
    return state.getValue();
  }

  /** 开始 → 表单 → 回复：暂停点是中间那一步（START 已跑完，所以 stepsDone=1）。 */
  private WorkflowCompiler.Graph graphWithForm() {
    return new WorkflowCompiler.Graph(
        List.of(
            new WorkflowCompiler.Node("n-start", "START_NODE"),
            new WorkflowCompiler.Node("n-form", "FORM_NODE"),
            new WorkflowCompiler.Node(
                "n-reply", "REPLY_NODE", Map.of("config", Map.of("content", "已收到")))),
        List.of(
            new WorkflowCompiler.Edge("n-start", "n-form", null),
            new WorkflowCompiler.Edge("n-form", "n-reply", null)));
  }

  /** 开始 → 表单（含一个必填字段）→ 回复。 */
  private WorkflowCompiler.Graph graphWithRequiredForm() {
    return new WorkflowCompiler.Graph(
        List.of(
            new WorkflowCompiler.Node("n-start", "START_NODE"),
            new WorkflowCompiler.Node(
                "n-form",
                "FORM_NODE",
                Map.of(),
                Map.of(
                    "formFields",
                    List.of(
                        Map.of(
                            "key", "question",
                            "label", "你的问题",
                            "type", "text",
                            "required", true)))),
            new WorkflowCompiler.Node(
                "n-reply", "REPLY_NODE", Map.of("config", Map.of("content", "已收到")))),
        List.of(
            new WorkflowCompiler.Edge("n-start", "n-form", null),
            new WorkflowCompiler.Edge("n-form", "n-reply", null)));
  }

  /** 开始 → 追问 → 回复：暂停点是中间那一步（START 已跑完，所以 stepsDone=1）。 */
  private WorkflowCompiler.Graph graphWithQuestion() {
    return new WorkflowCompiler.Graph(
        List.of(
            new WorkflowCompiler.Node("n-start", "START_NODE"),
            new WorkflowCompiler.Node("n-ask", "QUESTION_NODE"),
            new WorkflowCompiler.Node(
                "n-reply", "REPLY_NODE", Map.of("config", Map.of("content", "已为你整理如下")))),
        List.of(
            new WorkflowCompiler.Edge("n-start", "n-ask", null),
            new WorkflowCompiler.Edge("n-ask", "n-reply", null)));
  }

  private WorkflowPause pause(Instant resumedAt) {
    return pause(resumedAt, 1);
  }

  private WorkflowPause pause(Instant resumedAt, int stepsDone) {
    return pause(resumedAt, stepsDone, "n-ask", "QUESTION_NODE", Map.of("query", "原来的问题"));
  }

  private WorkflowPause pause(
      Instant resumedAt, int stepsDone, String nodeId, String nodeType, Map<String, String> state) {
    return new WorkflowPause(
        executionId,
        assistantId,
        nodeId,
        nodeType,
        state,
        stepsDone,
        Instant.now().minusSeconds(60),
        resumedAt);
  }

  /** 没有任何节点的合法图：只用来让「图改过」那条判据有机会比大小。 */
  private WorkflowCompiler.Graph emptyGraph() {
    return new WorkflowCompiler.Graph(List.of(), List.of());
  }
}
