package cn.lincoln.aiplatform.platform.assistant;

import cn.lincoln.aiplatform.platform.retrieval.RetrievalParams;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 应用绑定的<strong>只读端口</strong>（跨模块 SPI）—— 接口放 {@code platform}、实现放 {@code assistant}。
 *
 * <h3>★★ 它为什么必须存在（而不是让调用方直接读应用仓储）</h3>
 *
 * <p>{@code assistant} 是 {@code CLOSED} 模块：{@code assistant.domain} 不在它的暴露面上， 所以"别的模块直接依赖 {@code
 * Assistant}/{@code AssistantRepository}"这件事会被 {@code ModuleBoundaryTest}（Spring Modulith 的 {@code
 * verify()}）判红 —— 这正是本端口诞生的那一处红： {@code Module 'conversation' depends on non-exposed type
 * assistant.domain.AssistantRepository}。
 *
 * <p>★ 处置<strong>不是</strong>把 {@code assistant.domain} 开成 {@code @NamedInterface}（那是"改闸门去迁就实现"，
 * 而且会把应用实体的<strong>全部</strong>字段与写入口一起摊开给所有模块）， 而是本项目既定的那条口径（与 {@code AccessScopePort} / {@code
 * OrgDirectoryPort} / {@code SegmentSearchPort} 同族）：
 *
 * <table>
 *   <tr><th>选择</th><th>结果</th></tr>
 *   <tr><td>接口放 {@code platform}</td><td>所有模块已依赖 platform ⇒ {@code 01 §三.2} 的依赖矩阵<strong>零改动</strong></td></tr>
 *   <tr><td>实现放 {@code assistant}</td><td>"哪些应用、绑了什么"只有一个真相源，落在拥有 {@code as_assistant} 的那个模块里</td></tr>
 * </table>
 *
 * <h3>★★ 为什么"可见性判定"在实现里，而不留给调用方</h3>
 *
 * <p>返回空有<strong>两个</strong>原因：应用不存在，或当前身份看不见它。两者刻意<strong>合并成一个出口</strong>：
 *
 * <ul>
 *   <li>调用方据此一律返 <strong>404 而不是 403</strong>（{@code 07 §3.3} 纪律 2）—— 403 等于告诉对方 "这个 id 是存在的"，
 *       那是一次免费的探测；
 *   <li>★ 更要紧的是<strong>形状上的 fail-closed</strong>：若端口只给"绑定事实"、把可见性留给调用方， 那么"忘掉那一次 {@code
 *       canSee}"就是一个不会报错的越权（用户用上了别人看不见的应用、连带用上了它绑的知识库）。 判定在实现里（{@link
 *       cn.lincoln.aiplatform.platform.access.AccessScopePort#canSee} 那一处） ⇒
 *       调用方<strong>没有机会</strong>忘记。
 * </ul>
 *
 * <p>★ 端口<strong>只读且只带问答那一轮真正要用的最小事实</strong>：模型 / 知识库 / 多轮 / 角色设定 / 检索参数。 应用的名称、发布状态、调用计数都不在这里 ——
 * 那些是 {@code assistant} 自己的用例面 （{@code AssistantService}）， 别的模块不该"认识一个应用的全部"。★ 角色设定是唯一的例外：它直接进入
 * prompt，是"这一轮怎么答"的一部分， 不能让 conversation 再读一次应用实体（那会绕开模块边界，也会让两条提示词来源分叉）。
 */
public interface AppBindingPort {

