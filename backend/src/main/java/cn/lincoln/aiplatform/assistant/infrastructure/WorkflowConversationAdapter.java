package cn.lincoln.aiplatform.assistant.infrastructure;

import cn.lincoln.aiplatform.assistant.application.NodeTypeCatalog;
import cn.lincoln.aiplatform.assistant.application.WorkflowCompiler;
import cn.lincoln.aiplatform.assistant.application.WorkflowFormSpec;
import cn.lincoln.aiplatform.assistant.application.WorkflowResumeService;
import cn.lincoln.aiplatform.assistant.application.WorkflowRunRecorder;
import cn.lincoln.aiplatform.assistant.domain.AssistantRepository;
import cn.lincoln.aiplatform.assistant.domain.WorkflowVersion;
import cn.lincoln.aiplatform.assistant.domain.WorkflowVersionRepository;
import cn.lincoln.aiplatform.platform.access.AccessScopePort;
import cn.lincoln.aiplatform.platform.workflow.WorkflowConversationPort;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link WorkflowConversationPort} 的实现：只跑<strong>已发布</strong>版本，不跑草稿。
 *
 * <p>★ 真实对话与「试用」的差别就在这一句：试用跑画布上还没发布的图；对话里的用户 只能看到发布过的东西。两条路共用 {@link WorkflowRunRecorder} / {@link
 * WorkflowResumeService}， 免得状态判定分叉。
 */
@Component
public class WorkflowConversationAdapter implements WorkflowConversationPort {

  private static final Logger log = LoggerFactory.getLogger(WorkflowConversationAdapter.class);

  private final AssistantRepository assistants;
  private final WorkflowVersionRepository versions;
  private final AccessScopePort accessScope;
  private final NodeTypeCatalog catalog;
  private final WorkflowRunRecorder recorder;
  private final WorkflowResumeService resumeService;
  private final ObjectMapper json;

  public WorkflowConversationAdapter(
      AssistantRepository assistants,
      WorkflowVersionRepository versions,
      AccessScopePort accessScope,
      NodeTypeCatalog catalog,
      WorkflowRunRecorder recorder,
      WorkflowResumeService resumeService,
      ObjectMapper json) {
    this.assistants = assistants;
    this.versions = versions;
    this.accessScope = accessScope;
    this.catalog = catalog;
    this.recorder = recorder;
    this.resumeService = resumeService;
    this.json = json;
  }

  @Override
  public Execution run(UUID appId, UUID conversationId, String input) {
    if (appId == null || assistants.findById(appId).filter(accessScope::canSee).isEmpty()) {
      return new Execution(false, "应用不存在或当前身份看不见", null, false, null, null, null);
    }
    Optional<WorkflowVersion> published = versions.history(appId).stream().findFirst();
    if (published.isEmpty()) {
      return new Execution(false, "这个应用还没有发布过，先用「试用」验证后再发布", null, false, null, null, null);
    }
    Parsed parsed = compile(published.get());
    if (parsed.error() != null) {
      return new Execution(false, parsed.error(), null, false, null, null, null);
    }
    WorkflowRunRecorder.Outcome outcome =
        recorder.run(appId, parsed.plan(), input == null ? "" : input, conversationId, "MANUAL");
    if (!outcome.ok() && !outcome.paused()) {
      return new Execution(
          false, outcome.failReason(), null, false, outcome.executionId(), null, null);
    }
    WorkflowFormSpec spec = outcome.paused() ? formOf(parsed.plan(), outcome.pauseNodeId()) : null;
    return new Execution(
        outcome.ok(),
        null,
        outcome.output(),
        outcome.paused(),
        outcome.executionId(),
        form(spec),
        outcome.pauseNodeType());
  }

  @Override
  public Execution resume(UUID appId, UUID executionId, String answer, boolean skip) {
    if (appId == null || assistants.findById(appId).filter(accessScope::canSee).isEmpty()) {
      return new Execution(false, "应用不存在或当前身份看不见", null, false, executionId, null, null);
    }
    Optional<WorkflowVersion> published = versions.history(appId).stream().findFirst();
    if (published.isEmpty()) {
      return new Execution(false, "这个应用还没有发布过，无法恢复", null, false, executionId, null, null);
    }
    Parsed parsed = compile(published.get());
    if (parsed.error() != null) {
      return new Execution(false, parsed.error(), null, false, executionId, null, null);
    }
    WorkflowResumeService.Result result =
        resumeService.resume(appId, executionId, parsed.graph(), answer, skip);
    if (result.notFound()) {
      return new Execution(false, "这次执行已经不存在了，或者已经被恢复过", null, false, executionId, null, null);
    }
    if (!result.ok() && !result.pausedAgain()) {
      return new Execution(
          false,
          result.errors() == null ? "恢复失败" : String.join("；", result.errors()),
          null,
          false,
          executionId,
          null,
          null);
    }
    WorkflowFormSpec spec =
        result.pausedAgain() ? formOf(parsed.plan(), result.pausedAtNode()) : null;
    return new Execution(
        result.ok(),
        null,
        result.finalOutput(),
        result.pausedAgain(),
        executionId,
        form(spec),
        result.pausedAtType());
  }

  private Parsed compile(WorkflowVersion row) {
    WorkflowCompiler.Graph graph;
    try {
      graph = json.readValue(row.graph(), WorkflowCompiler.Graph.class);
    } catch (RuntimeException broken) {
      log.warn(
          "已发布工作流图读不出来（app={}，version={}）：{}",
          row.assistantId(),
          row.version(),
          broken.getMessage());
      return Parsed.failed("图读不出来：" + broken.getMessage());
    }
    WorkflowCompiler.CompileResult compiled = new WorkflowCompiler(catalog).compile(graph);
    if (!compiled.ok()) {
      return Parsed.failed("已发布版本的图编译不过：" + String.join("；", compiled.errors()));
    }
    return new Parsed(graph, compiled.plan(), null);
  }

  private record Parsed(
      WorkflowCompiler.Graph graph, WorkflowCompiler.ExecutionPlan plan, String error) {
    static Parsed failed(String error) {
      return new Parsed(null, null, error);
    }
  }

  private static WorkflowFormSpec formOf(WorkflowCompiler.ExecutionPlan plan, String nodeId) {
    if (nodeId == null) {
      return null;
    }
    return plan.steps().stream()
        .filter(step -> nodeId.equals(step.nodeId()))
        .findFirst()
        .map(WorkflowFormSpec::of)
        .orElse(null);
  }

  private static Form form(WorkflowFormSpec spec) {
    if (spec == null) {
      return null;
    }
    String guide =
        spec.contentType() == null
            ? ""
            : spec.contentType().replace("{{form}}", " ").replaceAll("\\s{2,}", " ").strip();
    return new Form(
        spec.nodeId(),
        "需要你补充信息",
        guide.isBlank() ? "这是一张由流程表单节点生成的表单，提交后会从当前步骤继续。" : guide,
        spec.fields().stream()
            .map(
                f ->
                    new Form.Field(
                        f.key(), f.label(), f.type(), f.required(), f.placeholder(), f.options()))
            .toList());
  }
}
