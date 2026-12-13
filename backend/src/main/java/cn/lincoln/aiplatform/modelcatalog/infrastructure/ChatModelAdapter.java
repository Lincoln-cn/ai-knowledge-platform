package cn.lincoln.aiplatform.modelcatalog.infrastructure;

import cn.lincoln.aiplatform.modelcatalog.domain.Model;
import cn.lincoln.aiplatform.modelcatalog.domain.ModelKind;
import cn.lincoln.aiplatform.modelcatalog.domain.ModelRepository;
import cn.lincoln.aiplatform.modelcatalog.domain.ModelStatus;
import cn.lincoln.aiplatform.modelcatalog.domain.ResolvedUpstream;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.model.ChatMessage;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.LoopReply;
import cn.lincoln.aiplatform.platform.model.SubagentChatPort;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 对话模型端口的实现（第 12 周 · 0.4.0）—— 走 OpenAI 兼容的上游 {@code /chat/completions}。
 *
 * <p>与 {@code UpstreamEmbeddingAdapter} 同一条边界：<strong>解密 API key 是这里的职责</strong>，
 * 业务模块拿不到也不该拿到明文。差别只有一处 —— 向量模型是"知识库上绑好的"， 而对话模型现在<strong>没有绑定方</strong>（应用配置是第 15
 * 周），所以这里要负责"挑一个可用的"。
 *
 * <h3>挑模型的规则（以及为什么是它）</h3>
 *
 * <p>{@link #pickChatModel()} 取<strong>第一个已加载的对话模型</strong>（按仓储返回顺序）。
 * 这条规则的价值不在于"选得好"，而在于<strong>确定</strong>：同一个库上重复跑，挑到的是同一个 —— 否则"昨天能查、今天降级了"会变成一件查不出原因的事。等第 15
 * 周应用能绑模型时， 这个方法的调用点会被"应用绑定的模型"替换，而端口形状不用改。
 *
 * <p>★ 排除 {@code LOAD_FAILED} 与未加载的：把没加载的模型挑出来，只会在上游拿到一个 404， 而那时的错误信息是"模型不存在"——
 * 与真正的原因（管理员没点加载）差得很远。
 *
 * <h3>★ 两个出口：原文 与 结构化</h3>
 *
 * <p>{@link #complete} 返回原文（调用方按简单分隔自己读，如查询理解的多条查询）；{@link #completeAs} 用官方 {@link
 * BeanOutputConverter} 生成格式说明并解析（如多跳判定）。<strong>容错解析不写在这里</strong> ——
 * 官方转换器已经在做围栏/前后废话的处理，自研一份只会多一处要维护的猜测；这里只把"转换失败"统一成一次可读的调用失败。
 */
@Component
public class ChatModelAdapter implements ChatPort, SubagentChatPort {

  private final ModelRepository models;
  private final ModelUpstreamResolver upstream;
  private final UpstreamGateway gateway;
  private final SpringAiChatAdapter springAi;

  @Autowired
  public ChatModelAdapter(
      ModelRepository models,
      ModelUpstreamResolver upstream,
      UpstreamGateway gateway,
      SpringAiChatAdapter springAi) {
    this.models = models;
    this.upstream = upstream;
    this.gateway = gateway;
    this.springAi = springAi;
  }

  /** 测试/兜底用：不启用 advisor 链，全部走网关（显式兜底，不是自动回落）。 */
  public ChatModelAdapter(
      ModelRepository models, ModelUpstreamResolver upstream, UpstreamGateway gateway) {
    this(models, upstream, gateway, SpringAiChatAdapter.disabled());
  }

  @Override
  public Optional<UUID> pickChatModel() {
    List<Model> candidates =
        models.search(null, ModelKind.CHAT, ModelStatus.LOADED, null, 0, MAX_CANDIDATES_SCAN);
    // ★ 服务商停用 ⇒ 这个模型不可用（与 resolve 的 fail-closed 同一口径），不能挑到它。
    return candidates.stream()
        .filter(model -> upstream.egressOf(model).isPresent())
        .map(Model::id)
        .findFirst();
  }

  @Override
  public boolean isChatModelUsable(UUID modelId) {
    if (modelId == null) {
      return false;
    }
    // ★ 与 pickChatModel 同三条判据，一处一处对齐：类型是 CHAT、已加载、服务商可用。
    //   两处若放宽不一致，"配的那个模型"和"自动挑的那个模型"就会按两套标准判断可用性。
    return models
        .findById(modelId)
        .filter(model -> model.kind() == ModelKind.CHAT)
        .filter(model -> model.status() == ModelStatus.LOADED)
        .filter(model -> upstream.egressOf(model).isPresent())
        .isPresent();
  }

  @Override
  public String complete(UUID modelId, String prompt, Duration timeout) {
    return complete(modelId, prompt, java.util.Map.of(), timeout);
  }

  /**
   * 带采样参数的一次性补全（{@code #371} 第 135 条）。
   *
   * <p>★ 两条上游路径都要带：Spring AI 那条走 {@link NativeSpringAiChatModel} 的请求体，兜底网关那条走 {@code
   * UpstreamGateway} 的 payload。只改一条的后果是"启不启用 Spring AI"决定参数有没有效 —— 这正是最难查的那种差异。
   */
  @Override
  public String complete(
      UUID modelId, String prompt, java.util.Map<String, Object> params, Duration timeout) {
    Model model = requireChatModel(modelId);
    java.util.Map<String, Object> values = params == null ? java.util.Map.of() : params;
    if (springAi.enabled()) {
      return springAi.complete(upstream.resolve(model), model.baseModel(), prompt, values, timeout);
    }
    return chat(model, prompt, values, timeout);
  }

  /**
   * 带用量的一次性补全（{@code #199}）：兜底流式适配器需要正文与 usage 一起拿。
   *
   * <p>上游没给 {@code usage} 时返回 {@link Completion#withoutUsage} 的语义（两个分量为 null）， 不伪造 0。
   */
  @Override
  public Completion completeWithUsage(UUID modelId, String prompt, Duration timeout) {
    Model model = requireChatModel(modelId);
    if (springAi.enabled()) {
      return springAi.completeWithUsage(
          upstream.resolve(model),
          model.baseModel(),
          List.of(new ChatMessage(ChatMessage.Role.USER, prompt)),
          timeout);
    }
    try {
      ResolvedUpstream target = upstream.resolve(model);
      UpstreamGateway.ChatResult result =
          gateway.chatCompletionWithUsage(
              model.baseModel(),
              target.apiBase(),
              target.apiKey(),
              List.of(Map.of("role", "user", "content", prompt)),
              timeout,
              target.authStyle());
      return new Completion(result.content(), result.promptTokens(), result.completionTokens());
    } catch (UpstreamGateway.UpstreamUnreachableException e) {
      throw upstreamFailure(e);
    }
  }

  /** 带用量的多轮一次性补全（{@code #199}）：保留 role 边界，同时把 usage 带回来。 */
  @Override
  public Completion completeConversationWithUsage(
      UUID modelId, List<ChatMessage> messages, Duration timeout) {
    Model model = requireChatModel(modelId);
    if (springAi.enabled()) {
      return springAi.completeWithUsage(
          upstream.resolve(model), model.baseModel(), messages, timeout);
    }
    List<Map<String, String>> history =
        messages.stream().map(m -> Map.of("role", m.wireRole(), "content", m.content())).toList();
    try {
      ResolvedUpstream target = upstream.resolve(model);
      UpstreamGateway.ChatResult result =
          gateway.chatCompletionWithUsage(
              model.baseModel(),
              target.apiBase(),
              target.apiKey(),
              history,
              timeout,
              target.authStyle());
      return new Completion(result.content(), result.promptTokens(), result.completionTokens());
    } catch (UpstreamGateway.UpstreamUnreachableException e) {
      throw upstreamFailure(e);
    }
  }

  /**
   * 子代理补全：用应用这一轮实际选中的模型，而不是部署级默认模型。
   *
   * <p>为什么把 system 拼进 user：本项目的 {@link ChatMessage.Role} 只有 USER / ASSISTANT / TOOL 三种，没有 SYSTEM ——
   * 为了子代理这一条路去改上游消息形状，风险大于收益。这里用清晰的分隔保留“指令在前、任务在后”的边界。
   */
  @Override
  public String complete(UUID modelId, String system, String user) {
    String prompt = (system == null ? "" : system) + "\n\n---\n\n" + (user == null ? "" : user);
    return completeConversation(modelId, List.of(ChatMessage.user(prompt)), Duration.ofMinutes(2));
  }

  /**
   * ★ **覆盖**端口的默认实现（`#168`）：走 `messages[]`，每条各带 role。
   *
   * <p>端口那个默认实现是把消息拼成一段文本 —— 那会丢掉 role 边界，而丢了边界的多轮 正是反向注入（{@code #84}）的形状。★ 生产路径必须走本方法。
   */
  @Override
  public String completeConversation(UUID modelId, List<ChatMessage> messages, Duration timeout) {
    Model model = requireChatModel(modelId);
    if (springAi.enabled()) {
      return springAi.completeConversation(
          upstream.resolve(model), model.baseModel(), messages, timeout);
    }
    List<Map<String, String>> history =
        messages.stream().map(m -> Map.of("role", m.wireRole(), "content", m.content())).toList();
    try {
      ResolvedUpstream target = upstream.resolve(model);
      return gateway.chatCompletion(
          model.baseModel(),
          target.apiBase(),
          target.apiKey(),
          history,
          timeout,
          target.authStyle());
    } catch (UpstreamGateway.UpstreamUnreachableException e) {
      throw new BusinessException(
          ErrorCode.UPSTREAM_UNAVAILABLE,
          "调用对话模型失败：" + e.getMessage(),
          "请确认对话模型服务可用（地址与密钥）；检索会退回原始问题继续，不会因此失败");
    }
  }

  /**
   * 带工具声明的一次补全（`0.10.x` 半步 1 · S2）。
   *
   * <p>★ <strong>无工具时必须走老路径</strong>：直接委托 {@link #completeConversationWithUsage}，不在这里拼任何请求体 ——
   * {@code NoToolCallingTest} 断言的是"真正上网的字节里不含 {@code tools}"，多绕一层就有机会把这条金丝雀弄红。
   *
   * <p>★ <strong>带工具时明确拒绝兜底路径</strong>：{@code UpstreamGateway} 的签名里根本没有 {@code tools} 参数，
   * 静默退回等于"应用配了工具、模型却看不见"，而且每一层都返回成功 —— 这正是要防的静默失败。
   */
  @Override
  public LoopReply complete(
      UUID modelId, List<ChatMessage> messages, List<ToolSpec> tools, Duration timeout) {
    Model model = requireChatModel(modelId);
    if (tools == null || tools.isEmpty()) {
      return LoopReply.text(completeConversationWithUsage(modelId, messages, timeout));
    }
    if (!springAi.enabled()) {
      throw new BusinessException(
          ErrorCode.UNSUPPORTED_FEATURE,
          "兜底路径（advisor 链已关闭）不支持工具调用",
          "请启用 app.chat.advisors.enabled=true 后重试；或关闭应用的 Agent 模式");
    }
    // ★ 带工具只走 ChatClient：工具声明要经过 advisor 链（安全闸门也得看见这次请求），
    //   兜底网关没有 tools 参数，上面已经明确拒绝。
    return springAi.completeWithTools(
        upstream.resolve(model), model.baseModel(), messages, tools, null, timeout);
  }

  /**
   * ★★ 真流式：逐 token 交给调用方，而不是等整段返回再切块。
   *
   * <h3>为什么需要它（实测数据）</h3>
   *
   * <p>{@link #complete} / {@link #completeConversation} 都是「一次性返回」： CPU 上 qwen2.5:1.5b 生成 400 字要
   * <b>60~90 秒</b>，这期间服务端一个字节都发不出去 ⇒ 用户看到「转 90 秒，然后一次性出现全文」。而 Ollama 本身逐 token 吐，
   * 是中间这一层（`ChatPortFallbackStreamAdapter` 拿 {@code complete()} 再按 24 字切块） 把它攒住了。
   *
   * <p>★ 本方法只做"转发"，不决定终态、不落库 —— 那两件事仍由 {@code ChatService} 的收尾路径做。
   *
   * @param onDelta 每收到一段正文回调一次（★ 调用方抛异常即可中断，上游连接随之关闭）
   * @return 上游是否真的按流式返回了数据
   */
  public boolean streamChat(
      UUID modelId,
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> messages,
      Duration timeout,
      java.util.function.Consumer<String> onDelta) {
    return streamChat(modelId, messages, false, timeout, onDelta);
  }

  /**
   * 带应用思考开关的流式调用（{@code #185}）。
   *
   * <p>★★ 这里只做<strong>能力映射</strong>，不替用户决定：{@code TOGGLEABLE} 才发送 {@code reasoning_effort}（开 =
   * {@code high}，关 = {@code none}）；{@code ALWAYS_ON} 与 {@code NONE} 都不发送 ——
   * 对前者"关"物理上做不到，对后者"开"没有意义。把 {@code none} 发给一个始终思考的模型， 只会得到一个被忽略的字段，却让日志看起来"已经关了"。
   */
  public boolean streamChat(
      UUID modelId,
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> messages,
      boolean thinking,
      Duration timeout,
      java.util.function.Consumer<String> onDelta) {
    return streamChat(modelId, messages, thinking, timeout, onDelta, null);
  }

  /**
   * 带用量回调的流式调用（{@code #142}）：把上游 {@code usage} 两个分量原样转给端口层。
   *
   * <p>★ 两条路径（{@code #62} 的后半段）：默认经 {@code SpringAiChatAdapter} 走 {@code ChatClient} —— 于是流式 也在
   * advisor 链上（安全闸门、可观测探针与非流式同一张网）；只有显式关掉 {@code app.chat.advisors.enabled} 时才回到 {@code
   * UpstreamGateway}。两条路径的请求体与终态语义<strong>逐条同口径</strong>，否则"关掉链"会悄悄地改变回答内容。
   *
   * @param onUsage {@code null} = 调用方不关心用量
   */
  public boolean streamChat(
      UUID modelId,
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> messages,
      boolean thinking,
      Duration timeout,
      java.util.function.Consumer<String> onDelta,
      java.util.function.BiConsumer<Integer, Integer> onUsage) {
    return streamChat(modelId, messages, thinking, timeout, onDelta, onUsage, null);
  }

  /**
   * ★★ {@code #374}：再带一个"把取消动作交回去"的出口 —— 上游 不吐字时，停止请求只有靠它才断得开。
   *
   * <p>★ 只有 {@code UpstreamGateway} 那条路径接它（它才握着 {@code InputStream}）。 {@code Spring AI} 那条路径（{@code
   * ChatClient} + Reactor）暂时<strong>不接</strong>： 它的取消需要 {@code Disposable}，而那要改 {@code
   * SpringAiChatAdapter} 的返回形状 —— 属于另一批（记在 {@code #374} 的评论里，不在这里悄悄少做一半）。
   *
   * @param onCancel {@code null} = 调用方不关心（行为与改动前逐字一致）
   */
  public boolean streamChat(
      UUID modelId,
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> messages,
      boolean thinking,
      Duration timeout,
      java.util.function.Consumer<String> onDelta,
      java.util.function.BiConsumer<Integer, Integer> onUsage,
      java.util.function.Consumer<Runnable> onCancel) {
    Model model = requireChatModel(modelId);
    String reasoningEffort =
        model.thinking() == cn.lincoln.aiplatform.modelcatalog.domain.ThinkingMode.TOGGLEABLE
            ? (thinking ? "high" : "none")
            : null;
    if (springAi.enabled()) {
      return springAi.streamConversation(
          upstream.resolve(model),
          model.baseModel(),
          messages,
          reasoningEffort,
          timeout,
          onDelta,
          onUsage);
    }
    List<Map<String, String>> history =
        messages.stream().map(m -> Map.of("role", m.wireRole(), "content", m.content())).toList();
    try {
      ResolvedUpstream target = upstream.resolve(model);
      if (onCancel == null) {
        // ★ 没有取消需求时走 9 参入口：与改动前逐字一致。
        //   更要紧的是：既有的假网关（单测里的 RecordingGateway / CountingGateway）覆写的都是 9 参那个
        //   重载，直接调 10 参会绕过它们、落到真实 HTTP 实现上 —— 实测症状是单测去连 localhost:11434。
        return gateway.streamChatCompletion(
            model.baseModel(),
            target.apiBase(),
            target.apiKey(),
            history,
            timeout,
            onDelta,
            target.authStyle(),
            reasoningEffort,
            onUsage);
      }
      return gateway.streamChatCompletion(
          model.baseModel(),
          target.apiBase(),
          target.apiKey(),
          history,
          timeout,
          onDelta,
          target.authStyle(),
          reasoningEffort,
          onUsage,
          onCancel);
    } catch (UpstreamGateway.UpstreamUnreachableException e) {
      throw new BusinessException(
          ErrorCode.UPSTREAM_UNAVAILABLE,
          "调用对话模型失败：" + e.getMessage(),
          "请确认对话模型服务可用（地址与密钥）；检索会退回原始问题继续，不会因此失败");
    }
  }

  @Override
  public <T> T completeAs(UUID modelId, String prompt, Class<T> type, Duration timeout) {
    Model model = requireChatModel(modelId);
    if (springAi.enabled()) {
      return springAi.completeAs(upstream.resolve(model), model.baseModel(), prompt, type, timeout);
    }
    // ★ 格式说明（"只输出 JSON" + schema）由官方转换器生成，我们不手写这一段
    BeanOutputConverter<T> converter = new BeanOutputConverter<>(type);
    String raw = chat(model, prompt + FORMAT_SEPARATOR + converter.getFormat(), timeout);

    T value;
    try {
      value = converter.convert(raw);
    } catch (RuntimeException e) {
      // 官方转换器抛的是运行时异常（转换失败）；统一成"这一次调用失败"，让调用方按同一路径降级
      throw parseFailure(type, e.getMessage());
    }
    if (value == null) {
      throw parseFailure(type, "转换器产出了空对象");
    }
    return value;
  }

  /** 取模型并校验类型 —— 两个出口共用（`complete` 与 `completeAs` 对"模型合不合法"的判断必须是同一套）。 */
  private Model requireChatModel(UUID modelId) {
    Model model =
        models
            .findById(modelId)
            .orElseThrow(
                () -> new BusinessException(ErrorCode.NOT_FOUND, "对话模型不存在", "它可能已被删除，请重新选择一个对话模型"));
    if (model.kind() != ModelKind.CHAT) {
      // 类型不对要明确拒绝：把向量模型当对话模型用，拿回来的不是正文
      throw new BusinessException(
          ErrorCode.BAD_REQUEST,
          "「" + model.name() + "」不是对话模型（kind=" + model.kind() + "）",
          "本调用需要 CHAT 类型且已加载的模型");
    }
    return model;
  }

  private String chat(Model model, String prompt, Duration timeout) {
    return chat(model, prompt, java.util.Map.of(), timeout);
  }

  private String chat(
      Model model, String prompt, java.util.Map<String, Object> params, Duration timeout) {
    try {
      ResolvedUpstream target = upstream.resolve(model);
      // ★ 参数为空就走**原来那个**六参调用：多绕一层带参数的路径，会让"没用参数"也变成一条
      //   要验证的路，而且任何重写过六参的假网关（`OutboundPiiPassthroughTest`）都会突然
      //   落到父类的真实 HTTP 实现上 —— 2026-11-28 的架构闸门就是这么红的。
      if (params == null || params.isEmpty()) {
        return gateway.chatCompletion(
            model.baseModel(),
            target.apiBase(),
            target.apiKey(),
            prompt,
            timeout,
            target.authStyle());
      }
      return gateway.chatCompletion(
          model.baseModel(),
          target.apiBase(),
          target.apiKey(),
          prompt,
          timeout,
          target.authStyle(),
          params);
    } catch (UpstreamGateway.UpstreamUnreachableException e) {
      throw upstreamFailure(e);
    }
  }

  private static BusinessException upstreamFailure(UpstreamGateway.UpstreamUnreachableException e) {
    return new BusinessException(
        ErrorCode.UPSTREAM_UNAVAILABLE,
        "调用对话模型失败：" + e.getMessage(),
        "请确认对话模型服务可用（地址与密钥）；检索会退回原始问题继续，不会因此失败");
  }

  private static BusinessException parseFailure(Class<?> type, String detail) {
    return new BusinessException(
        ErrorCode.UPSTREAM_UNAVAILABLE,
        "模型输出不符合 " + type.getSimpleName() + " 的结构：" + detail,
        "上游模型没有按 schema 返回；本次调用按失败处理，调用方会用已有结果继续");
  }

  /** 提示词与格式说明之间空一行（格式说明是多行文本，贴在一起容易被模型当成同一段指令）。 */
  private static final String FORMAT_SEPARATOR = "\n\n";

  /** 扫多少个已加载的对话模型就够 —— 现在只取第一个，给一个上限免得把整张表拉进内存。 */
  private static final int MAX_CANDIDATES_SCAN = 10;
}
