package cn.lincoln.aiplatform.assistant.application;

import cn.lincoln.aiplatform.platform.model.ChatPort;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code AI_CHAT_NODE}：把「检索结果 + 用户问题」交给模型，产出一段回答。
 *
 * <p>★ <strong>这是 0.7.1 补的那个洞。</strong> {@code LinearWorkflowExecutor.SUPPORTED_TYPES} 从 0.7.0 起就写着
 * 四个类型（{@code START_NODE} / {@code SEARCH_DATASET_NODE} / {@code AI_CHAT_NODE} / {@code
 * REPLY_NODE}）， 而 {@code NodeExecutor} 的实现只有三个 —— 于是带 AI 对话节点的图**能通过发布校验、点试用必炸** （{@code
 * registry.get("AI_CHAT_NODE")} 拿不到执行器）。发布校验读的就是这个集合，所以集合里写了谁就必须真有谁。
 *
 * <p>★ <strong>为什么直接用 {@link ChatPort} 而不是走对话链路（{@code ChatService}）</strong>：{@code ChatPort} 在
 * {@code platform.model} 下，{@code assistant} 本来就能依赖它；而 {@code conversation} 是另一条模块边界， {@code
 * assistant → conversation} 的依赖会让 {@code ModuleBoundaryTest} 红（{@code #293} 栽过一次：为了省一个端口，
 * 后来不得不把实现类开成 {@code @NamedInterface}）。编排节点要的是「一次补全」，不是「一个会话」—— 会话、附件、引用卡片这些都不属于一张流程图的节点。
 *
 * <p>★ <strong>检索结果缺席时不报错，而是当成「没有资料的回答」</strong>：{@code SEARCH_DATASET_NODE} 可能因为
 * 知识库为空、阈值太高、或者压根没连前端就返回空。这种情况下用户要的是「模型照问题回答并说明没找到资料」， 而不是一个把整张图打断的异常。真正的失败（模型未配置、调用超时）才抛出去。
 */
@Component
public class AiChatNodeExecutor implements NodeExecutor {

  private static final Logger log = LoggerFactory.getLogger(AiChatNodeExecutor.class);

  /** 本节点写进流程状态的键：模型产出的回答。 */
  public static final String ANSWER_KEY = WorkflowNodeKeys.Output.ANSWER;

  /** 节点的 {@code properties.config} 里读模型 id 的键。 */
  static final String CONFIG_MODEL_ID = WorkflowNodeKeys.Config.MODEL_ID;

  /** 节点的 {@code properties.config} 里读采样参数的键（{@code #371} 第 135 条）。 */
  static final String CONFIG_MODEL_PARAMS = WorkflowNodeKeys.Config.MODEL_PARAMS;

  /** 画布「提示词」框。旧图里是 `{{知识库检索.data}}` 那套模板，不解析；新图写 `${...}` 才生效。 */
  static final String CONFIG_PROMPT = "prompt";

  /** 画布「角色设定」框；非空时放在提示词最前面，作为一次补全的约束。 */
  static final String CONFIG_ROLE_PROMPT = "rolePrompt";

  /** 旧画布默认值。它用的是旧变量语法 {@code {{...}}}，后端从未解析过；把它当「没配」处理， 才能让升级前保存的图继续走原来的默认提示词，而不是把一串花括号发给模型。 */
  static final String LEGACY_DEFAULT_PROMPT = "已知信息：\n{{知识库检索.data}}\n问题：\n{{开始.question}}";

  /** 一次补全的上限。与对话链路的口径一致，慢于此值多半是上游不可达。 */
  static final Duration TIMEOUT = Duration.ofSeconds(60);

  private final ChatPort chatPort;

  public AiChatNodeExecutor(ChatPort chatPort) {
    this.chatPort = chatPort;
  }

  @Override
  public String type() {
    return "AI_CHAT_NODE";
  }

  @Override
  public void execute(WorkflowNodeContext context) {
    String question = context.input() == null ? "" : context.input().trim();
    if (question.isEmpty()) {
      throw new IllegalStateException("AI 对话节点没有拿到问题：START_NODE 之前没跑，或者这次执行没有输入");
    }

    String retrieval = Optional.ofNullable(retrievalText(context)).orElse("");

    UUID modelId = modelIdOf(context.nodeConfig());
    String prompt = promptOf(context, question, retrieval);

    Map<String, Object> modelParams = modelParamsOf(context.nodeConfig());
    log.debug(
        "#workflow AI 对话节点开始：model={} 检索资料长度={} 采样参数={}", modelId, retrieval.length(), modelParams);
    // ★ 没配参数就走原来的三参：多绕一层只会让"没配参数"也变成一条需要验证的路径，
    //   而这一批要证明的是"配了参数真的会传下去"（判据在 ModelParamUpstreamTest）。
    String answer =
        modelParams.isEmpty()
            ? chatPort.complete(modelId, prompt, TIMEOUT)
            : chatPort.complete(modelId, prompt, modelParams, TIMEOUT);
    if (answer == null || answer.isBlank()) {
      // 空回答是"上游返回了 200 但没有正文"，与"调用失败"不是一回事，但在流程里后果一样（用户看不到任何东西）。
      throw new IllegalStateException("AI 对话节点拿到了空回答：模型 " + modelId + " 返回了空正文");
    }

    context.state().write(ANSWER_KEY, answer, KeyUpdate.REPLACE);
  }

  /**
   * 这次真正发给模型的提示词。
   *
   * <p>★ 三档，顺序不能反：
   *
   * <ol>
   *   <li>画布提示词为空、或还是旧默认模板 ⇒ 走 {@link #buildPrompt}，与老图逐字一致；
   *   <li>画布提示词含 {@code ${...}} ⇒ 用流程状态渲染（表单字段就是 {@code ${form_data.xxx}}）；
   *   <li>角色设定非空 ⇒ 放在最前面。它是"怎么答"，不是"答什么"。
   * </ol>
   *
   * <p>★ 渲染后仍残留 {@code ${...}} 时<strong>直接报错</strong>：把占位符原样发给模型，用户会看到一段 莫名其妙的回答，且失败点离"变量名写错"很远。
   */
  static String promptOf(WorkflowNodeContext context, String question, String retrieval) {
    Map<String, Object> config = context.nodeConfig();
    String configured = text(config.get(CONFIG_PROMPT));
    String prompt;
    if (configured == null || LEGACY_DEFAULT_PROMPT.equals(configured)) {
      prompt = buildPrompt(question, retrieval);
    } else {
      prompt = WorkflowVariables.render(configured, context.state());
      java.util.regex.Matcher unresolved =
          java.util.regex.Pattern.compile("\\$\\{[^{}]+}").matcher(prompt);
      if (unresolved.find()) {
        throw new IllegalStateException(
            "AI 对话节点的提示词里有没解析到的变量：" + unresolved.group() + "（检查字段名是否与上游节点输出一致）");
      }
    }
    String role = text(config.get(CONFIG_ROLE_PROMPT));
    return role == null ? prompt : "角色设定：\n" + role + "\n\n" + prompt;
  }

  private static String text(Object value) {
    if (value == null) {
      return null;
    }
    String text = String.valueOf(value).trim();
    return text.isEmpty() ? null : text;
  }

  /**
   * 取这段对话要用的资料正文。
   *
   * <p>★ 顺序是 <b>{@code rerank_result} 优先、{@code retrieval_result} 兜底</b>：
   * 图里接了重排节点时，用户要的是重排后的顺序（重排改变的是"哪几条排最前面"，而这里恰好按顺序拼进提示词）， 读回原序等于让重排白跑一次 ——
   * 那种"跑成功了但没影响任何东西"正是本项目最难发现的形状。
   *
   * <p>没接重排节点时 {@code rerank_result} 不存在，行为与以前逐字一样。
   */
  private static String retrievalText(WorkflowNodeContext context) {
    String reranked = context.state().read(RerankerNodeExecutor.RESULT_KEY);
    if (reranked != null && !reranked.isBlank()) {
      return reranked;
    }
    return context.state().read(SearchDatasetNodeExecutor.RESULT_KEY);
  }

  /**
   * 从节点配置里取模型 id。
   *
   * <p>★ 配了就用配的，没配就取平台默认（{@link ChatPort#pickChatModel()}）。这条取舍的理由： 编排节点的 {@code modelId}
   * 在画布上是**可选**的（{@code base-node} 那边展示的是"AI 模型·某模型" 这种提示文案），把一个可选字段做成必填会让所有老图在升级后突然不能跑。
   */
  /**
   * 读这次调用要用的采样参数值。
   *
   * <p>★ 形状不对（不是对象）时<strong>报错</strong>而不是当空：参数这一块的失败模式是"填了不生效"， 而"静默忽略一个填错的形状"正是那条路的第一步。
   *
   * <p>★ 键名不做归一：归一（{@code topP → top_p}）发生在 {@code ModelParamSchema.split}，只在真正拼请求体那一处做一次 ——
   * 在这里顺手归一会让"到了上游才发现的拼写错误"在更早的地方被悄悄修好，反而查不出是界面写错了。
   */
  static Map<String, Object> modelParamsOf(Map<String, Object> config) {
    Object raw = config == null ? null : config.get(CONFIG_MODEL_PARAMS);
    if (raw == null) {
      return Map.of();
    }
    if (!(raw instanceof Map<?, ?> map)) {
      throw new IllegalStateException(
          "AI 对话节点的模型参数形状不对：要一个对象（如 {\"temperature\": 0.3}），实际是 " + raw.getClass().getSimpleName());
    }
    Map<String, Object> values = new LinkedHashMap<>();
    map.forEach(
        (key, value) -> {
          if (key != null && !String.valueOf(key).isBlank()) {
            values.put(String.valueOf(key), value);
          }
        });
    return values;
  }

  private UUID modelIdOf(Map<String, Object> config) {
    Object raw = config == null ? null : config.get(CONFIG_MODEL_ID);
    if (raw instanceof String text && !text.isBlank()) {
      try {
        return UUID.fromString(text);
      } catch (IllegalArgumentException ignored) {
        // 落回默认模型：画布上存过名字（不是 id）的历史数据不该让整张图跑不动。
        log.warn("#workflow AI 对话节点的 modelId 不是合法 UUID（{}），改用平台默认模型", text);
      }
    }
    return chatPort
        .pickChatModel()
        .orElseThrow(() -> new IllegalStateException("AI 对话节点没有可用模型：既没在节点上配，平台也没有默认对话模型"));
  }

  /**
   * 拼提示词。
   *
   * <p>资料为空时**不**写「以下是没有资料的资料：」这种空段，直接把问题交给模型 —— 否则模型会对着一个空的"参考资料"标题编内容，那正是幻觉最常见的来源。
   */
  static String buildPrompt(String question, String retrieval) {
    if (retrieval == null || retrieval.isBlank()) {
      return "请回答下面的问题。没有提供参考资料，如果无法确定，请直接说明。\n\n问题：" + question;
    }
    return "请依据下面的参考资料回答问题。资料里没有的内容不要编造；如果资料不足以回答，请直接说明。\n\n"
        + "参考资料：\n"
        + retrieval
        + "\n\n问题："
        + question;
  }
}