  /**
   * 一个应用在"问答那一轮"要用到的四个事实。
   *
   * @param appId 应用 id（调用方要把它写进会话，{@code cv_conversation.assistant_id}）
   * @param modelId 应用绑定的对话模型；★ <strong>可以是 {@code null}</strong> —— {@code WORKFLOW} 类型没有应用级模型
   *     （模型在各节点里，库里 {@code chk_as_model_by_type} 兜着这一条）。调用方见到 {@code null} 时的正确动作是"另挑一个可用的
   *     对话模型"，不是"没有模型"（见 {@code ChatPort#pickChatModel}）
   * @param kbIds 应用绑定的知识库（★ 顺序不承诺语义；空 = 没绑 —— 那是通用问答，不是"绑了一个空库"）
   * @param rolePrompt 应用的角色设定；★ 空串 = 应用没有设定（**不回落**到平台通用提示词）
   * @param promptTexts 应用绑定的**提示词正文**（{@code as_assistant_prompt → as_prompt_config.call_word}）， 已按
   *     {@code typeId → roleName} 稳定排序、已去空、已去重。★★ {@code #215}：这个字段此前**根本没有**，
   *     于是「给应用选提示词」存下来了却从不参与拼装 —— 界面显示已选、问答行为一字不变。 拼装顺序与冲突口径见 {@code
   *     ChatService#systemPromptOrNull}：提示词在前、{@code rolePrompt} 在最后一句 （后出现的约束更贴近本轮；两者重复时只留一份）。空 =
   *     没绑（不是"绑了一条空提示词"）
   * @param thinkingEnabled 应用的思考开关（{@code #185}）。★ 它只表达"用户想不想思考"；能不能关由模型能力声明 {@code ThinkingMode}
   *     决定 —— 适配器按模型三态决定是否发送 {@code reasoning_effort}，这里不替模型做主
   * @param retrieval 应用级检索参数（{@code #185}）。★ 它此前不在这份事实里，于是配置页的阈值 / TopN / 无引用策略 全是死控件；问答链路只能读平台设置
   * @param name 应用名（{@code #366}）。★ 它此前不在这份事实里，于是会话列表的 {@code appName} 只能给空串，
   *     而应用市场为了显示"最近使用"的应用名，只好拿会话里的 {@code appId} 逐个调 {@code GET /assistants/:id} —— 应用已被删除时那个请求是
   *     404，虽然调用方 {@code catch} 掉了、界面没错，但走查闸门按网络层计数 ⇒ 一个自造的探测性 404 把闸门顶红。名字随绑定一起给出来，这条路就不需要了。
   */
  record AppBinding(
      UUID appId,
      String name,
      UUID modelId,
      List<UUID> kbIds,
      boolean multiTurn,
      boolean thinkingEnabled,
      String rolePrompt,
      List<String> promptTexts,
      RetrievalParams retrieval,
      /**
       * 应用类型（{@code SIMPLE} / {@code AGENT} / {@code WORKFLOW}）。
       *
       * <p>★ 它只用来选**执行形状**（走单轮工具往返还是任务式多步），不参与权限判定； 通用问答（没有应用）时为 {@code null}。 放在绑定里而不是在 {@code
       * ChatService} 里按 appId 再查一次：问答链路手上只有这一份应用投影， 再查一次就多一处"配置页看的"与"链路读的"可能不一致。
       */
      String assistantType,
      /**
       * 应用级任务预算（0.14.0 A3）；{@code null} = 三格都没单独配，跟随部署默认。
       *
       * <p>★ 它是"用户配置的覆盖值"，不是"生效值"：解析默认值留在 ChatService（它才知道部署参数）。
       */
      AgentBudget agentBudget) {

    /** 应用级任务预算；每一格都可为 {@code null}（跟随该格的部署默认）。 */
    public record AgentBudget(
        Integer maxSteps,
        Integer maxToolRounds,
        Integer maxCallsPerRound,
        Integer maxTotalSeconds) {}

    /**
     * 不带应用类型的构造（只服务"通用问答 / 测试夹具"）。
     *
     * <p>★ 生产路径必须显式给 {@code assistantType}：漏传会让 AGENT 应用被当成 SIMPLE 静默降级成单轮往返 ——
     * 那是一次不报错的降级，正是本项目头号病的形状。这里保留它只为既有测试与新字段解耦。
     */
    public AppBinding(
        UUID appId,
        String name,
        UUID modelId,
        List<UUID> kbIds,
        boolean multiTurn,
        boolean thinkingEnabled,
        String rolePrompt,
        List<String> promptTexts,
        RetrievalParams retrieval) {
      this(
          appId,
          name,
          modelId,
          kbIds,
          multiTurn,
          thinkingEnabled,
          rolePrompt,
          promptTexts,
          retrieval,
          null,
          null);
    }
  }

  /**
   * 取"当前身份可见的"那个应用的绑定。
   *
   * @param appId 应用 id；{@code null} ⇒ 空（通用问答没有应用）
   * @return 绑定；★ <strong>空 = 不存在或看不见</strong>（两者同一个出口，调用方一律 404，不要试图分辨）
   */
  Optional<AppBinding> findVisibleById(UUID appId);
}
