package cn.lincoln.aiplatform.platform.model;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 对话模型端口（跨模块 SPI，{@code 01 §二} 第 3 行：端口在我们这边）—— 第 12 周 · 0.4.0。
 *
 * <p>与 {@link EmbeddingPort} 同一套规矩：接口在 {@code platform}、实现在 {@code modelcatalog}，
 * 于是"哪个上游、密钥怎么解、超时多久"都不会漏到业务模块里。第一个消费者是检索的 <strong>查询理解</strong>（{@code 10
 * §3.1}），但它不是为这一处专用的：改写、多跳判定、 无引用时的自由回答都会走同一条路（{@code 10 §六} 的"模型调用总次数"要能数得清）。
 *
 * <h3>★ 为什么把"挑哪个模型"也放进这个端口</h3>
 *
 * <p>模型目录（哪些模型、什么类型、加载没有）住在 {@code modelcatalog}。检索要的不是"某个 id 的模型" ——它<strong>手上根本没有
 * id</strong>（应用绑定对话模型是第 15 周的事，{@code 10 §8.5}）。 所以选择规则必须留在拥有目录的那一侧，检索只问一句"给我一个能用的"：
 *
 * <ul>
 *   <li>{@link #pickChatModel()} 返回 <strong>empty</strong> 表示"没有可用的对话模型" —— ★
 *       这不是异常，而是<strong>一条正常的降级输入</strong>：查询理解整层不可用时， 检索必须退回原始问题单路（{@code 10 §6.3} 的
 *       D4）。把它做成异常，会让"没配模型" 和"模型坏了"在日志里长得一样。
 *   <li>什么时候有多个可用模型、按什么规则选，是目录那边的事（现在：按创建时间取第一个已加载的）。
 * </ul>
 *
 * <h3>★ 调用必须能被打断</h3>
 *
 * <p>{@link #complete} 收一个显式 {@code timeout}（而不是用固定的全局超时）：查询理解这一层 花掉的时间直接从"首字延迟"里扣（{@code 10
 * §6.1}）。上游抖动时，<strong>"准时放弃并降级" 比"等到结果但用户已经走了"更有价值</strong> —— 所以超时是调用方给的预算，不是适配器的常量。
 */
public interface ChatPort {

  /**
   * 挑一个可用的对话模型（{@code kind=CHAT} 且已加载）。
   *
   * @return 模型 id；<strong>空</strong>表示当前没有可用的对话模型（调用方据此降级，不要当错误处理）
   */
  Optional<UUID> pickChatModel();

  /**
   * 这个对话模型现在能不能用（{@code kind=CHAT}、已加载、服务商可用）。
   *
   * <p>★ 为什么要问一句，而不是"配了就信"：通用问答设置里那一格「默认对话模型」是**人手动填的**， 而模型可以被卸载、被停用、服务商可以下线 ——
   * 到那时如果照配置硬调，通用问答会为**一次配置失误**全线失败， 报错还是"模型不存在"（与"管理员没点加载"差得很远）。所以调用方先问一句，不能用就退回 {@link
   * #pickChatModel()}。
   *
   * <p>★ 默认实现返回 {@code true}：这是给**测试替身**留的（它们不关心目录状态）。★ 生产实现必须覆盖 —— 否则 {@code
   * ChatPortConfiguredModelTest} 那条"生产适配器真的会拒绝不可用模型"的断言会红。
   *
   * @param modelId 模型 id（{@code null} ⇒ false）
   * @return 能不能直接调
   */
  default boolean isChatModelUsable(UUID modelId) {
    return true;
  }

  /**
   * 带**角色边界**的多轮对话（`#168`）：messages 里每条各自成条，不拼接。
   *
   * <p>★ 默认实现把消息拼成一段文本后交给 {@link #complete} —— 这是**兼容兜底**， 只为让既有实现（含测试替身）不必立刻改。★ 但**它丢掉 role 边界**，
   * 而丢了边界的多轮正是反向注入（`#84`）喜欢的形状 ⇒ **生产适配器必须覆盖本方法**。 ★ 判据 `ChatPortMultiTurnWiringTest`
   * 断言的是**真适配器**这条路，不是兜底。
   *
   * @param modelId 模型
   * @param messages 按时间正序的消息（最后一条通常是本轮问题）
   * @param timeout 时间预算
   * @return 模型输出的原文
   */
  default String completeConversation(
      UUID modelId, java.util.List<ChatMessage> messages, Duration timeout) {
    StringBuilder flattened = new StringBuilder();
    for (ChatMessage message : messages) {
      flattened.append(message.wireRole()).append(": ").append(message.content()).append('\n');
    }
    return complete(modelId, flattened.toString(), timeout);
  }

  /**
   * 带用量的一次性对话补全（{@code #199}）。
   *
   * <p>★ 为什么不在 {@link #complete} 上直接改返回类型：既有调用方（查询理解、多跳判定、推荐问题）只关心正文， 改签名会让它们全部跟着改；而兜底流式适配器需要的是"正文
   * + 用量"。默认实现明确返回 <strong>没有用量</strong>（{@link Completion#withoutUsage}），而不是报 0 —— 报 0
   * 与"没上报"在成本口径上是两个答案。
   *
   * <p>★ 生产实现必须覆盖本方法与 {@link #completeConversationWithUsage}，否则兜底路径仍会静默丢用量。
   */
  default Completion completeWithUsage(UUID modelId, String prompt, Duration timeout) {
    return Completion.withoutUsage(complete(modelId, prompt, timeout));
  }

  /**
   * 带用量、带角色边界的多轮一次性补全（{@code #199}）。
   *
   * <p>默认实现退回 {@link #completeConversation} 并标记"没有用量"；生产适配器应覆盖。
   */
  default Completion completeConversationWithUsage(
      UUID modelId, java.util.List<ChatMessage> messages, Duration timeout) {
    return Completion.withoutUsage(completeConversation(modelId, messages, timeout));
  }

  /**
   * 发一次对话补全，返回模型输出的<strong>原文</strong>。
   *
   * <p>★ 为什么这一路返回原文而不是解析好的对象：它的调用点用的是<strong>简单分隔</strong>输出（查询理解按换行给多条查询， {@code 11 §2.2.1} 照抄官方
   * {@code MultiQueryExpander} 的做法），分隔与校验住在<strong>领域侧</strong>（{@code
   * QueryUnderstanding.parse}），因为它们要能脱离模型与网络被表驱动地测。 要读"几个固定字段"的调用走 {@link #completeAs}，别在这里自己剥围栏。
   *
   * @param modelId 由 {@link #pickChatModel()} 给出的模型 id
   * @param prompt 完整提示词（这一路不承诺 JSON —— 调用方按简单分隔读输出）
   * @param timeout 这次调用的时间预算（超过即放弃 ⇒ 调用方降级）
   * @throws cn.lincoln.aiplatform.platform.domain.BusinessException 模型不存在 / 不是对话模型 /
   *     上游不可达或超时（都带可读原因与下一步）
   */
  String complete(UUID modelId, String prompt, Duration timeout);

  /**
   * 带采样参数的一次性补全（{@code #371} 第 135 条）。
   *
   * <p>★ 默认实现<strong>不静默丢弃</strong>：参数非空就抛，参数为空才委托。理由 —— 静默丢弃正是这一批要修的病
   * （界面填了温度、请求里没有、每一层都返回成功）。宁可让"实现没跟上"当场报错，也不要让它看起来生效了。
   *
   * <p>★ 生产实现（{@code ChatModelAdapter}）覆盖本方法：官方键 {@code temperature} / {@code top_p} / {@code
   * max_tokens} 写进请求体的同名字段，其余键按原名透传。
   *
   * @param params 本次调用要覆盖的参数（键为 {@code ModelParamSchema} 里声明的 key）；{@code null}/空 = 用默认
   */
  default String complete(
      UUID modelId, String prompt, java.util.Map<String, Object> params, Duration timeout) {
    if (params == null || params.isEmpty()) {
      return complete(modelId, prompt, timeout);
    }
    throw new IllegalStateException(
        "这个 ChatPort 实现不支持采样参数：这次调用带了 " + params.keySet() + "，但它只实现了三参 complete");
  }

  /**
   * 带工具声明的一次补全（`0.10.x` 半步 1 · S2）。
   *
   * <p>★ 为什么另开一个重载、而不是把 {@code tools} 塞进 {@link #completeConversation}：后者的返回类型 （{@code String} /
   * {@link Completion}）装不下 {@code tool_calls} —— 模型只发起调用时正文为空， 字符串返回值会把"它要调工具"表达成"它没说话"。
   *
   * <p>★ <strong>默认实现明确抛，不静默退回无工具</strong>：静默退回的后果是"应用里配了工具、模型却看不见"， 而且每一层都返回成功 —— 那正是 {@code
   * silent-failure} 的形状。生产实现（{@code ChatModelAdapter}）覆盖本方法。
   *
   * @param tools 这次允许模型声明的工具；空表 = 不启用工具（调用方应改走 {@link #completeConversationWithUsage}）
   * @return 正文、工具调用、结束原因与用量
   */
  default LoopReply complete(
      UUID modelId,
      List<ChatMessage> messages,
      List<ToolProvider.ToolSpec> tools,
      Duration timeout) {
    throw new IllegalStateException("这个 ChatPort 实现不支持工具调用：它只实现了三参 complete");
  }

  /**
   * 发一次对话补全，并把输出解析成 {@code type} 的实例 —— ★ <strong>格式说明与解析都交给官方转换器</strong> （适配器里用 {@code
   * org.springframework.ai.converter.BeanOutputConverter}：{@code getFormat()} 生成 "只输出 JSON"的指令与
   * schema，{@code convert(...)} 解析响应）。
   *
   * <p>★ 为什么要这个出口：{@code 11 §2.7} 的口径是"实现结构化输出时先看官方，不要又写一层"。自研解析必须处理 围栏、字段别名、前后废话 ——
   * 那些正是官方转换器已经在做的事，自己再写一遍只多一份要维护的容错， 而且"看起来在读 JSON、实际读的是我们猜的那几个形状"。
   * <strong>领域侧只留"什么算可用"这类判定规则</strong>（例如多跳判定：{@code sufficient} 字段缺失 不等于 {@code false}）。
   *
   * <p>★ 解析失败按一次失败抛出，不返回 null：调用方据此降级（多跳的承诺是"判定坏了也照常用已有结果回答"）， 而"静默给一个默认值"会让多跳永远不触发、且没有任何地方报错。
   *
   * @param modelId 由 {@link #pickChatModel()} 给出的模型 id
   * @param prompt 提示词（<strong>不要自己写"请返回 json"</strong> —— 格式说明由转换器追加）
   * @param type 期望的产出类型（转换器按它生成 schema）
   * @param timeout 这次调用的时间预算（超过即放弃 ⇒ 调用方降级）
   * @throws cn.lincoln.aiplatform.platform.domain.BusinessException 模型不存在 / 不是对话模型 / 上游不可达或超时 /
   *     <strong>输出不符合 schema</strong>
   */
  <T> T completeAs(UUID modelId, String prompt, Class<T> type, Duration timeout);

  /**
   * 一次补全的正文与用量。
   *
   * <p>{@code promptTokens}/{@code completionTokens} 同时为 {@code null} 表示<strong>这一路没有上报用量</strong>；
   * 不允许只填一个。用可空而不是 0，是为了让"没有读数"与"真的 0 token"在类型上就分开。
   */
  record Completion(String text, Integer promptTokens, Integer completionTokens) {

    public Completion {
      if ((promptTokens == null) != (completionTokens == null)) {
        throw new IllegalArgumentException("promptTokens 与 completionTokens 必须同时有值或同时为空");
      }
      if (promptTokens != null && (promptTokens < 0 || completionTokens < 0)) {
        throw new IllegalArgumentException(
            "token 数不能为负：prompt=" + promptTokens + ", completion=" + completionTokens);
      }
    }

    /** 没有用量读数（不是 0）。 */
    public static Completion withoutUsage(String text) {
      return new Completion(text, null, null);
    }

    /** 是否有可上报的用量。 */
    public boolean hasUsage() {
      return promptTokens != null;
    }
  }
}
