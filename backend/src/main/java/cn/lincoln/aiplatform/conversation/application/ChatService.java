package cn.lincoln.aiplatform.conversation.application;

import cn.lincoln.aiplatform.conversation.domain.SourceRef;
import cn.lincoln.aiplatform.conversation.domain.TokenUsage;
import cn.lincoln.aiplatform.conversation.domain.stream.StreamAssembler;
import cn.lincoln.aiplatform.conversation.domain.stream.StreamEvent;
import cn.lincoln.aiplatform.conversation.domain.stream.StreamMeta;
import cn.lincoln.aiplatform.conversation.domain.stream.StreamTerminationPath;
import cn.lincoln.aiplatform.platform.access.AccessScopePort;
import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.domain.AuditAction;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.guard.GuardCallContext;
import cn.lincoln.aiplatform.platform.guard.IndirectInjectionDetector;
import cn.lincoln.aiplatform.platform.guard.PiiMasker;
import cn.lincoln.aiplatform.platform.knowledge.ConversationAttachmentPort;
import cn.lincoln.aiplatform.platform.model.ChatPort;
import cn.lincoln.aiplatform.platform.model.ChatStreamPort;
import cn.lincoln.aiplatform.platform.model.EmbeddingPort;
import cn.lincoln.aiplatform.platform.model.ModelEgressPort;
import cn.lincoln.aiplatform.platform.retrieval.HopDeciderPort;
import cn.lincoln.aiplatform.platform.retrieval.NoRefStrategy;
import cn.lincoln.aiplatform.platform.retrieval.QaRecallPort;
import cn.lincoln.aiplatform.platform.retrieval.QueryUnderstandingPort;
import cn.lincoln.aiplatform.platform.retrieval.QueryUnderstandingPort.SubQuestion;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalMode;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalParams;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalScope;
import cn.lincoln.aiplatform.platform.retrieval.SegmentRetrievalPort;
import cn.lincoln.aiplatform.platform.retrieval.SegmentRetrievalPort.Outcome;
import cn.lincoln.aiplatform.platform.retrieval.SegmentRetrievalPort.Ranked;
import cn.lincoln.aiplatform.platform.retrieval.SegmentRetrievalPort.Spec;
import cn.lincoln.aiplatform.platform.retrieval.SegmentSearchPort;
import cn.lincoln.aiplatform.platform.retrieval.SourceLabels;
import cn.lincoln.aiplatform.toolkit.ToolRegistry;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 一轮问答的<strong>编排</strong>（第 17 周 · 0.4.5）—— 把契约要的四件事接成真链路： 取会话 → 建消息 → 检索拿引用 → 组装事件 → 落库 → 终态回写。
 *
 * <h3>★★ 这一层<strong>不</strong>实现任何"形状"</h3>
 *
 * <p>四条时序保证各有<strong>唯一</strong>的载体，本层只驱动它们：
 *
 * <table>
 *   <tr><th>保证</th><th>载体（不许有第二份）</th></tr>
 *   <tr><td>{@code meta → refs → delta*}，且 {@code refs} 先于首个 {@code delta}</td>
 *       <td>{@code StreamAssembler} 的<strong>首元素缓冲</strong>（本层在开流前先检索，正是它的前提）</td></tr>
 *   <tr><td>恰好一次 {@code done}；四路径 → 三态</td>
 *       <td>同一个装配器的 {@code finish} + {@code StreamTerminationPath.status()}</td></tr>
 *   <tr><td>三态状态机 / 累积 / 引用快照</td>
 *       <td>{@code Message}（经 {@link ChatTurnWriter} 的短事务）</td></tr>
 *   <tr><td>心跳是注释帧</td><td>{@link ChatStreamWriter}（wire 形状）</td></tr>
 * </table>
 *
 * <p>★ 所以本层的代码看起来"短"是<strong>有意的</strong>：每多写一句形状判断，就多一处会与上面那四处分叉。
 *
 * <h3>★★ 本层必须自己做的三件事（它们不属于任何单一载体）</h3>
 *
 * <ol>
 *   <li><strong>第一个 delta 之前给出引用</strong>：装配器在"还没收到 references"时<strong>抛异常</strong>（刻意的），
 *       所以检索必须在开流前完成；
 *   <li><strong>落库 flush 的节奏</strong>（{@code 03 §1.4}：500ms 或 200 字先到者）：装配器不管落库， 而"刷新不重置"（{@code
 *       A2}）要求的正是"生成中途库里就有那一段"；
 *   <li><strong>停止 / 超时要能打断上游</strong>：检测到就抛，让模型端口停止吐字 （不抛 ⇒ 用户停了、token 还在烧，而且不报错）。
 * </ol>
 *
 * <h3>★★ 四条终止路径各自怎么被观测到（本层最值钱的一段）</h3>
 *
 * <table>
 *   <tr><th>路径</th><th>观测方式</th><th>终态</th></tr>
 *   <tr><td>{@code COMPLETE}</td><td>模型端口回调 {@code onEnd(COMPLETE)}</td><td>{@code GENERATED}</td></tr>
 *   <tr><td>{@code ABORT}</td><td>★ <strong>显式停止信号</strong>（{@link ChatStopSignal}）——
 *       连接断开<strong>不</strong>算停止</td><td>{@code STOPPED}（<strong>不发</strong> error）</td></tr>
 *   <tr><td>{@code DISCONNECT}</td><td>写连接抛 {@code UncheckedIOException}</td><td>{@code FAILED} + error 帧</td></tr>
 *   <tr><td>{@code IDLE_TIMEOUT}</td><td>心跳线程发现"距最后一次写出 ≥ 闲置超时"</td><td>{@code FAILED} + error 帧</td></tr>
 * </table>
 *
 * <p>★★ <strong>为什么"连接断开"不能当 {@code ABORT}</strong>：契约里 {@code ABORT} 的终态是 {@code STOPPED} 且
 * <strong>不发 error</strong>，而 {@code DISCONNECT} 是 {@code FAILED} + error。而前端这一轮的 {@code abort()}
 * 实现是"掐断 fetch"⇒ 服务端只看得到连接没了，<strong>分不出</strong>"用户点了停止"与"网线掉了"。
 * 若按断开判停止，真正的断网会被显示成"已停止"（用户以为是自己停的，而答案其实没写完）。 所以停止必须是<strong>独立于连接</strong>的显式信号 —— {@link
 * ChatStopSignal} 就是那个入口。
 *
 * <p>★★ <strong>判定顺序写死：显式停止优先于连接断开</strong>（{@code #119} 的落点）。两者的到达顺序不受服务端控制 —— "先停止、再断连"必须收 {@code
 * STOPPED}（不是 {@code FAILED}），而"从没收到停止、只是断连"必须收 {@code FAILED}。 判据落在 {@link
 * Run#decideTerminalPath()} 的第一行（收尾那一刻再读一次停止信号）：那之前， 这个顺序<strong>取决于有没有下一个块</strong>，也就是取决于竞态。
 *
 * <p>★ 停止请求从哪来：契约的 {@code stopMessage} （{@code POST
 * /conversations/:conversationId/messages/:messageId/stop}）—— 见 {@link ChatStopService}。
 *
 * <h3>★ 线程模型（三条线，收尾只有一个出口）</h3>
 *
 * <ul>
 *   <li><strong>收尾线程</strong>（本方法的调用线程）：跑检索、启动心跳线程与模型线程、轮询"完事了吗 / 超时了吗"， 并在唯一的那一刻做终态（发 {@code
 *       error}/{@code done} + 落库）；
 *   <li><strong>模型线程</strong>：调 {@link ChatStreamPort#stream}，逐块喂装配器（写出去 + 按阈值 flush）；
 *   <li><strong>心跳线程</strong>：无业务帧时发注释帧；发现闲置超时就<strong>置标志</strong>（收尾仍由收尾线程做）。 ★
 *       它在<strong>检索之前</strong>就起 （{@code #142} ③）：检索期间也必须有心跳，否则"慢检索"在界面上看起来就是卡死。
 * </ul>
 *
 * <p>★ 收尾只有一个出口：{@link Run#terminalTaken}（{@code compareAndSet}）。三条线都可能先到， 先到的那一条收，其余的什么都不做 ——
 * 这是"恰好一次 done"在多线程下的落法 （装配器保证"一条流一次 done"，但那是在单线程假设下；这里多一道闸）。
 */
@Service
public class ChatService {

  private static final Logger log = LoggerFactory.getLogger(ChatService.class);

  /**
   * 收尾线程的轮询间隔（毫秒）—— <strong>不是</strong>心跳间隔。
   *
   * <p>★ 它只决定"最早能多快发现该收尾了"，必须显著小于心跳间隔，否则心跳会晚到 （而"晚到多久"取决于一个与业务无关的轮询粒度）。
   */
  private static final long POLL_INTERVAL_MS = 25L;

  /**
   * 心跳线程<strong>连续</strong>抛异常多少次就按超时收网（≈ {@code 400 × 25ms = 10s}）。
   *
   * <p>★ 为什么不是"抛一次就退出"（改之前就是这样，只打一条 WARN）：这条线程是闲置超时的<strong>唯一驱动</strong>， 它一退出，超时兜底就静默失效 ——
   * 症状正是"这一轮永远不收尾，而且没有任何错误"。所以先记一次、继续跑。
   *
   * <p>★ 为什么要有上限：异常若来自"装配器已收尾还调 heartbeat"这类不变量被破坏，循环会一直转； 400 × 25ms 远小于最小闲置超时（{@code
   * ChatStreamProperties} 校验 {@code 心跳×3 <= 闲置}）， 所以这道上限不会抢在正常超时之前收网，只在"心跳这条线彻底坏了"时兜住。
   */
  private static final int HEARTBEAT_MAX_CONSECUTIVE_FAILURES = 400;

  /**
   * AGENT 应用一轮最多规划几步（{@code 0.11.0}）。
   *
   * <p>★ 与 {@code ToolLoop} 的「工具调用次数上限」是两个闸门：计划步数管"要做什么"， 调用次数管"实际调了几次模型/工具"。两个都在，成本才是可预期的。
   */
  /** 智能体单轮最多拆几步：可按部署调（{@code app.toolkit.agent.max-steps}），默认 8。 */
  @org.springframework.beans.factory.annotation.Value("${app.toolkit.agent.max-steps:8}")
  private int agentMaxSteps = 8;

  /** 智能体一轮任务的总时长上限（秒）：可按部署调，默认 300；应用可覆盖（0.16.0 A3）。 */
  @org.springframework.beans.factory.annotation.Value(
      "${app.toolkit.agent.total-timeout-seconds:300}")
  private int agentTotalTimeoutSeconds = 300;

  /** 候选过采样倍数 —— 过滤（去重 / 缺展示信息）会砍掉几条，按 1× 取会"少给"引用。 */
  private static final int RETRIEVAL_OVERFETCH = 3;

  /**
   * 第五路（问答对）一次最多取几条候选。
   *
   * <p>★ 它不是一个独立的召回通道，而是「给已有候选补几条」—— 取大了会把与问句只是部分重合的 问答对也塞进融合，反而挤掉真正的分段命中。
   */
  private static final int QA_ROUTE_LIMIT = 5;

  /**
   * 指代消解的「对话上文」取最近几条消息（{@code #297}）。
   *
   * <p>★ 2 轮 = 问 / 答 各 2 条（{@code 10 §3.4.3} 同口径）：上文是给<strong>改写</strong>用的，不是给模型的对话记忆 —— 更早的轮次对"它
   * / 这个"这类指代帮不上，反而稀释提示词。
   */
  private static final int RECENT_CONTEXT_MESSAGES = 4;

  /** 「对话上文」里答案截断字数（{@code #297}：问题全量、答案只取前 200 字）。 */
  private static final int RECENT_CONTEXT_ANSWER_CLIP = 200;

  /**
   * 零引用且应用选择「拒答」时的固定文案（{@code #185}）。
   *
   * <p>★ 它是<strong>产品承诺</strong>（{@code 02 FR-02-19-6} / {@code 10 §5}）：没有资料支持时，用户必须能区分
   * 「检索不到」与「模型自由发挥」。所以这句话是能力的一部分，不交给模型去编。
   */
  static final String NO_REF_REFUSAL =
      "未在已绑定的知识库中检索到与这个问题相关的资料，因此不作回答。" + "可以补充或调整知识库资料，或把「无引用策略」改为「自由回答」后再试。";

  private final ChatTurnStore turns;
  private final SegmentSearchPort segmentSearch;
  private final AccessScopePort accessScope;
  private final ChatStreamPort chatStream;
  private final ChatStopSignal stopSignal;
  private final ChatStreamProperties properties;

  /**
   * 通用会话设置（初始提示词）的读取口。
   *
   * <p>★ 用 <b>setter 可选注入</b>而不是构造器参数：本类有一个 7 参数的测试构造器被大量用例使用，
   * 加必选构造参数会一次改穿所有测试；而这条依赖在测试环境里**确实可以没有** （没有 cv_chat_settings 那一行时行为等同于"不加提示词"，与改造前逐字一致）。
   */
  private ChatPolicyResolver policyResolver;

  /** 提问桥（社区工具集 AskUserQuestion）；单测不装配时为 null，工具会走「没有界面」兜底。 */
  private AskQuestionService askQuestionService;

  /**
   * @param resolver 解析器（可空 = 不加系统提示词，测试环境即如此）
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setPolicyResolver(ChatPolicyResolver resolver) {
    this.policyResolver = resolver;
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setAskQuestionService(AskQuestionService service) {
    this.askQuestionService = service;
  }

  /**
   * 向量化端口（{@code #185} 的 VECTOR / HYBRID 检索）。
   *
   * <p>★ 与 {@link #setPolicyResolver} 同一形状的 <b>setter 可选注入</b>：本类的两个构造器被大量测试依赖，
   * 不改构造器参数列表；而这条依赖在测试环境里<strong>确实可以没有</strong>（不设时 VECTOR 模式按"未装配" 抛 {@link
   * IllegalStateException} ⇒ 零引用，绝不静默退回全文）。
   */
  private EmbeddingPort embeddingPort;

  /**
   * @param embeddingPort 向量化端口（可空 = 未装配向量模型，VECTOR 检索不可用）
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setEmbeddingPort(EmbeddingPort embeddingPort) {
    this.embeddingPort = embeddingPort;
  }

  /**
   * 工具调用的两件依赖（{@code 0.10.x} · S4）。
   *
   * <p>★ 两个都<strong>可选</strong>，与 {@link #setEmbeddingPort} 同一形状：本类构造器被大量测试直接调用，
   * 加必选参数会改穿所有用例；而"没有工具"在测试环境里是<strong>正常的默认</strong>。
   *
   * <p>★ 判据是「<strong>工具表为空 ⇒ 走原来的流式路</strong>」：{@code NoopToolRegistry} 恒返回空，
   * 所以未启用工具时，这一批代码对既有问答链路<strong>零影响</strong>（字节形状也不变）。
   */
  private ChatPort chatPort;

  private ToolRegistry toolRegistry;

  /** 应用绑定的工具（S7 工具绑定）。{@code required = false}：单元测试不接容器时保持 null。 */
  private AssistantToolPort assistantTools;

  /** 工具调用留痕（S5）。{@code required = false}：单元测试直接 new，不接容器时保持 null。 */
  private ToolInvocationPort toolInvocations;

  /**
   * 智能体任务留痕（{@code 0.11.0}）。
   *
   * <p>★ 没装配时 `AGENT` 应用仍按单轮 `ToolLoop` 跑 —— 不因为"记不了任务"就不执行。
   */
  private AgentTaskPort agentTasks;

  /**
   * @param chatPort 工具循环用来调模型的非流式端口（可空 = 未装配 ⇒ 不启用工具循环）
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setChatPort(ChatPort chatPort) {
    this.chatPort = chatPort;
  }

  /**
   * @param toolRegistry 工具注册表（可空 = 未装配 ⇒ 不启用工具循环）
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setToolRegistry(ToolRegistry toolRegistry) {
    this.toolRegistry = toolRegistry;
  }

  /**
   * 注入"应用绑定了哪些工具"（S7）。空集合 = 应用没绑工具（不是"不知道"），见 {@link AssistantToolPort}。
   *
   * @param assistantTools 应用工具绑定（可空 = 未装配 ⇒ 不按应用收窄，与 0.10.x S4 之前的形状一致）
   */
  @Autowired(required = false)
  void setAssistantTools(AssistantToolPort assistantTools) {
    this.assistantTools = assistantTools;
  }

  /**
   * 注入工具调用留痕（S5）。{@code required = false} 的理由与工具注册表相同： 单元测试直接 `new ChatService(...)`，没有这个 setter
   * 调用时工具照跑，只是不落读数。
   */
  @Autowired(required = false)
  void setToolInvocation(ToolInvocationPort port) {
    this.toolInvocations = port;
  }

  /** 注入智能体任务留痕（{@code 0.11.0}）。可空的理由：容器外的单元测试没有这个端口， 而"没有任务表"不应让 AGENT 应用不能对话。 */
  @Autowired(required = false)
  void setAgentTasks(AgentTaskPort port) {
    this.agentTasks = port;
  }

  /**
   * 查询理解（{@code #297}）—— 检索前先把问题改写 / 拆成子问题。
   *
   * <p>★ 与 {@link #setEmbeddingPort} 同一形状的 <b>setter 可选注入</b>：不改构造器参数列表（那两个构造器 被 7 个脱离容器的测试直接调用）。
   * {@code null} = 未装配 ⇒ 走旧的单路检索，与 {@code queryCount=0} 同一条早退路径、行为逐字一致。
   *
   * <p>★★ 接进来的原因（{@code #297}）：此前查询理解只被检索测试页用（{@code RetrievalService}）， 问答链路四次检索全用原句 ⇒
   * 追问「它要谁签字」拿"它要谁签字"去检索，答非所问； 且应用配置页那三个输入框（条数 / 拆分 / 子问题上限）存了从来没被问答消费过。
   */
  private QueryUnderstandingPort queryUnderstanding;

  /**
   * @param queryUnderstanding 查询理解服务（可空 = 未装配 ⇒ 单路原句检索，与今天逐字一致）
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setQueryUnderstanding(QueryUnderstandingPort queryUnderstanding) {
    this.queryUnderstanding = queryUnderstanding;
  }

  /**
   * 出站闸门（{@code #72}）—— ★ 它与 {@link AccessScopePort} 上的密级<strong>不是一回事</strong>：
   * 后者回答"我能读哪些"（谁能看），本端口回答"读到的东西允许发到这个模型吗"（能发到哪）。 两者<strong>正交</strong>：一个高密级分段可以合法地被本地模型读，但不得被发去外部
   * API。
   */
  /**
   * 多跳的触发阈值：命中数少于它就算"没答够"（与 {@code RetrievalService.HOP_MIN_HITS} 同值）。
   *
   * <p>★ 两处不一致的症状是"命中测试开了多跳、问答却没触发"，而两边都不会报错。
   */
  private static final int HOP_MIN_HITS = 3;

  private final ModelEgressPort modelEgress;

  /**
   * 多跳迭代（{@code #283}）。{@code null} = 不启用（测试与"没有检索"的构造路径）。
   *
   * <p>★ 它原先只挂在命中测试上（{@code HitTestQuery}），落库的检索参数里根本没有多跳两格 —— 于是"命中测试能开、真实问答永远不跑"。{@code #283}
   * 把两格加进 {@code RetrievalParams} 并把判定接在这里，才让那个开关真的对问答生效。
   */
  private final HopDeciderPort multiHop;

  /**
   * 第五路：问答对（0.9.9）。{@code null} = 这一路没接（脱离容器构造的测试就是这样）。
   *
   * <p>★ 走 setter 注入而不是构造器参数：本类的两个构造器已被多处测试直接 {@code new}， 加一个参数就要全改，而"这一路可选"是它的定义，不是它的编译期属性。
   */
  private SegmentRetrievalPort retrievalService;

  /** 链路账（C6）；{@code null} = 没装配，整条链退化成 noop。 */
  private TraceStore traceStore;

  /**
   * 检索服务（`#378` 收口之后，对话与命中测试走的是同一段策略）。
   *
   * <p>★ 走 setter 而不是构造器参数：两个构造器已被多处测试直接 {@code new}，加参数就得全改； 而那些测试里只有一部分真的走到检索。未装配时 {@link
   * #retrieve} 会显式报错，不会静默成"零引用"。
   */
  @Autowired(required = false)
  public void setRetrievalService(SegmentRetrievalPort retrievalService) {
    this.retrievalService = retrievalService;
  }

  @Autowired(required = false)
  public void setTraceStore(TraceStore traceStore) {
    this.traceStore = traceStore;
  }

  /**
   * 「猜你想问」的并行开关（`#285`）。
   *
   * <p>★ 为什么用 setter 而不是构造器参数：本类的两个构造器已经被 7 个"脱离容器"的测试直接调用， 再往构造器里加一格就要改 7 个文件 ——
   * 而这一格是**可选能力**（`null` ⇒ 不猜）， 用 setter 注入能让"没注入 = 关"这件事在测试里天然成立。
   *
   * <p>★ 默认关的理由见 {@link SuggestionService#guessAndPersist}：它换质量换速度。
   */
  private SuggestionService suggestions;

  /**
   * 长期记忆的召回（0.9.0）。
   *
   * <p>★ 与 {@link #suggestions} 同样用 <strong>setter 注入且 {@code required = false}</strong>：本类的单元测试都是
   * {@code new ChatService(...)} 脱离容器构造，没有这一步调用 ⇒ 字段保持 {@code null}，记忆那一支天然关闭， 既有测试的行为逐字不变。
   *
   * <p>★★ 但"没接"与"接上但没召回"必须可区分：{@link #memoryBlockOf} 在字段为 {@code null} 时不打日志（那是装配态）， 而在 {@code
   * recall} 里 skip 时会带 {@code skipReason}（那是运行态）。
   */
  private MemoryRetriever memoryRetriever;

  /**
   * 对话结束后的记忆抽取（0.9.0）。
   *
   * <p>★ 它自己是<strong>异步</strong>的：{@link MemoryExtractionRunner#submit} 把"抽一次模型 + 写几条
   * 记忆"整段搬到虚拟线程上，调用方拿到 {@code CompletableFuture} 立刻返回。原本这里直接持有 {@code MemoryExtractor} + {@code
   * MemoryService} 并同步调用，代价是<strong>聊天线程被按在 20 秒 超时的抽取上</strong> —— 回答早已落库，用户看不到延迟，但并发一上来就是线程排队。
   */
  private MemoryExtractionRunner memoryExtraction;

  /**
   * 会话临时附件的读半边（{@code #187} 判据 4 的补口）—— 只用来问一句"这一轮有没有附件"。
   *
   * <p>★ 与 {@link #suggestions} / {@link #memoryRetriever} 同一个形状：<strong>setter 注入且 {@code required
   * = false}</b>，因为本类的两个构造器被大量"脱离容器"的测试直接调用，再往构造器里加一格就要改七八个文件；而这里 {@code null} 的语义是明确的 ——
   * "没有附件判定能力" ⇒ 一律按"没有附件"处理，行为与改造前逐字一致。
   *
   * <p>★★ 为什么不能从 {@link RetrievalScope} 推：问答链路里 {@code conversationId} <strong>每一轮</strong>都有值， 所以
   * {@code hasConversationScope()} 恒真，它证明不了"用户传了附件"（见 {@link RetrievalScope} 的类注释）。
   */
  private ConversationAttachmentPort conversationAttachments;

  /** 并行开关本身（`app.chat.suggestions.parallel`，默认 false）。 */
  @Value("${app.chat.suggestions.parallel:false}")
  private boolean parallelSuggestions;

  /**
   * {@code #65} 的查询侧上下文窗口：命中段的<strong>邻座正文</strong>拼进"给模型的上下文"。
   *
   * <p>★ 缺省关 —— 凡是"在问答主链路上多一次数据库查询"的开关，缺省必须与不做这件事一致。
   */
  @Value("${app.chat.retrieval.neighbor-context.enabled:false}")
  private boolean neighborContextEnabled;

  @Value("${app.chat.retrieval.neighbor-context.before:1}")
  private int neighborBefore;

  @Value("${app.chat.retrieval.neighbor-context.after:1}")
  private int neighborAfter;

  /**
   * {@code #85} 出站 PII 掩码：检索正文拼进提示词之前，把身份证/手机号/银行卡/邮箱打码。
   *
   * <p>★ 缺省<strong>开</strong>：它只改“发给上游的那一份”，不改引用快照、不改用户看到的原文，失败模式也只是
   * 少打几个码；与“在问答链路上多一次查询”的开关（缺省关）不是同一类。
   */
  @Value("${app.chat.pii-mask.enabled:true}")
  private boolean piiMaskingEnabled;

  /** 审计端口（{@code #85} 留痕用）。缺席时（测试/裁剪容器）只打日志，不影响问答。 */
  private AuditLogPort auditLog;

  /**
   * 拼进「参考资料」的正文总字数上限（{@code #1.8} 的上下文预算闸门）。
   *
   * <p>★★ 为什么必须有这一格：引用正文原先**没有任何上限** —— `topN` 条 × 每条段长（会话附件最多 1200 字）再叠加邻座段落，
   * 在窗口小的模型上会顶到上下文上限。顶了之后的表现取决于上游（400 或静默截断），界面上只看到「回答失败 / 答一半」， 而**真正的原因（太长）一个字都不显示**。
   *
   * <p>★ 取值口径：**按你用的模型窗口调**。粗算法 = 窗口 token × 0.6（给输出、历史、系统提示词留余量）； 8k 窗口建议 3000、32k 建议
   * 8000（默认）、128k 建议 20000。设 0 或负数 = 不限制（回到改造前行为）。
   *
   * <p>★ 为什么不用模型的 `contextWindow` 自动算：那一列对**向量模型恒为 null**，对话模型也常见缺值； 自动算的失败形态是"悄悄按 0
   * 裁"（比不裁更糟）。配置是显式的，读不到就不限制 —— 与 `MaxCharsResolver` 的 「配置是上限，模型能力是更硬的上限」同一思路，只是这里没有可信的模型值。
   */
  @Value("${app.chat.retrieval.reference-budget-chars:8000}")
  private int referenceBudgetChars = 8000;

  /** 预算不够时，最后一条正文至少留这么多字才有意义（再少就整条丢掉）。 */
  private static final int MIN_REFERENCE_CLIP_CHARS = 200;

  /**
   * 给测试用的预算注入口（包可见，与 {@link #setPolicyResolver} 同一形状）。
   *
   * <p>★ 生产路径走 {@code @Value}；测试里 {@code @Value} 不生效（脱离容器 new 出来的对象字段是初始化值），
   * 所以要有一个显式入口，否则"预算裁剪"这条只能用真配置去测。
   */
  void setReferenceBudgetChars(int referenceBudgetChars) {
    this.referenceBudgetChars = referenceBudgetChars;
  }

  /** 猜你想问的异步执行器：它的失败不能影响主回答，所以必须是独立线程（不能用调用方的线程）。 */
  private java.util.concurrent.Executor suggestionExecutor =
      java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

  /**
   * 多轮上下文的硬上限（条数，含用户与助手）。
   *
   * <p>★ 20 条 ≈ 10 轮问答，与 ROADMAP §2.2 A6 的「10 轮」对齐。 ★ 窗口口径的**最终定稿在 #65**（按轮数还是 token 预算）；这里是保守实现，
   * 目的只是让"上下文无限长"不把首字延迟拖垮。定稿后应改成按 token 预算。
   */
  private static final int MAX_HISTORY_MESSAGES = 20;

  /**
   * 生产装配用的构造器。
   *
   * <p>★ 显式 {@code @Autowired}：本类有<strong>两个</strong>构造器（下面那个给脱离容器的测试用）， 而"两个构造器且都不标注"时 Spring
   * 的行为是"要么找无参、要么失败"—— 那个失败的报错是 {@code No default constructor found}，与真实原因（"该选哪个"）看起来毫无关系
   * （本批实测踩到过）。
   */
  @Autowired
  public ChatService(
      ChatTurnStore turns,
      SegmentSearchPort segmentSearch,
      AccessScopePort accessScope,
      ChatStreamPort chatStream,
      ChatStopSignal stopSignal,
      ChatStreamProperties properties,
      ModelEgressPort modelEgress,
      HopDeciderPort multiHop) {
    this.turns = turns;
    this.segmentSearch = segmentSearch;
    this.accessScope = accessScope;
    this.chatStream = chatStream;
    this.stopSignal = stopSignal;
    this.properties = properties;
    this.modelEgress = modelEgress;
    this.multiHop = multiHop;
  }

  /**
   * 注入「猜你想问」（`#285`）。
   *
   * <p>★ {@code required = false}：本类的单元测试都是直接 `new ChatService(...)`，不走容器 ⇒ 没有这个 setter
   * 调用，`suggestions` 保持 `null`，并行分支天然关闭。
   */
  /**
   * 注入审计端口（{@code #85}）。{@code required = false} 的理由同 {@link #setSuggestions}：
   * 脱离容器构造的单元测试拿不到它，此时提问/掩码只打日志。
   *
   * <p>★ 用 setter 而不是字段注入：架构闸门禁止字段注入（{@code ModuleBoundaryTest}）。
   */
  @Autowired(required = false)
  public void setAuditLog(AuditLogPort auditLog) {
    this.auditLog = auditLog;
  }

  @Autowired(required = false)
  public void setSuggestions(SuggestionService suggestions) {
    this.suggestions = suggestions;
  }

  /**
   * 注入会话附件的读半边（只回答"这一轮有没有附件"）。
   *
   * <p>★ {@code required = false} 的理由同 {@link #setSuggestions}：脱离容器构造的测试拿不到它， 而"拿不到 ⇒
   * 当作没有附件"正是改造前的行为，既有断言逐字不变。
   */
  @Autowired(required = false)
  public void setConversationAttachments(ConversationAttachmentPort conversationAttachments) {
    this.conversationAttachments = conversationAttachments;
  }

  /**
   * 注入长期记忆（0.9.0）：召回 + 异步抽取。
   *
   * <p>★ 两者一起注入：它们是同一个能力的读半边与写半边，只接一半的系统更难解释（"能记住但不记得用" / "用了但从没记下"）。
   *
   * <p>★ 写半边只依赖 {@link MemoryExtractionRunner}（它内部持有抽取器与写入口）： 这样"抽取在哪条线程上跑"对 {@code ChatService}
   * 是一个不透明的决定，改异步不必再动本类。
   *
   * <p>★ {@code required = false}，理由见字段 javadoc。
   */
  @Autowired(required = false)
  public void setMemories(
      MemoryRetriever memoryRetriever, MemoryExtractionRunner memoryExtraction) {
    this.memoryRetriever = memoryRetriever;
    this.memoryExtraction = memoryExtraction;
  }

  /**
   * 用契约默认时序构造（{@link ChatStreamProperties#defaults()}）。
   *
   * <p>★ 给"脱离容器"的测试用：本类的判据里有两条<strong>不需要数据库</strong> （断开路径的两帧顺序、心跳与闲置超时的时序），而它们要的是一个真跑的 {@code
   * ChatService}， 不是一堆 mock。少一个参数就少一处要造的东西。
   *
   * <p>★★ 出站闸门的那一档（{@code #72}）在这里<strong>不能用"恒放行"兜底</strong> —— 那会让"闸门没接"与"闸门放行"读数一模一样（{@code
   * silent-failure} 的形状）。所以本构造器 <strong>要求调用方显式给出</strong> {@link ModelEgressPort}：测试要么给一个明确的
   * "都允许"（那是一次有意的声明），要么给一个具体的上限。
   */
  public ChatService(
      ChatTurnStore turns,
      SegmentSearchPort segmentSearch,
      AccessScopePort accessScope,
      ChatStreamPort chatStream,
      ChatStopSignal stopSignal,
      ModelEgressPort modelEgress,
      HopDeciderPort multiHop) {
    this(
        turns,
        segmentSearch,
        accessScope,
        chatStream,
        stopSignal,
        ChatStreamProperties.defaults(),
        modelEgress,
        multiHop);
  }

  /**
   * 一轮问答的入参（契约 {@code ChatStreamOptions} 的服务端那一半）。
   *
   * <p>★ 刻意<strong>不</strong>含 {@code attachmentIds} / {@code thinking} / {@code mode} / {@code
   * targetMessageId}： 契约里有它们，但本批不落（附件 / 重生成 / 继续生成各有自己的批次），收进来不用就是一个"看起来支持了"的假象。
   *
   * @param appId 应用 id（可空 = 通用问答）
   * @param conversationId 会话 id（可空 = 新建）
   * @param question 提问（非空）
   * @param userId 当前登录用户（★ 从 JWT 的 {@code sub} 取）
   */
  public record ChatRequest(
      UUID appId, UUID conversationId, String question, UUID userId, Boolean rerankListwise) {

    /** 不带请求级开关的老签名：{@code rerankListwise} 缺省 = 跟随应用 / 全局。 */
    public ChatRequest(UUID appId, UUID conversationId, String question, UUID userId) {
      this(appId, conversationId, question, userId, null);
    }
  }

  /**
   * 一轮的启动结果：<strong>落库读数 + 真正要问的问题</strong>。
   *
   * <p>★★ 为什么必须把 {@code question} 一起返回：{@link ChatMode#REGENERATE} 的问题
   * <strong>来自库里</strong>（那一条回答之前最近的用户消息），请求体里的 {@code question}
   * 不表达任何新意图。若调用方仍用请求体那个，重新生成会用一个无关的问题去答 —— 而界面上它看起来只是"重生成了一次"。
   *
   * @param turn 落库读数（{@code REGENERATE} 时 {@code assistantMessageId} 是<strong>被覆盖的那条</strong>）
   * @param question 送进模型的问题（★ 调用方必须用它）
   */
  public record StartedTurn(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs) {

    /**
     * 不是续写的那种（{@code NEW} / {@code REGENERATE}）。
     *
     * <p>★ 留着两参构造器不是因为"省事"：这两个模式的读数里<strong>没有</strong>"已写内容"这个东西， 让它们构造一个 {@code null} 比让每个调用点都写一遍
     * {@code null} 更能说明这一点。
     */
    public StartedTurn(ChatTurnWriter.PreparedTurn turn, String question) {
      this(turn, question, null, null);
    }
  }

  /**
   * 按<strong>模式</strong>启动一轮（契约 {@code mode} + {@code targetMessageId}）。
   *
   * <p>★ 这是 {@link #startTurn} 的超集：{@code NEW}/{@code null} 走原来那条路， 读数与行为<strong>一个字节都不变</strong>。
   *
   * @param request 一轮的入参
   * @param mode 生成模式（{@code null} ⇒ {@code NEW}）
   * @param targetMessageId 重生成的目标助手消息（{@code REGENERATE} 必填）
   * @return 落库读数 + 真正要问的问题
   * @throws cn.lincoln.aiplatform.platform.domain.BusinessException {@code CONTINUE} 缺 {@code
   *     targetMessageId}（400）· {@code REGENERATE} 缺 {@code targetMessageId}（400）· 目标消息看不见（404）
   */
  public StartedTurn startTurn(ChatRequest request, ChatMode mode, UUID targetMessageId) {
    ChatMode effective = mode == null ? ChatMode.NEW : mode;
    if (effective == ChatMode.CONTINUE) {
      // ★ 续写：接着 targetMessageId 那条回答**已经写出的那段**继续（不新增消息、不重新检索）。
      //   三条定死的取舍见 ChatTurnWriter#prepareContinue 与 ROADMAP §11.65.3 ③b。
      if (targetMessageId == null) {
        throw new BusinessException(
            ErrorCode.BAD_REQUEST, "续写必须给出 targetMessageId", "请指明要接着哪一条回答继续写");
      }
      ChatTurnWriter.Continuing continuing =
          turns.prepareContinue(targetMessageId, request.userId());
      return new StartedTurn(
          continuing.turn(),
          continuing.question(),
          continuing.alreadyWritten(),
          continuing.references());
    }
    if (effective == ChatMode.NEW) {
      ChatTurnWriter.PreparedTurn turn = startTurn(request);
      return new StartedTurn(turn, request.question().strip());
    }
    if (targetMessageId == null) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "重新生成必须给出 targetMessageId", "请指明要重新生成哪一条回答");
    }
    ChatTurnWriter.PreparedTurn turn = turns.prepareRegenerate(targetMessageId, request.userId());
    // ★ 问题**从库里取**（那一条回答之前最近的用户消息），不能用请求体里的
    return new StartedTurn(turn, regenerateQuestionOf(turn));
  }

  /**
   * 取"重新生成时要问的问题" —— 由 {@link ChatTurnWriter#prepareRegenerate} 已经确定， 这里只负责把它从落库读数里读出来。
   *
   * <p>★ 为什么要绕一次、而不是让 {@code prepareRegenerate} 直接返回 {@code (turn, question)}： 那个方法的返回值是 {@code
   * PreparedTurn}（既有类型，多处消费），改它会牵动所有调用点； 而本类是唯一需要这句话的地方。★ 代价是**多一次库读**，但那一次读与 {@code
   * prepareRegenerate} 内部的判定走的是同一个方法（{@code preceding}），不会分叉。
   */
  private String regenerateQuestionOf(ChatTurnWriter.PreparedTurn turn) {
    return turns.questionOf(turn.userMessageId());
  }

  /**
   * 事件出口。
   *
   * <p>★ 叫 {@code onEvent} 而不是 {@code write}：生产实现是"写帧 + flush"，测试实现是"记下一条"。
   * 本层只保证"每一条事件都经过这里一次、且顺序就是装配顺序"。
   */
  @FunctionalInterface
  public interface EventSink {

    /**
     * 消费一条事件（含心跳）。
     *
     * @param event 装配器产出的事件（顺序即 wire 顺序）
     * @throws UncheckedIOException 连接已断开 —— {@code DISCONNECT} 唯一的观测方式
     */
    void onEvent(StreamEvent event);
  }

  /**
   * 开始一轮（取会话 / 建消息 / 定模型；看不见 ⇒ 404）。
   *
   * @throws BusinessException 会话或应用看不见（{@code 404}）· 没有可用对话模型（{@code 400}）· 空提问（{@code 400}）
   */
  public ChatTurnWriter.PreparedTurn startTurn(ChatRequest request) {
    if (request.question() == null || request.question().isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "问题不能为空", "请输入你想问的内容");
    }
    return turns.prepare(
        request.conversationId(),
        request.appId(),
        request.question().strip(),
        request.userId(),
        request.rerankListwise());
  }

  /**
   * 应用调试的一轮（{@code #184}）—— <strong>不落任何正式会话记录</strong>。
   *
   * <h3>★★ 为什么它必须走同一套编排</h3>
   *
   * <p>{@code BR-02-08}：调试结果只有在"与正式问答同配置"时才可信。所以这里不新写一条问答链，而是：
   *
   * <ol>
   *   <li>由 {@link ChatTurnStore#prepareDebug} 走与正式轮<strong>同一段</strong>应用映射（模型 / 知识库 / 角色 / 检索参数）；
   *   <li>复用同一个 {@link #retrieve}（阈值 / TopN / 无引用策略与线上同源）；
   *   <li>复用同一个 {@link #promptOf} 与 {@link ChatStreamPort}。
   * </ol>
   *
   * <h3>★★ 它<strong>不</strong>写 {@code cv_conversation} / {@code cv_message}</h3>
   *
   * <p>整条路径没有一次 {@code prepare} / {@code flush} / {@code finish}：{@code prepareDebug} 只读应用，
   * 检索是只读，模型端口不碰库。判据见 {@code AssistantDebugHttpTest}：调试前后两张表的行数不变。
   *
   * @param appId 应用 id（看不见 ⇒ 404，与正式轮同一条口径）
   * @param question 调试问题（非空）
   * @return 答案 + 引用 + 耗时 + 用量（{@code tokens = null} 表示上游没有上报，不是 0）
   * @throws BusinessException 应用不存在 / 不可见（404）· 空问题（400）· 上游失败（502）
   */
  public DebugAnswer debugTurn(UUID appId, String question) {
    return debugTurn(appId, question, null);
  }

  /**
   * 同上，但可以带一段"人工置入的上下文"。
   *
   * <p>★ 这条路径<strong>不检索</strong>：{@code context} 非空时直接把它拼在问题之后， 用于评测里控制 A/B 上下文（D7 预跑），也用于排障
   * "只测模型、不测检索"。它同样不写会话记录，不产生引用。
   */
  public DebugAnswer debugTurn(UUID appId, String question, String context) {
    return runDebug(appId, question, null, context);
  }

  /**
   * 对比调试：<strong>同一个问题</strong>跑两次 —— 一次用已保存的角色设定，一次用请求里带的那一版。
   *
   * <h3>★ 它为什么不算「请求体里收配置」（{@code BR-02-08} 的边界）</h3>
   *
   * <p>那条禁令要防的是「调试时用 A、线上用 B」：把请求体里的配置当<strong>唯一</strong>输入，于是调试结果看起来正常、 线上却是另一套。这里的语义相反 ——
   * <strong>两份都跑、两份都返回</strong>，并且明确标出哪份是已保存的。 请求体里那份<strong>不落库、不影响后续任何一轮</strong>，它只作为对照项存在。
   *
   * <p>★ 若草稿与已保存的逐字相同（或草稿为空），<strong>只跑一次</strong>：返回的 {@code draft} 为 {@code null}、 {@code
   * draftRan = false}。省下的是一次没有意义的模型调用，而不是"忘了跑"。
   *
   * @param appId 应用 id（看不见 ⇒ 404，同 {@link #debugTurn}）
   * @param question 调试问题（非空）
   * @param draftRolePrompt 表单里还没保存的角色设定（可为 null / 空 ⇒ 视为没改动）
   * @return 已保存那份的答案 + 草稿那份的答案（没跑时为 null）
   */
  public DebugComparison debugCompare(UUID appId, String question, String draftRolePrompt) {
    return debugCompare(appId, question, draftRolePrompt, null);
  }

  /**
   * 同上，但基线可以用指定的一版角色设定（评测里选历史版本做对照）。
   *
   * @param baselineRolePrompt 对照用的角色设定；null / 空白 ⇒ 用应用当前生效的那版
   */
  public DebugComparison debugCompare(
      UUID appId, String question, String draftRolePrompt, String baselineRolePrompt) {
    requireDebugQuestion(question);
    String trimmed = question.strip();
    // ★ 只 prepare 一次：两次调试除角色设定外必须完全同源（模型、库、检索参数都一样），
    //   否则"两次结果不同"就分不清是提示词的功劳还是别的东西变了。
    ChatTurnWriter.PreparedTurn turn = turns.prepareDebug(appId, trimmed);
    String draft = draftRolePrompt == null ? "" : draftRolePrompt.strip();
    // 基线：给了就用给的那一版（评测可以选历史版本），没给就用应用当前生效的那版。
    String baselineOverride =
        baselineRolePrompt == null || baselineRolePrompt.isBlank()
            ? null
            : baselineRolePrompt.strip();
    String baseline;
    if (baselineOverride != null) {
      baseline = baselineOverride;
    } else {
      baseline = turn.rolePrompt() == null ? "" : turn.rolePrompt().strip();
    }
    DebugAnswer savedAnswer = runDebug(turn, trimmed, baselineOverride);
    if (draft.isEmpty() || draft.equals(baseline)) {
      return new DebugComparison(savedAnswer, null, false);
    }
    return new DebugComparison(savedAnswer, runDebug(turn, trimmed, draft), true);
  }

  private void requireDebugQuestion(String question) {
    if (question == null || question.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "调试问题不能为空", "请输入要调试的问题");
    }
  }

  private DebugAnswer runDebug(UUID appId, String question, String roleOverride, String context) {
    requireDebugQuestion(question);
    String trimmed = question.strip();
    return runDebug(turns.prepareDebug(appId, trimmed), trimmed, roleOverride, context);
  }

  private DebugAnswer runDebug(
      ChatTurnWriter.PreparedTurn turn, String trimmed, String roleOverride) {
    return runDebug(turn, trimmed, roleOverride, null);
  }

  private DebugAnswer runDebug(
      ChatTurnWriter.PreparedTurn turn, String trimmed, String roleOverride, String context) {
    UUID appId = turn.appId();
    long startedAt = System.nanoTime();
    RetrievalParams retrieval = effectiveRetrieval(turn);
    // ★ 调试链路不写库、没有会话历史 ⇒ 对话上文传 null（#297 的指代消解只在正式链路生效）
    // ★ 应用调试轮不消费 notice：它返回的是结构化结果（refs + 拒答判定），
    //   没有一条给终端用户看的"原因"通道。留在这里会让调用方以为该显示它。
    List<SourceRef> refs;
    String prompt;
    String contextBlock = context == null ? "" : context.strip();
    if (contextBlock.isEmpty()) {
      RetrievalOutcome outcome =
          retrieve(trimmed, turn.kbIds(), null, turn.modelId(), retrieval, null);
      refs = outcome.refs();

      if (refuses(refs, retrieval)) {
        log.info("应用 {} 的调试命中零引用且策略为 REFUSE ⇒ 直接回拒答文案", appId);
        return new DebugAnswer(NO_REF_REFUSAL, refs, elapsedMs(startedAt), null);
      }

      prompt =
          promptOf(
              trimmed,
              outboundRefs(refs, turn.conversationId()),
              systemPromptOrNull(turn, roleOverride));
      auditInjection(refs, java.util.Map.of(), turn.conversationId());
    } else {
      // ★ 人工置入上下文：不检索、不拒答、不产生 refs。格式与检索上下文刻意不同，
      //   防止把"评测置入的材料"误读成平台真的检索到了这些来源。
      refs = List.of();
      prompt =
          promptOf(trimmed, List.of(), systemPromptOrNull(turn, roleOverride))
              + "\n\n参考资料（调试时人工置入，未经过检索，不产生引用）：\n"
              + contextBlock
              + "\n\n请只依据以上资料回答；每个事实断言后用 [N] 标注它依据的资料编号；"
              + "资料不足时直说资料不足，不要补充资料外的内容。";
    }
    DebugCollector collector = new DebugCollector();
    try {
      chatStream.stream(
          turn.modelId(),
          prompt,
          turn.thinkingEnabled(),
          Duration.ofMillis(properties.idleTimeoutMs()),
          collector);
    } catch (RuntimeException failure) {
      throw new BusinessException(
          ErrorCode.UPSTREAM_UNAVAILABLE,
          "调试生成失败：" + failure.getMessage(),
          "检查模型是否已加载、上游是否可达；本次调试没有写任何会话记录");
    }
    if (collector.failed) {
      throw new BusinessException(
          ErrorCode.UPSTREAM_UNAVAILABLE,
          "调试生成失败：" + collector.detail,
          "检查模型是否已加载、上游是否可达；本次调试没有写任何会话记录");
    }
    return new DebugAnswer(
        collector.text.toString(), refs, elapsedMs(startedAt), collector.usageTotalOrNull());
  }

  /**
   * 调试结果（{@code POST /assistants/:id/debug} 的响应体）。
   *
   * @param tokens ★ {@code null} = 上游没有上报用量（{@code #142} 之前的生产实现就是这种），<strong>不是 0</strong>
   */
  public record DebugAnswer(String answer, List<SourceRef> refs, long elapsedMs, Integer tokens) {}

  /**
   * 对比调试的结果（{@code POST /assistants/:id/debug/compare} 的响应体）。
   *
   * @param saved 用<strong>已保存</strong>配置跑出来的那一份（始终有值）
   * @param draft 用请求里那版角色设定跑出来的那一份；{@code draftRan = false} 时为 {@code null}
   * @param draftRan 是否真的跑了第二次。★ 为 {@code false} 的原因是"草稿与已保存的逐字相同"，不是失败 ——
   *     前端要据此说「没有改动，不需要对比」，而不是显示一个空栏
   */
  public record DebugComparison(DebugAnswer saved, DebugAnswer draft, boolean draftRan) {}

  /** 零引用时是否应当拒答 —— <strong>唯一</strong>的判定（流式与调试两条路都读它）。 */
  private static boolean refuses(List<SourceRef> refs, RetrievalParams retrieval) {
    return refs.isEmpty() && retrieval.noRefStrategy() == NoRefStrategy.REFUSE;
  }

  /**
   * 这一轮真正生效的检索参数 —— {@code #185} 的"应用值 vs 平台值"<strong>唯一</strong>选择点。
   *
   * <p>★ 应用有绑定就用应用的（即使值是默认值）；通用问答（应用为 null）才回落平台设置。 不要在三处各判一次（{@code ChatService} / {@code
   * ChatTurnWriter} / 适配器）—— 那正是口径会漂的形状。
   *
   * <p>★ 包可见（不是 {@code private}）是<strong>故意的</strong>：它是纯函数式的（{@code PreparedTurn} → {@code
   * RetrievalParams}，无副作用），请求级三档覆盖（{@code rerankListwise}）就叠在这一行上。 没有一条直接断它的测试，就只能断到"参数对象
   * 能存这个值"，断不到"这一轮真的用了它"—— 于是把 {@code withRerankListwise} 那行删掉，全仓仍然是绿的。
   */
  RetrievalParams effectiveRetrieval(ChatTurnWriter.PreparedTurn turn) {
    RetrievalParams base;
    if (turn.retrieval() != null) {
      base = turn.retrieval();
    } else if (policyResolver == null) {
      base = RetrievalParams.platformDefaults();
    } else {
      base =
          new RetrievalParams(
              // ★ 通用问答的检索模式取自 cv_chat_settings（V128）—— 此前这里写死 FULLTEXT，
              //   于是"从知识库发起的对话只走全文"成了一个看不见的事实。
              //   null 兜底成 FULLTEXT（迁移前的行为）：设置没读到 ≠ 该换一种检索方式。
              policyResolver.retrievalMode() == null
                  ? RetrievalMode.FULLTEXT
                  : policyResolver.retrievalMode(),
              policyResolver.retrievalThreshold(),
              policyResolver.retrievalTopN(),
              // ★ 通用问答没有"无引用策略"这一格 ⇒ 保持既有行为（自由回答）。
              NoRefStrategy.FREE_ANSWER);
    }
    // ★ 请求级覆盖叠在最后：null = 保持应用 / 全局（三档语义）。
    //   放在这里而不是各处调用点，是因为本方法已经是"这一轮到底用什么检索参数"的**唯一出口**。
    return base.withRerankListwise(turn.rerankListwise());
  }

  /**
   * 把这一轮跑到收尾 —— <strong>阻塞</strong>直到 {@code done} 已经交给 {@code sink}。
   *
   * <p>★ 失败路径（断开 / 超时 / 上游报错）<strong>都是正常结局</strong>（各自有终态），所以本方法不抛； 只有"流还没开始"的问题（会话看不见、没有模型）才从
   * {@link #startTurn} 抛出去。
   *
   * @param turn 落库读数
   * @param question 用户提问（进提示词）
   * @param sink 事件出口（断线时由它抛异常）
   */
  public void streamTurn(ChatTurnWriter.PreparedTurn turn, String question, EventSink sink) {
    streamTurn(turn, question, null, sink);
  }

  /**
   * 带"续写起点"的那条入口（契约 {@code ChatMode.CONTINUE}）。
   *
   * <p>★ {@code continueFrom} 非空 ⇒ 本轮<strong>不检索</strong>：那一轮的引用已经绑在被续写的那条 消息上（{@code
   * bindReferences} 只能绑一次，第二次会抛），重新检索会换掉"当时看到的那批来源"， 而后半段若再冒出新的 {@code
   * segment_id}，读者会看到一条回答的上下两半引用自不同批材料。
   *
   * @param turn 落库读数
   * @param question 这一轮原来的问题
   * @param continueFrom 已经写出的正文（{@code null} = 不是续写）
   * @param sink 事件出口
   */
  public void streamTurn(
      ChatTurnWriter.PreparedTurn turn, String question, String continueFrom, EventSink sink) {
    streamTurnWithTerminalGate(turn, question, continueFrom, null, sink, TerminalGate.NONE);
  }

  /**
   * 续写专用入口：把"被续写那条消息上已有的引用"一并带进来。
   *
   * <p>★ 为什么要带：装配器有一条硬规矩 —— 第一个 {@code delta} 之前必须已经发过 {@code refs} 帧（否则正文里的 {@code [N]}
   * 会先出现而没有引用可点）。续写不重新检索，于是它必须把 <strong>原来那批</strong>引用再发一次；不发就是"这一轮没有 refs"，装配器直接判失败。
   *
   * @param continueFrom 已经写出的正文（{@code null} = 不是续写）
   * @param continueRefs 原消息的引用快照（可为 {@code null} = 这批引用从来没到过）
   * @param sink 事件出口
   */
  public void streamTurn(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs,
      EventSink sink) {
    streamTurn(turn, question, continueFrom, continueRefs, null, sink);
  }

  /**
   * 续跑一档（{@code 0.11.0 · A6}）：{@code resumeTaskId} 非空 = 从那个任务的暂停处接着跑。
   *
   * <p>★ 它不改 {@code turn}：落库读数是"这一轮消息"的，任务只是跑法不同。让 turn 带上任务 id 会让 {@code ChatTurnWriter}
   * 也依赖任务概念，而任务属于 toolkit 层的执行形状。
   */
  public void streamTurn(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs,
      UUID resumeTaskId,
      EventSink sink) {
    streamTurn(turn, question, continueFrom, continueRefs, resumeTaskId, null, sink);
  }

  /**
   * 带「显式挂载产物」的一档（{@code 0.14.0 · B2}）。
   *
   * <p>★ {@code mountedArtifactIds == null} = 旧客户端，保留“自动带上一轮产物名”的行为； 空列表 = 明确不带；非空 =
   * 只带这些（服务端按本会话校验）。
   */
  public void streamTurn(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs,
      UUID resumeTaskId,
      List<UUID> mountedArtifactIds,
      EventSink sink) {
    streamTurnWithTerminalGate(
        turn,
        question,
        continueFrom,
        continueRefs,
        resumeTaskId,
        mountedArtifactIds,
        sink,
        TerminalGate.NONE);
  }

  /**
   * "第二个收尾入口"的把手（生产装配传 {@link TerminalGate#NONE}）。
   *
   * <p>★★ 它<strong>不是</strong>一个测试开关：本方法<strong>不读</strong>任何标志、<strong>不判</strong>任何模式 ——
   * 它只是把"收尾入口"这个已经存在的东西<strong>交出去</strong>。交出去是必须的，因为"恰好一次终态"这道守卫 （{@link
   * Run#terminalTaken}）防的是<strong>第二个调用方</strong>，而在收尾只由 {@code awaitTerminal}
   * 调一次的今天，那个调用方在<strong>当前可达路径上不存在</strong> ⇒ 那道守卫无法被证伪。
   *
   * <p>★ 因此这里是"给链路开一个可控的测试出口"的落点，开的形状是<strong>依赖替换</strong>： 生产装配走的 {@link #streamTurn} 传的是 {@link
   * TerminalGate#NONE}（什么都不做）， 而测试可以传一个"把重入那一刻接住"的实现，在<strong>同一个 {@code Run}</strong> 上再收一次尾 ——
   * 于是被验的是生产里那道 CAS，不是测试自己模拟的一道闸。
   *
   * <p>★ 生产代码里<strong>没有</strong>一行 {@code if (testMode)}：本方法无论谁调，走的都是同一条收尾路径。
   *
   * @param turn 落库读数
   * @param question 用户提问（进提示词）
   * @param sink 事件出口（断线时由它抛异常）
   * @param terminalGate 收尾入口的把手（生产传 {@link TerminalGate#NONE}）
   */
  /**
   * 不带引用快照的那一档（既有调用点与测试用它）。
   *
   * <p>★ 为什么留着：它的语义是"这次没有可沿用的引用"，与续写那条路要的"沿用原引用"是两个 不同的输入。让它在这里显式传 {@code null}，比让每个调用点都写一遍更能说明这一点。
   */
  void streamTurnWithTerminalGate(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      EventSink sink,
      TerminalGate terminalGate) {
    streamTurnWithTerminalGate(turn, question, continueFrom, null, sink, terminalGate);
  }

  void streamTurnWithTerminalGate(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs,
      EventSink sink,
      TerminalGate terminalGate) {
    streamTurnWithTerminalGate(
        turn, question, continueFrom, continueRefs, null, sink, terminalGate);
  }

  /**
   * 带"续跑哪个任务"的那一档（{@code 0.11.0 · A6}）。
   *
   * <p>★ 续跑信息走参数而不是塞进 {@code question}：它决定的是"这一轮怎么跑"（用旧计划）， 而 {@code question} 是"问什么"。混在一起会让计划模型把
   * taskId 当成问题的一部分。
   */
  void streamTurnWithTerminalGate(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs,
      UUID resumeTaskId,
      EventSink sink,
      TerminalGate terminalGate) {
    streamTurnWithTerminalGate(
        turn, question, continueFrom, continueRefs, resumeTaskId, null, sink, terminalGate);
  }

  void streamTurnWithTerminalGate(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      String continueFrom,
      List<SourceRef> continueRefs,
      UUID resumeTaskId,
      List<UUID> mountedArtifactIds,
      EventSink sink,
      TerminalGate terminalGate) {
    final boolean continuing = continueFrom != null;
    long startedAtNanos = System.nanoTime();
    StreamAssembler assembler =
        new StreamAssembler(
            turn.assistantMessageId().toString(),
            new StreamMeta(
                turn.assistantMessageId().toString(),
                turn.traceId(),
                turn.modelLabel(),
                // ★ 这一轮落到哪条会话必须告诉调用方（`#1.8`）：不带 conversationId 的请求会
                //   续写"最近一条同 (人, 应用) 的会话"，集成方只能靠这个字段维护自己的会话状态。
                turn.conversationId() == null ? null : turn.conversationId().toString()));
    TurnTrace trace =
        TurnTrace.begin(
            traceStore,
            turn.traceId(),
            turn.conversationId(),
            turn.appId(),
            turn.assistantMessageId(),
            question);
    Run run =
        new Run(
            assembler, turn.assistantMessageId(), startedAtNanos, sink, mountedArtifactIds, trace);
    // ★ 收尾入口在这里交出去（它只指向同一个 Run 的收尾方法，不含任何判据）
    terminalGate.onSecondTerminal(() -> finishTurn(turn, run, run.pathOf(), upstreamFailed(run)));
    // ★★ 从 `begin` 到 `awaitTerminal` 的整段必须包在 try 里 —— 这一段里任何异常逃出去，就等于
    //   "这一轮没有终态"：库里那条永远停在 GENERATING、界面永远转圈、而且**没有任何错误**。
    //   2026-10-29 那次就是这个形状（上游 ollama 200 且答完，两条消息永久 GENERATING，线程也没了）。
    //   ★ 收尾靠 `Run#terminalTaken` 的 CAS 去重，所以"正常路径已经收过尾"与"异常路径再收一次"
    //     不会写出两次终态。
    Thread heartbeat = null;
    Thread model = null;
    try {
      // ★ meta 先发：前端拿到 messageId 才谈得上"生成中停止"（契约注释原文）
      assembler.begin();
      run.pump();

      // ★★ 检索必须在**调用线程**上跑，不能放进模型线程（第 17 周修掉的一个静默失效）
      //
      //   `retrieve` 读 `accessScope.currentScope().maxClassification()` 当密级上限，而
      //   `currentScope()` 的两个来源**都是 ThreadLocal**：
      //     · `AccessScopeAdapter.DELEGATED`（委派范围：公开面的冻结密级）
      //     · `SecurityContextHolder`（登录面的 JWT）
      //   把它们挪到模型线程上，两条都读不到 ⇒ `nobody()` ⇒ `ceiling == null` ⇒ `retrieve`
      //   走"取不到身份（fail-closed）：一条都不给"那条分支 ⇒ **引用永远为空**。
      //
      //   ★ 症状极具误导性（本项目头号病）：模型照常回答、界面照常显示答案，**只是引用栏永远空着** ——
      //     看起来像"这个知识库里确实没有相关内容"，而真相是"身份没跟过来"。它不会报任何错。
      //   ★ 为什么放在 meta 之后：`meta` 是"能停止"的前提（前端要它的 messageId），别让一次检索拖慢它。
      //   ★ 为什么放在起线程之前：装配器要求"引用先于第一个 delta"，而这里是**唯一**能读到正确范围的地方。
      //
      // ★★ #142 ③：**心跳线程必须在检索开始之前就起**（此前它在 retrieve 之后才起 ⇒ 检索期间一个字节都不发）。
      //
      //   检索可能很慢（长文档 / 多跳），而那段时间里既没有业务帧、也没有心跳帧 —— 前端的闲置计时一路涨到
      //   阈值，用户看到的是"卡死"，服务端却什么都不知道（这条链路上的检索**不走** RetrievalService 的
      //   5000ms 预算）。所以心跳的覆盖面必须是"这一轮从 meta 发出到 done 为止"，而不是"生成那一段"。
      //
      //   ★ 超时口径**没有**因此改变（这一点值得写清楚，免得下一个人以为这里动过语义）：
      //     闲置超时的时钟是 `lastBusinessFrameAtNanos`，它在 `Run` 构造时就起算 ⇒ **检索耗时早就在这个预算里**
      //     （修之前，检索超过 idleTimeout 的那一轮会在心跳线程起来后的第一圈就被判超时）。本行移动只改变了
      //     "在检索期间就发现超时"还是"检索回来才发现"——两者收尾都是 IDLE_TIMEOUT，都拿不到模型的一个字。
      //     而"检索要不要有自己的预算"是另一件事（`error.reason` 今天仍借"生成超时"那句文案），见交付报告。
      heartbeat = startHeartbeatThread(run);
      RetrievalParams retrieval = effectiveRetrieval(turn);
      // ★ 指代消解的对话上文（#297 判据 3）：最近 2 轮的「问 + 答前 200 字」，
      //   只给查询理解那段提示词用（不进模型 prompt、不额外加 LLM 调用）。
      // ★★ 续写**不检索**（见 streamTurn 的 javadoc）：`outcome` 保持 null，下游三处都按它分支。
      long retrievalStartedAt = System.nanoTime();
      RetrievalOutcome outcome =
          continuing
              ? null
              : retrieve(
                  question,
                  turn.kbIds(),
                  turn.conversationId(),
                  turn.modelId(),
                  retrieval,
                  recentContextOf(turn));
      List<SourceRef> refs = continuing ? List.of() : outcome.refs();
      if (!continuing) {
        run.trace.span(
            "RETRIEVAL",
            "total",
            "OK",
            elapsedMs(retrievalStartedAt),
            Map.of("hits", refs.size(), "stages", outcome.stages().size()));
        for (var stage : outcome.stages()) {
          run.trace.span(
              "RETRIEVAL", stage.name(), "OK", stage.ms(), Map.of("count", stage.count()));
        }
      }
      // ★ notice 只在这一轮零引用时非空 ⇒ 随 refs 帧一起发出去，界面才说得出"为什么没有引用"。
      //   这是本项目的头号病（silent-failure）在检索链路上的收口点：没有它，用户与管理员
      //   面对的都是同一句"没有引用"，而这句后面有六种完全不同的成因。
      if (!continuing) {
        run.assembler.references(refs, outcome.notice(), outcome.stages());
        run.bindRefs(refs);
        run.pump();
        // ★ 阶段耗时要赶在模型吐字之前落库（V127）：那时消息已经存在，而用户还没看到任何字 ——
        //   于是"这一轮慢在哪"从第一帧起就是可查的，不必等收尾。
        //   ★ 只在这一支写：续写不检索，写一个空列表会把"继承来的那一轮读数"抹成"没测"。
        turns.recordRetrievalStages(turn.assistantMessageId(), outcome.stages());
        maybeGuessSuggestions(turn, question, refs);
      } else {
        // ★ 把**原来那批**引用再发一次（不是重新检索出来的，也不是空数组）：
        //   ① 装配器的硬规矩是"第一个 delta 之前必须已经发过 refs"；
        //   ② 前端靠 refs 帧渲染正文里的 [N]，不发就等于后半段的编号点了没反应。
        //   两者要的是"同一批引用"，所以这里发的是快照 —— 判据是续写前后引用集合不变。
        List<SourceRef> inherited = continueRefs == null ? List.of() : continueRefs;
        run.assembler.references(inherited, null);
        run.pump();
        log.info(
            "续写：沿用原消息的 {} 条引用与 {} 字正文，不重新检索（会话 {}）",
            inherited.size(),
            continueFrom.length(),
            turn.conversationId());
      }

      // ★★ `#185`：无引用策略的**生产消费点**。
      //
      //   此前 `assistant.retrieval_no_ref_strategy` 只在实体 / 视图 / 导出里出现，
      //   问答链路零消费 ⇒ 用户选了「拒答」也照样自由回答（而且不会报错）。
      //
      //   ★ 拒答**不调用模型**：既省一次调用，也让"零引用 ⇒ 固定文案"这条承诺不被模型改写。
      //   ★ 正文仍走 delta（`refs` 已经交进装配器，所以顺序 meta → refs → delta → done 不变）。
      // ★★ 直答（#78）：问答对标定问法命中且被标成直答型 ⇒ 原样返回答案，不调用模型。
      //   ★ 它排在拒答之前：直答是"人事先标好的一条确定答案"，比"零引用就拒答"更具体 ——
      //     被标成直答的问答对本来就常常没有出处分段，先走拒答会让这个开关永远不生效。
      if (!continuing && outcome.directAnswer() != null) {
        String directText = outcome.directAnswer().answer();
        log.info(
            "会话 {} 命中直答型问答对 {} ⇒ 直接返回答案（{} 字），不调用模型",
            turn.conversationId(),
            outcome.directAnswer().qaId(),
            directText.length());
        try {
          run.assembler.delta(directText);
          run.pump();
        } catch (UncheckedIOException disconnected) {
          // ★ 与拒答/模型线程同一条处置：写不出去 ⇒ 交给收尾线程按 DISCONNECT 收
          run.disconnected = true;
          log.info("直答正文写不出去（连接已断）：{}", disconnected.getMessage());
        }
        run.modelDone.set(true);
      } else if (!continuing
          && refs.isEmpty()
          && retrieval.noRefStrategy() == NoRefStrategy.REFUSE) {
        log.info(
            "应用 {} 的无引用策略是 REFUSE，本轮零引用 ⇒ 直接回拒答文案，不调用模型（会话 {}）",
            turn.appId(),
            turn.conversationId());
        try {
          run.assembler.delta(NO_REF_REFUSAL);
          run.pump();
        } catch (UncheckedIOException disconnected) {
          // ★ 与模型线程同一条处置：写不出去 ⇒ 交给收尾线程按 DISCONNECT 收，不要在这里抛穿
          run.disconnected = true;
          log.info("拒答文案写不出去（连接已断）：{}", disconnected.getMessage());
        }
        run.modelDone.set(true);
      } else {
        model =
            startModelThread(
                turn, question, refs, neighborContextOf(refs), continueFrom, resumeTaskId, run);
      }
      awaitTerminal(turn, run);
      // ★ 长期记忆（0.9.0）：终态已落库之后再抽取 —— 用"用户问的"与"模型答的"这一对原文，
      //   而不是用流式过程中的半成品。放在这里而不是 `persistTerminal` 里，因为抽取要的
      //   `question` 只在调用方线程上可见。
      //   ★ 它不抛、不阻塞收尾：抽取失败只影响"这次有没有记下来"，不影响用户已经看到的回答。
      maybeExtractMemories(turn, question, run.assembler.text());
    } catch (UncheckedIOException gone) {
      // 写不出去 = 客户端已经走了：按 DISCONNECT 收尾，文案仍是「连接中断」（不冒充上游失败）
      run.disconnected = true;
      log.info(
          "会话 {} 的助手消息 {} 事件写不出去（连接已断），按 DISCONNECT 收尾：{}",
          turn.conversationId(),
          turn.assistantMessageId(),
          gone.getMessage());
      finishTurn(turn, run, run.pathOf(), false);
    } catch (Throwable unexpected) {
      // ★★ 关键的一条：未预期异常也必须有终态。
      //   处置口径 = 按"这一路生成失败"收（FAILED + 可查原因），而不是让消息停在 GENERATING。
      //   ★ detail 里写清是服务端内部错误，别让用户照着"检查模型配置"去查一个代码缺陷；
      //     完整堆栈进日志（logging.file.name 已落盘）。
      run.upstream.set(ChatStreamPort.End.FAILED);
      run.lastFailReason =
          "服务端内部错误（"
              + unexpected.getClass().getSimpleName()
              + "）"
              + (unexpected.getMessage() == null ? "" : "：" + unexpected.getMessage());
      log.error(
          "会话 {} 的助手消息 {} 生成中途异常，按失败收尾（本次异常不会让消息停在 GENERATING）",
          turn.conversationId(),
          turn.assistantMessageId(),
          unexpected);
      finishTurn(turn, run, run.pathOf(), true);
      if (unexpected instanceof Error fatal) {
        // Error（OOM 等）不吞：收完尾照样抛给上层，但终态已经落下了
        throw fatal;
      }
    } finally {
      // ★ 中断收尾放在 finally：异常路径同样要停掉这两条线程，否则它们会抱着这一轮的 Run 继续跑
      if (heartbeat != null) {
        heartbeat.interrupt();
      }
      if (model != null) {
        model.interrupt();
      }
    }
  }

  /**
   * "第二个收尾入口"的递交点。
   *
   * <p>★ 它存在<strong>只为一件事</strong>：让 {@link Run#terminalTaken}（"终态只取一次"）在今天就可证伪 —— 把"同一个 {@code
   * Run} 上再收一次尾"这件事交给调用方，而生产装配给的 {@link #NONE} 什么都不做。于是"加了这个接口"不改变生产的任何一行行为。
   *
   * <p>★ 刻意<strong>不</strong>做成"可注入的依赖"（那要在生产构造器上多一个参数，而它没有任何生产语义）： 这里多出来的只是一个方法重载 +
   * 一个空实现，判据一个都没改弱。
   */
  public interface TerminalGate {

    /** 生产装配用的空实现（{@code streamTurn} 传的就是它）。 */
    TerminalGate NONE = finishAgain -> {};

    /**
     * 收下"在同一个 {@code Run} 上再收一次尾"的入口。
     *
     * @param finishAgain 第二次收尾 —— ★ 它走的是生产里同一个 {@link #finishTurn}（含那道 CAS 守卫）
     */
    void onSecondTerminal(Runnable finishAgain);
  }

  /** 这一轮的上游是不是以失败收场（收尾判据里与路径正交的那一半）。 */
  private static boolean upstreamFailed(Run run) {
    return run.upstream.get() == ChatStreamPort.End.FAILED;
  }

  /**
   * 这一轮真正给模型的工具表（{@code 0.10.x} · S7 工具绑定）。
   *
   * <p>★ 判据：<strong>通用问答</strong>（{@code appId == null}）用注册表的可见工具（平台级开关控制）；
   * <strong>挂了应用</strong>时只给它绑定的那些 —— 没绑就一件都不给。空集合**不回落**成"全部放行"：
   * 否则"应用没绑工具"会被读成"应用能用所有工具"，而界面上又显示"没绑"，两边对不上。
   *
   * <p>调用方是 {@code startModelThread} 所在的**调用方线程**（不是模型线程）：这里读 JdbcTemplate 是安全的， 而模型线程上没有
   * SecurityContext，也读不到访问范围。
   *
   * @param turn 这一轮的准备结果（用它拿 {@code appId}）
   * @param visible 注册表按模型与范围过滤后的可见工具
   * @return 这一轮允许被模型看见的工具
   */
  private List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> toolsForTurn(
      ChatTurnWriter.PreparedTurn turn,
      List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> visible) {
    if (turn.appId() == null || assistantTools == null) {
      return visible;
    }
    java.util.Set<String> bound = assistantTools.boundCodes(turn.appId());
    if (bound.isEmpty()) {
      return List.of();
    }
    return visible.stream().filter(t -> bound.contains(t.name())).toList();
  }

  // ────────────────────────── 三条线程 ──────────────────────────

  /**
   * 模型线程：把引用交给装配器，再调模型端口逐块喂给它。
   *
   * <p>★ 它<strong>不做终态</strong>：终态只由 {@link #awaitTerminal} 出（唯一出口）。
   *
   * <p>★★ 它<strong>不</strong>跑检索（第 17 周改）：检索读的是 {@code accessScope.currentScope()}
   * 的密级上限，而范围与安全上下文都是 {@code ThreadLocal} —— 在本线程（新建的模型线程）上两者皆空 ⇒ {@code nobody()} ⇒ 引用恒为空。检索由调用方在
   * **能读到范围的那条线程** 上跑完再传进来。
   *
   * @param refs 这一轮的引用（★ 调用方已按正确范围检索过）
   */
  private Thread startModelThread(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      List<SourceRef> refs,
      java.util.Map<UUID, List<String>> neighborTexts,
      String continueFrom,
      UUID resumeTaskId,
      Run run) {
    // ★ 0.10.x · S4：工具表、可见范围与发起人都必须在**调用方线程**取好 ——
    //   模型线程上没有 SecurityContext / 访问范围，在那里取永远是空表或匿名范围，
    //   而"工具表为空"恰好会让工具调用静默不生效（本项目头号病的形状）。
    final UUID toolActor = currentActorId();
    // ★ #85：PII 在这里（调用方线程）掩码一次，下面所有 promptOf 都用这份副本。
    //   引用快照与界面展示仍走原始 refs —— 掩码只针对"发给上游的那一份"。
    final List<SourceRef> promptRefs = outboundRefs(refs, turn.conversationId());
    final java.util.Map<UUID, List<String>> promptNeighborTexts =
        outboundNeighbors(neighborTexts, turn.conversationId());
    auditInjection(refs, neighborTexts, turn.conversationId());
    final cn.lincoln.aiplatform.platform.access.ScopeFilter toolScope = accessScope.currentScope();
    final List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> visibleTools =
        (chatPort == null || toolRegistry == null)
            ? List.of()
            : toolRegistry.visibleTools(turn.modelId(), toolScope);
    final List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> tools =
        toolsForTurn(turn, visibleTools);
    // ★★ `#168`：历史在**本方法（调用方线程）**里读好再传进去。
    //   理由与同文件检索那条注释逐字相同：访问范围是 ThreadLocal，新建的模型线程上它是空的。
    //   读历史本身只按 conversationId 取（归属在 prepare 阶段已经判过），不依赖范围。
    List<cn.lincoln.aiplatform.platform.model.ChatMessage> history = List.of();
    // ★ 历史条数上限来自「通用问答」（此前是硬编码常量 MAX_HISTORY_MESSAGES = 20）。
    //   它决定上下文长度、推理成本与跨话题串味风险，应该能在页面上调。
    //   ★ 读不到配置时退回常量默认值（与改造前逐字一致）。
    final int historyLimit =
        policyResolver == null ? MAX_HISTORY_MESSAGES : policyResolver.historyMaxMessages();
    // ★ 记忆段在本方法（调用方线程）里取好：与下面读历史同理，模型线程上没有访问范围。
    //   ★ 只取一次，两条分支（多轮 / 单轮）共用同一段 —— 否则"第 1 轮没记忆、第 2 轮有"这种
    //     只在多轮时出现的差异没人查得出来。
    final String memoryBlock = memoryBlockOf(turn, question);
    if (turn.multiTurn()) {
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> previous =
          turns.historyBefore(turn.conversationId(), turn.userMessageId(), historyLimit);
      if (!previous.isEmpty()) {
        List<cn.lincoln.aiplatform.platform.model.ChatMessage> withCurrent =
            new java.util.ArrayList<>(previous);
        // ★ 本轮问题带上引用，与单轮那条路的 `promptOf` 逐字同源 —— 两条路不能各拼各的
        // ★ 初始提示词同样要带：否则「第 1 轮有口径、第 2 轮起消失」，模型行为会在中途变
        withCurrent.add(
            new cn.lincoln.aiplatform.platform.model.ChatMessage(
                cn.lincoln.aiplatform.platform.model.ChatMessage.Role.USER,
                promptOf(
                    question,
                    promptRefs,
                    systemPromptOrNull(turn),
                    promptNeighborTexts,
                    memoryBlock,
                    continueFrom)));
        history = List.copyOf(withCurrent);
      }
    }
    final List<cn.lincoln.aiplatform.platform.model.ChatMessage> messages = history;
    // ★ 每轮一行：这一轮到底带上了几条历史。
    //   ★ 它此前恒为 0 且**没有任何痕迹** ——「多轮不生效」在界面上只表现为
    //     "模型答非所问"，不查这条日志根本看不出是历史没带（这次就是靠它定位的）。
    // ★ 措辞要写清"含本轮"：historyLimit 管的是**历史**条数，而 messages 里还有本轮问题，
    //   直接打两个数会让人以为"上限 2 却带了 3 条"是 bug。
    log.info(
        "本轮带 {} 条消息（= 历史 {} + 本轮问题；历史上限 {}，会话 {}）",
        messages.size(),
        // ★ 第一轮走单轮路径：messages 为空（本轮问题不在里面），减 1 会打出"历史 -1"
        Math.max(0, messages.size() - 1),
        historyLimit,
        turn.conversationId());
    // ★ 围栏的"谁问的 / 哪个会话"必须在这里放进去：模型调用跑在下面那个新线程上（真流式要在
    //   调用方线程之外逐帧回调），而拦截点在 advisor 链上——它手上只有 Prompt。
    //   GuardCallContext 用 InheritableThreadLocal，new Thread() 那一刻把值复制给子线程。
    //   ★ set 必须在 new Thread() 之前，remove 在 start() 之后（父线程不再需要）。
    // ★ 工具循环要的是"完整对话（含本轮问题）"：多轮路径的 messages 末尾已经是本轮，
    //   单轮路径要把 promptOf 的结果包成一条 user 消息（引用与提示词都在它里面）。
    final List<cn.lincoln.aiplatform.platform.model.ChatMessage> toolConversation =
        messages.isEmpty()
            ? List.of(
                cn.lincoln.aiplatform.platform.model.ChatMessage.user(
                    promptOf(
                        question,
                        promptRefs,
                        systemPromptOrNull(turn),
                        promptNeighborTexts,
                        memoryBlock)))
            : messages;
    GuardCallContext.set(currentActorId(), turn.conversationId());
    Thread thread =
        new Thread(
            () -> {
              try {
                if (!tools.isEmpty()) {
                  // ★ 0.11.0：AGENT 应用走"计划 → 多步执行"，其余（SIMPLE 应用 / 通用问答）走单轮 ToolLoop。
                  //   条件里要 agentTasks != null：没装任务表时宁可按单轮跑，也不要"能规划但记不下任务"。
                  if (turn.agent() && agentTasks != null) {
                    runAgentLoop(
                        turn,
                        question,
                        toolConversation,
                        tools,
                        toolScope,
                        toolActor,
                        resumeTaskId,
                        run);
                  } else {
                    runToolLoop(turn, toolConversation, tools, toolScope, toolActor, run);
                  }
                } else if (messages.isEmpty()) {
                  long llmStartedAt = System.nanoTime();
                  boolean llmOk = false;
                  try {
                    chatStream.stream(
                        turn.modelId(),
                        promptOf(
                            question,
                            promptRefs,
                            systemPromptOrNull(turn),
                            promptNeighborTexts,
                            memoryBlock),
                        turn.thinkingEnabled(),
                        Duration.ofMillis(properties.idleTimeoutMs()),
                        run);
                    llmOk = true;
                  } finally {
                    run.trace.span(
                        "LLM",
                        "stream",
                        llmOk ? "OK" : "FAILED",
                        elapsedMs(llmStartedAt),
                        Map.of());
                  }
                } else {
                  long llmStartedAt = System.nanoTime();
                  boolean llmOk = false;
                  try {
                    chatStream.streamConversation(
                        turn.modelId(),
                        messages,
                        turn.thinkingEnabled(),
                        Duration.ofMillis(properties.idleTimeoutMs()),
                        run);
                    llmOk = true;
                  } finally {
                    run.trace.span(
                        "LLM",
                        "stream",
                        llmOk ? "OK" : "FAILED",
                        elapsedMs(llmStartedAt),
                        Map.of());
                  }
                }
              } catch (StopUpstream cancel) {
                // 用户停止 / 已判超时：不是错，终态由收尾线程按标志决定
                log.debug("上游已被打断（停止或超时），模型线程退出");
              } catch (UncheckedIOException disconnected) {
                run.disconnected = true;
                run.upstream.set(ChatStreamPort.End.FAILED);
                log.info(
                    "会话 {} 的助手消息 {} 连接断开（{}）",
                    turn.conversationId(),
                    turn.assistantMessageId(),
                    disconnected.getMessage());
              } catch (RuntimeException unexpected) {
                // ★ 上游抛出的任何异常都按"这一路模型调用失败"处置（不是 500）：它有终态（FAILED）
                run.upstream.set(ChatStreamPort.End.FAILED);
                run.lastFailReason = unexpected.getMessage();
                log.warn("模型线程异常（按上游失败收尾）", unexpected);
              } finally {
                run.modelDone.set(true);
                // ★ 子线程自己也要清：线程结束不保证 ThreadLocal 被回收的时机，
                //   而这里没有线程池复用问题，清掉只是让"读到的值"不会晚于这一轮。
                GuardCallContext.remove();
              }
            },
            "chat-model-" + turn.assistantMessageId());
    thread.setDaemon(true);
    thread.start();
    GuardCallContext.remove();
    return thread;
  }

  /**
   * 走工具循环（{@code 0.10.x} · S4）。
   *
   * <p>★ <strong>非流式</strong>：模型必须看到工具结果才能继续，而工具执行是同步的 （{@code ToolExecutor#invoke}
   * 的契约就是"同步、不抛"）。过程可见性靠两条事件 （{@code tool_call} / {@code tool_result}），正文在循环结束后一次性给出。
   *
   * <p>★ 工具失败<strong>不</strong>让这一轮失败：失败本身是一条结果（前端能看到、模型能据此调整）， 只有"循环本身跑不动"（上游挂了 / 连接断了）才按 FAILED 收
   * —— 与流式那条路的失败口径同一套。
   *
   * @param conversation 完整对话（末尾是本轮用户消息）
   */
  /**
   * 这一轮生效的任务步数上限（0.14.0 A3）。
   *
   * <p>★ 应用配置是"覆盖值"：只有 AGENT 且显式配了才用它，否则跟随部署参数。非 AGENT 应用即使库里残留了预算也不读 —— 那会让"简单应用没有任务循环"这句话变成假的。
   */
  private int effectiveAgentSteps(ChatTurnWriter.PreparedTurn turn) {
    if (turn.agent() && turn.agentBudget() != null && turn.agentBudget().maxSteps() != null) {
      return turn.agentBudget().maxSteps();
    }
    return agentMaxSteps;
  }

  /** 这一轮生效的任务总时长：应用配置覆盖部署默认；非 AGENT 不读（0.16.0 A3）。 */
  private Duration effectiveAgentTotalTimeout(ChatTurnWriter.PreparedTurn turn) {
    if (turn.agent()
        && turn.agentBudget() != null
        && turn.agentBudget().maxTotalSeconds() != null) {
      return Duration.ofSeconds(turn.agentBudget().maxTotalSeconds());
    }
    return Duration.ofSeconds(agentTotalTimeoutSeconds);
  }

  /**
   * 按这一轮的预算构造工具循环（0.14.0 A3）。
   *
   * <p>★ 三格各自可空：空的那一格跟随 {@code ToolLoop} 默认，而不是拿另一格的数值顶替。
   */
  private cn.lincoln.aiplatform.toolkit.ToolLoop toolLoopFor(ChatTurnWriter.PreparedTurn turn) {
    if (!turn.agent() || turn.agentBudget() == null) {
      return new cn.lincoln.aiplatform.toolkit.ToolLoop(chatPort, toolRegistry);
    }
    var budget = turn.agentBudget();
    int rounds =
        budget.maxToolRounds() != null
            ? budget.maxToolRounds()
            : cn.lincoln.aiplatform.toolkit.ToolLoop.DEFAULT_MAX_ROUNDS;
    int calls =
        budget.maxCallsPerRound() != null
            ? budget.maxCallsPerRound()
            : cn.lincoln.aiplatform.toolkit.ToolLoop.DEFAULT_MAX_CALLS_PER_ROUND;
    return new cn.lincoln.aiplatform.toolkit.ToolLoop(chatPort, toolRegistry, rounds, calls);
  }

  private void runToolLoop(
      ChatTurnWriter.PreparedTurn turn,
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> conversation,
      List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> tools,
      cn.lincoln.aiplatform.platform.access.ScopeFilter scope,
      UUID actor,
      Run run) {
    cn.lincoln.aiplatform.toolkit.ToolLoop loop = toolLoopFor(turn);
    // ★ callId → 记录主键：发起时拿一个，终态时按同一个 callId 收口。
    //   不按"列表顺序"配对 —— 工具可能乱序返回，顺序配对会记错人。
    java.util.Map<String, UUID> invocationIds = new java.util.concurrent.ConcurrentHashMap<>();
    cn.lincoln.aiplatform.toolkit.ToolLoop.Listener listener =
        toolListener(turn, actor, run, invocationIds);
    // ★ 0.18.0：Task 子代理要在同一条对话里再跑工具循环，必须拿到同样的模型/范围/工具快照。
    cn.lincoln.aiplatform.toolkit.ToolCallContext.setModelId(turn.modelId());
    cn.lincoln.aiplatform.toolkit.ToolCallContext.setRun(
        new cn.lincoln.aiplatform.toolkit.ToolCallContext.Run(
            toolRegistry,
            chatPort,
            tools,
            scope,
            actor,
            scope.maxClassification(),
            turn.conversationId(),
            turn.kbIds(),
            Duration.ofMillis(properties.idleTimeoutMs())));
    try {
      cn.lincoln.aiplatform.toolkit.ToolLoop.Result result =
          loop.run(
              turn.modelId(),
              conversation,
              tools,
              scope,
              actor,
              scope.maxClassification(),
              turn.conversationId(),
              turn.kbIds(),
              Duration.ofMillis(properties.idleTimeoutMs()),
              listener,
              // ★ 停止按钮：工具执行期间也要能打断（ToolLoop 里每轮检查 + 执行中轮询取消）
              () -> stopSignal.isRequested(run.messageId));
      if (!result.text().isEmpty()) {
        run.assembler.delta(result.text());
      }
      // ★ 工具路径是非流式调用，没有 onUsage 回调 —— 用量必须从这里补回装配器，
      //   否则 done.tokens 恒为 0：界面上看起来"没花 token"，库里也是 0，且不报任何错。
      if (result.usage() != null) {
        run.assembler.addUsage(
            new TokenUsage(result.usage().promptTokens(), result.usage().completionTokens()));
      }
      if (result.truncated()) {
        // ★ 让用户知道答案是"被截断的"：工具次数用尽是产品口径，不是异常，但也不能装成模型讲完了
        run.assembler.delta("\n\n（这一轮工具调用次数到了上限，以上是已完成的回答。）");
      }
      run.pump();
    } catch (StopUpstream cancel) {
      log.debug("工具循环被停止信号打断（终态由收尾线程按标志决定）");
    } catch (UncheckedIOException disconnected) {
      run.disconnected = true;
      run.upstream.set(ChatStreamPort.End.FAILED);
      log.info("工具循环写事件失败（连接已断）：{}", disconnected.getMessage());
    } catch (RuntimeException unexpected) {
      run.upstream.set(ChatStreamPort.End.FAILED);
      run.lastFailReason = unexpected.getMessage();
      log.warn("工具循环异常（按上游失败收尾）", unexpected);
    } finally {
      cn.lincoln.aiplatform.toolkit.ToolCallContext.clear();
    }
  }

  /**
   * 把「发起 / 结果」两段留痕与两帧事件绑在一起（S4 起，0.11.0 抽出共用）。
   *
   * <p>★ {@code callId → 记录主键} 的配对必须按 callId：工具可能乱序返回，按列表顺序配会记错人。
   */
  private cn.lincoln.aiplatform.toolkit.ToolLoop.Listener toolListener(
      ChatTurnWriter.PreparedTurn turn,
      UUID actor,
      Run run,
      java.util.Map<String, UUID> invocationIds) {
    return new cn.lincoln.aiplatform.toolkit.ToolLoop.Listener() {
      @Override
      public void onCall(String callId, String toolName, String args, int seq) {
        run.assembler.toolCall(new StreamEvent.ToolCallEvent(callId, toolName, args, seq));
        if (toolInvocations != null) {
          invocationIds.put(
              callId, toolInvocations.start(callId, turn.conversationId(), toolName, args, actor));
        }
        run.pump();
      }

      @Override
      public void onModelReply(
          int round, long durationMs, Integer promptTokens, Integer completionTokens) {
        java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
        if (promptTokens != null) {
          detail.put("promptTokens", promptTokens);
        }
        if (completionTokens != null) {
          detail.put("completionTokens", completionTokens);
        }
        run.trace.span("LLM", "round-" + round, "OK", durationMs, detail);
      }

      @Override
      public void onResult(cn.lincoln.aiplatform.toolkit.ToolLoop.Step step) {
        run.assembler.toolResult(
            new StreamEvent.ToolResultEvent(
                step.callId(),
                step.toolName(),
                step.status(),
                step.content(),
                step.truncated(),
                step.durationMs()));
        run.trace.span(
            "TOOL",
            step.toolName(),
            step.status(),
            step.durationMs(),
            Map.of("callId", step.callId(), "truncated", step.truncated()));
        UUID invocationId = invocationIds.remove(step.callId());
        if (invocationId != null) {
          // ★ 产物必须先落（外键挂在调用行上），再收终态
          toolInvocations.saveArtifacts(invocationId, turn.conversationId(), step.artifacts());
          toolInvocations.finish(
              invocationId, step.status(), step.content(), null, step.durationMs(), actor);
        }
        run.pump();
      }
    };
  }

  /**
   * 走智能体循环（{@code 0.11.0}）。
   *
   * <p>★ 与 {@link #runToolLoop} 的区别只在<strong>外层</strong>：先让模型拆一份计划，再带着计划进工具循环， 整个过程落一条 {@code
   * tk_task}。工具执行、两帧事件、停止语义全部复用同一套 —— 不另起一条链路。
   *
   * <p>★ 任务留痕失败不影响回答（{@code JdbcAgentTaskRecorder} 只记日志）。
   */
  private void runAgentLoop(
      ChatTurnWriter.PreparedTurn turn,
      String question,
      List<cn.lincoln.aiplatform.platform.model.ChatMessage> conversation,
      List<cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec> tools,
      cn.lincoln.aiplatform.platform.access.ScopeFilter scope,
      UUID actor,
      UUID resumeTaskId,
      Run run) {
    cn.lincoln.aiplatform.toolkit.AgentLoop loop =
        new cn.lincoln.aiplatform.toolkit.AgentLoop(chatPort, toolLoopFor(turn));
    java.util.Map<String, UUID> invocationIds = new java.util.concurrent.ConcurrentHashMap<>();
    cn.lincoln.aiplatform.toolkit.ToolLoop.Listener listener =
        toolListener(turn, actor, run, invocationIds);
    // ★ 目标 = 用户这一轮的原话（不是 conversation 的最后一条）：后者已经拼进了记忆块、
    //   引用与提示词，把它当"目标"喂给计划模型，计划会围绕记忆而不是问题展开
    //   （真栈首测就是这样：goal 变成了「你记得的事：- 用户偏好要点式简短回答…」）。
    //   ★ 续跑时用任务表里记下的那个 goal：用户点"继续"时发来的那句「继续」不是目标。
    List<cn.lincoln.aiplatform.platform.model.ChatMessage> history =
        conversation.isEmpty()
            ? List.of()
            : List.copyOf(conversation.subList(0, conversation.size() - 1));
    // ★ 续跑（0.11.0 · A6）：只认"属于本会话、且当前 PAUSED"的任务。
    //   其它情况（没传 / 不属于本会话 / 状态不是 PAUSED）一律按新任务跑 —— 但要记一条日志，
    //   否则"点了继续却重新规划"在界面上看不出区别（本项目头号病的形状）。
    // ★ 跨轮目标（0.12 · C）：上一轮没走完的任务，在新一轮里自动带回来。
    //   判定只按"本会话最近一条 PAUSED"——会话是话题边界（换话题会新建会话）；
    //   显式 resumeTaskId（用户点了「继续」）优先于它。
    UUID effectiveResumeId = resumeTaskId;
    if (effectiveResumeId == null) {
      effectiveResumeId = agentTasks.latestPaused(turn.conversationId()).orElse(null);
      if (effectiveResumeId != null) {
        log.info("自动续跑上一轮未完成的任务：{}", effectiveResumeId);
      }
    }
    AgentTaskPort.Resumable resume = null;
    if (effectiveResumeId != null) {
      resume = agentTasks.load(effectiveResumeId, turn.conversationId());
      if (resume == null || !"PAUSED".equals(resume.status())) {
        log.info(
            "续跑请求被忽略（{}），本轮按新任务执行：{}",
            resume == null ? "任务不存在或不属于本会话" : "任务状态是 " + resume.status(),
            effectiveResumeId);
        resume = null;
      } else {
        agentTasks.resume(resume.taskId());
      }
    }
    int resumeSteps = resume == null ? 0 : resume.stepCount();
    // ★ 工具调用是"预算读数"（0.12 · B）：一步可能调多次工具，所以它不能由步数推出来。
    //   续跑时从上一轮的累计值接着数，否则"这个任务到底调了多少次工具"每次续跑都被清零。
    int resumeToolCalls = resume == null ? 0 : resume.toolCalls();
    // ★ 续跑时目标取任务表里那个 goal（"继续"本身不是目标）；空串退回本轮问题。
    String goal =
        resume == null || resume.goal() == null || resume.goal().isBlank()
            ? question
            : resume.goal();
    // ★ 跨任务复用（0.12 · 工程欠账）：新任务开始时把"同一会话上一轮已写出的文件"告诉计划模型。
    //   只给文件名、不给内容（内容可能很大）；不改变 task 表里记的 goal —— 那是用户的原话。
    //   读不到就当没有（端口内部已经吞掉异常并记日志）。
    String planGoal = goal;
    if (resume == null && agentTasks != null) {
      // ★ 0.14.0 · B2：显式挂载优先。null = 旧客户端（保留自动带上一轮产物名）；空列表 = 明确不带。
      List<String> mounted = null;
      if (run.mountedArtifactIds != null) {
        mounted = agentTasks.resolveArtifactNames(turn.conversationId(), run.mountedArtifactIds);
      } else {
        mounted = agentTasks.previousArtifactNames(turn.conversationId(), 10);
      }
      if (mounted != null && !mounted.isEmpty()) {
        planGoal = "（这一轮挂载了这些文件：" + String.join("、", mounted) + "；能复用就直接读，不要重写）\n" + goal;
      }
    }
    UUID taskId =
        resume == null
            ? agentTasks.start(turn.conversationId(), turn.appId(), goal, actor)
            : resume.taskId();
    // ★ 任务卡片的第一帧：拿到 taskId 就发，前端立刻能显示"任务进行中"。
    //   totalSteps 此时还不知道（计划还没拆），发 0 表示"步数待定"；续跑时步数从已走的那些接着数。
    run.assembler.task(new StreamEvent.TaskEvent(taskId.toString(), "RUNNING", resumeSteps, 0));
    String status = "FAILED";
    String error = null;
    String plan = resume == null ? "" : resume.plan();
    String text = "";
    int steps = resumeSteps;
    int toolCalls = resumeToolCalls;
    ChatPort.Completion usage = null;
    if (askQuestionService != null) {
      askQuestionService.open(turn.conversationId(), run.sink);
    }
    // ★ 子代理（Task）必须继承应用这一轮选的模型；只放在线程上下文里，别让它跟全局默认走。
    cn.lincoln.aiplatform.toolkit.ToolCallContext.setModelId(turn.modelId());
    cn.lincoln.aiplatform.toolkit.ToolCallContext.setRun(
        new cn.lincoln.aiplatform.toolkit.ToolCallContext.Run(
            toolRegistry,
            chatPort,
            tools,
            scope,
            actor,
            scope.maxClassification(),
            turn.conversationId(),
            turn.kbIds(),
            Duration.ofMillis(properties.idleTimeoutMs())));
    try {
      cn.lincoln.aiplatform.toolkit.AgentLoop.Result result =
          resume == null
              ? loop.run(
                  turn.modelId(),
                  planGoal,
                  history,
                  tools,
                  scope,
                  actor,
                  scope.maxClassification(),
                  turn.conversationId(),
                  turn.kbIds(),
                  Duration.ofMillis(properties.idleTimeoutMs()),
                  effectiveAgentTotalTimeout(turn),
                  effectiveAgentSteps(turn),
                  listener,
                  () -> stopSignal.isRequested(run.messageId))
              : loop.resume(
                  turn.modelId(),
                  goal,
                  resume.plan(),
                  history,
                  tools,
                  scope,
                  actor,
                  scope.maxClassification(),
                  turn.conversationId(),
                  turn.kbIds(),
                  Duration.ofMillis(properties.idleTimeoutMs()),
                  effectiveAgentTotalTimeout(turn),
                  effectiveAgentSteps(turn),
                  listener,
                  () -> stopSignal.isRequested(run.messageId));
      plan = result.plan();
      usage = result.loop().usage();
      steps = resumeSteps + result.loop().steps().size();
      toolCalls = resumeToolCalls + result.loop().steps().size();
      text = result.loop().text();
      if (!text.isEmpty()) {
        run.assembler.delta(text);
      }
      if (result.loop().usage() != null) {
        run.assembler.addUsage(
            new TokenUsage(
                result.loop().usage().promptTokens(), result.loop().usage().completionTokens()));
      }
      if (result.loop().truncated()) {
        run.assembler.delta("\n\n（这一轮工具调用次数到了上限，以上是已完成的回答。）");
      }
      // ★ 用户主动停止 ⇒ 任务记为"已暂停"而不是"已取消"：计划还留在 tk_task.plan_text 里，
      // 后续可以从暂停处继续（A6）。取消是"这件事不做了"，暂停是"先停一下"——
      // 两者对用户是两句话，落库也必须分开。
      status = stopSignal.isRequested(run.messageId) ? "PAUSED" : "SUCCEEDED";
      run.pump();
    } catch (StopUpstream cancel) {
      status = "PAUSED";
      log.debug("智能体循环被停止信号打断（终态由收尾线程按标志决定）");
    } catch (UncheckedIOException disconnected) {
      run.disconnected = true;
      run.upstream.set(ChatStreamPort.End.FAILED);
      error = disconnected.getMessage();
      log.info("智能体循环写事件失败（连接已断）：{}", disconnected.getMessage());
    } catch (RuntimeException unexpected) {
      run.upstream.set(ChatStreamPort.End.FAILED);
      run.lastFailReason = unexpected.getMessage();
      error = unexpected.getMessage();
      log.warn("智能体循环异常（按上游失败收尾）", unexpected);
    } finally {
      cn.lincoln.aiplatform.toolkit.ToolCallContext.clear();
      if (askQuestionService != null) {
        askQuestionService.close();
      }
      int totalSteps = plan.isBlank() ? 0 : plan.split("\n").length;
      // ★ 终态帧先发、再落库：前端卡片与 tk_task 用同一组取值，方便用户拿 taskId 去查审计。
      //   发不出去只说明连接断了 —— 任务终态仍要落库，否则库里会留下一条永远 RUNNING 的任务。
      try {
        run.assembler.task(new StreamEvent.TaskEvent(taskId.toString(), status, steps, totalSteps));
      } catch (RuntimeException broken) {
        log.debug("任务终态帧写不出去（连接已断）：{}", broken.getMessage());
      }
      // ★ 0.12 · B：任务级用量合计（含续跑）—— 只记在消息上，"这件事花了多少"就没有读数。
      int promptTokens = usage == null ? 0 : usage.promptTokens();
      int completionTokens = usage == null ? 0 : usage.completionTokens();
      agentTasks.finish(
          taskId, status, text, error, steps, toolCalls, plan, promptTokens, completionTokens);
    }
  }

  /**
   * 当前登录主体（拿不到就 {@code null}）：只给围栏的审计用，不参与任何判定。
   *
   * <p>★ 匿名访客（公开问答的分享链接）在这里本来就是 null —— 那种链路没有 JWT。
   */
  private static UUID currentActorId() {
    try {
      org.springframework.security.core.Authentication auth =
          org.springframework.security.core.context.SecurityContextHolder.getContext()
              .getAuthentication();
      if (auth == null || !auth.isAuthenticated()) {
        return null;
      }
      Object principal = auth.getPrincipal();
      if (principal instanceof org.springframework.security.oauth2.jwt.Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
      }
      return null;
    } catch (RuntimeException ignore) {
      // ★ 这里刻意吞：拿不到身份不该让一次正常问答失败（它只影响审计里多一个字段）
      return null;
    }
  }

  /**
   * 心跳线程：无业务帧时按契约节奏发 {@code : keep-alive} 注释帧；发现闲置超时就<strong>置标志</strong>。
   *
   * <p>★★ 两个判据都用<strong>时间差</strong>：
   *
   * <ul>
   *   <li>心跳：距上次<strong>心跳</strong> ≥ 心跳间隔 —— ★ 不能用"距上次写出"，那样业务帧密集时会攒出一次假心跳；
   *   <li>超时：距上次<strong>写出</strong>（业务帧与心跳都算活动） ≥ 闲置超时 —— 与前端"一帧都没收到即判吊死"同口径。
   * </ul>
   */
  /**
   * 心跳线程：无业务帧时按契约节奏发 {@code : keep-alive} 注释帧；发现闲置超时就<strong>置标志</strong>。
   *
   * <p>★★ <strong>两个判据各自看自己的时钟</strong>（本批实测踩到过，症状极具迷惑性）：
   *
   * <ul>
   *   <li><strong>心跳</strong>看"距上次<strong>心跳</strong>" ≥ 心跳间隔 —— 用"距上次写出"的话， 业务帧密集时会一路推迟心跳；
   *   <li><strong>闲置超时</strong>看"距上次<strong>业务帧</strong>" ≥ 闲置超时 —— ★ <strong>心跳不算活动</strong>。
   * </ul>
   *
   * <p>★★ 为什么"心跳不算活动"是必须的（踩到的正是这一条）：若心跳也刷新超时时钟， 那么"上游一直不吐字、只有心跳在发"这条路径<strong>永远不会超时</strong> ——
   * 心跳每 300ms 刷一次， 而超时窗口是 1200ms，于是那一轮会一直挂着直到上游自己返回。这正是"心跳把超时机制喂死了"，
   * 而且它<strong>看起来完全正常</strong>（连接是活的、心跳在发）。契约把心跳定义为"证明连接仍活着"，
   * 它证明的是<strong>链路</strong>活着，不是<strong>生成</strong>在推进。
   */
  private Thread startHeartbeatThread(Run run) {
    Thread thread =
        new Thread(
            () -> {
              int consecutiveFailures = 0;
              while (!Thread.currentThread().isInterrupted() && !run.modelDone.get()) {
                try {
                  Thread.sleep(POLL_INTERVAL_MS);
                  long now = System.nanoTime();
                  if ((now - run.lastBusinessFrameAtNanos) / 1_000_000
                      >= properties.idleTimeoutMs()) {
                    run.timedOut = true;
                    run.upstreamStopped.set(true);
                    return;
                  }
                  if ((now - run.lastHeartbeatAtNanos) / 1_000_000
                      >= properties.heartbeatIntervalMs()) {
                    run.heartbeat();
                  }
                  consecutiveFailures = 0;
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                } catch (UncheckedIOException disconnected) {
                  // 心跳写不出去 ⇒ 连接没了：交给收尾线程按 DISCONNECT 收（它才能落库）
                  log.info("心跳帧写不出去（连接已断）：{}", disconnected.getMessage());
                  run.disconnected = true;
                  run.upstreamStopped.set(true);
                  return;
                } catch (RuntimeException unexpected) {
                  // ★★ 不许"记一条 WARN 就退出"（改之前就是那样）：这条线程是闲置超时的唯一驱动，
                  //   它一退出，兜底就静默失效，而症状恰好是"永远不收尾、也没有任何错误"。
                  //   处置 = 记一次、继续跑（兜底仍在）；连续失败到上限才按超时收网，并留 error 痕迹。
                  consecutiveFailures++;
                  if (consecutiveFailures == 1 || consecutiveFailures % 100 == 0) {
                    log.warn(
                        "心跳线程异常第 {} 次（本轮继续生成，闲置超时兜底仍在）：消息 {}",
                        consecutiveFailures,
                        run.messageId,
                        unexpected);
                  }
                  if (consecutiveFailures >= HEARTBEAT_MAX_CONSECUTIVE_FAILURES) {
                    log.error(
                        "心跳线程连续失败 {} 次，按闲置超时收尾：消息 {}",
                        consecutiveFailures,
                        run.messageId,
                        unexpected);
                    run.timedOut = true;
                    run.upstreamStopped.set(true);
                    return;
                  }
                }
              }
            },
            "chat-heartbeat-" + run.messageId);
    thread.setDaemon(true);
    thread.start();
    return thread;
  }

  /**
   * 收尾线程（= 调用线程）：等"模型完事 / 超时 / 连接断"，然后<strong>唯一一次</strong>收尾。
   *
   * <p>★ 主循环把心跳线程置的 {@code timedOut} 变成真正的收尾 —— 心跳线程只置标志、不动装配器， 于是"谁产出 done"永远只有一个线程。
   */
  private void awaitTerminal(ChatTurnWriter.PreparedTurn turn, Run run) {
    while (!(run.timedOut || run.disconnected || run.modelDone.get())) {
      sleepQuietly();
    }
    if (run.timedOut) {
      run.upstreamStopped.set(true);
    }
    finishTurn(turn, run, run.pathOf(), upstreamFailed(run));
  }

  private static void sleepQuietly() {
    try {
      Thread.sleep(POLL_INTERVAL_MS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  // ────────────────────────── 收尾（唯一出口）──────────────────────────

  /**
   * 终态：先把 {@code error}（失败路径才有）与 {@code done} 交给出口，再把这轮的结果落库。
   *
   * <p>★ <strong>先发后落库</strong>：发不出去（连接已断）时 {@code done} 会抛， 所以落库必须在一个 {@code finally} 里兜住 ——
   * 否则库里那条会停在 {@code GENERATING}（界面永远转圈）。
   */
  private void finishTurn(
      ChatTurnWriter.PreparedTurn turn,
      Run run,
      StreamTerminationPath path,
      boolean upstreamFailed) {
    if (!run.terminalTaken.compareAndSet(false, true)) {
      // 已经有人收过尾（多条线竞争）⇒ 什么都不做。"恰好一次"就落在这一行。
      return;
    }
    long durationMs = elapsedMs(run.startedAtNanos);
    try {
      // ★ error 帧与 done 帧都由装配器产出（文案用它那一份算法）——
      //   本层不自己编文案，否则"界面上看到的原因"与"库里记的原因"会分叉（#224）
      // ★ 上游失败时把 detail 交下去；用户停止 / 写连接失败时 upstreamFailed 为 false ⇒ detail 为 null
      run.assembler.finish(path, durationMs, upstreamFailed ? run.lastFailReason : null);
      run.pump();
    } catch (UncheckedIOException gone) {
      log.info("终态帧写不出去（连接已断）：{} —— 库里仍会落终态", gone.getMessage());
    } finally {
      persistTerminal(turn, run, path, durationMs, upstreamFailed);
      StreamEvent.StreamDoneEvent done = run.assembler.done();
      run.trace.finish(
          path.name(),
          durationMs,
          done == null ? null : done.tokens().prompt(),
          done == null ? null : done.tokens().completion());
    }
  }

  /**
   * 落库终态（状态 + 已生成文本 + 引用快照 + tokens）。
   *
   * <p>★★ Issue #182 根因 2：收尾线程若带着<strong>中断标志</strong>进到这里（收尾被打断过一次）， Hikari/JDBC 会在拿连接或执行时抛 {@code
   * InterruptedIOException} ⇒ <strong>终态根本没写成</strong>， 消息永久停在 {@code GENERATING}。所以：<b>入口先 {@link
   * Thread#interrupted()} 清标志</b>， 落完终态后在 {@code finally} 里把标志恢复回去（异常路径也恢复）。
   */
  private void persistTerminal(
      ChatTurnWriter.PreparedTurn turn,
      Run run,
      StreamTerminationPath path,
      long durationMs,
      boolean upstreamFailed) {
    // ★ 先清中断标志再落终态，否则消息会永远停在 GENERATING（Hikari/JDBC 见中断位就抛 InterruptedIOException）
    boolean interrupted = Thread.interrupted();
    if (interrupted) {
      log.warn(
          "收尾线程被中断，先清标志再落终态，否则消息会永远停在 GENERATING（会话 {} / 消息 {}）",
          turn.conversationId(),
          turn.assistantMessageId());
    }
    try {
      StreamEvent.StreamDoneEvent done = run.assembler.done();
      if (done == null) {
        // 理论上到不了（finish 一定产出 done）；真到了说明终态出口被绕过了 —— 留痕而不是静默
        throw new IllegalStateException("收尾时没有 done 事件 —— 终态出口只能有一个（StreamAssembler#finish）");
      }
      // ★★ 落库的失败文案与 error 帧出自**同一个函数**（#224）——
      //   装配器已经算过一次（fed 到 wire），这里再算一次拿同一份结果，而不是各写一句
      StreamAssembler.FailureText failure =
          StreamAssembler.failureText(path, upstreamFailed ? run.lastFailReason : null);
      turns.finish(
          turn.assistantMessageId(),
          path,
          run.assembler.text(),
          run.persistedChars,
          run.refsBound ? run.refs : null,
          done.tokens(),
          durationMs,
          run.assembler.firstTokenMs(run.startedAtNanos),
          failure.reason(),
          failure.hint());
      log.info(
          "会话 {} 的助手消息 {} 收尾：{}（正文 {} 字，tokens {}，耗时 {}ms）",
          turn.conversationId(),
          turn.assistantMessageId(),
          done.status(),
          run.assembler.text().length(),
          done.tokens().total(),
          durationMs);
    } catch (RuntimeException persistFailed) {
      // ★★ 最后一公里失败也必须留痕（改之前它会直接抛出去，而调用方多半已经"响应已提交"）：
      //   症状是库里那条停在 GENERATING、界面永远转圈，日志里却什么都没有。
      //   ★ 这里不再往外抛：终态落不下是"库这一侧"的失败，抛出去只会多一条同样的日志，
      //     不会让状态变对；真正的兜底 = StaleGeneratingReconciler（读历史时把 10 分钟以上的
      //     GENERATING 收敛成 FAILED）。
      log.error(
          "会话 {} 的助手消息 {} 终态落库失败（{}）：这条消息会停在 GENERATING，等读历史时的陈旧收敛兜底（StaleGeneratingReconciler）",
          turn.conversationId(),
          turn.assistantMessageId(),
          path,
          persistFailed);
    } finally {
      if (interrupted) {
        // ★ 恢复中断位放在最末：异常路径也必须恢复，否则打断方（停止 / 超时）丢失自己的语义
        Thread.currentThread().interrupt();
      }
    }
  }

  // ★ 失败原因与提示不再在本层合成：唯一算法在 {@link StreamAssembler#failureText}
  //   （#224 —— 之前这里各写一份，于是"库里可查的原因"与"线上那句连接中断"不同源）

  // ────────────────────────── 检索与提示词 ──────────────────────────

  /**
   * 这一轮的引用（★ 在开流前跑完）。
   *
   * <p>三步都是既有的端口调用，本层不自己写 SQL：
   *
   * <ol>
   *   <li>{@link SegmentSearchPort#retrievalScope} —— ★★ <strong>域的解析与装配唯一的那一处</strong>（{@code 13
   *       §11.3} 三支的绑定值）。它里面含可见性判定（应用绑的库可能被停用 / 软删 / 取消可见，所以绑过也还要过一遍）； ★ 装配点只在**这里**拼一次范围：本方法之后，域随
   *       {@link SegmentSearchPort.TextQuery} 走，谁都不许再拼一份；
   *   <li>{@link SegmentSearchPort#fullText} —— 全文那一路。<strong>本批不走向量路</strong>： 它要先把问题向量化（{@code
   *       EmbeddingPort}），而"引用先到"这条保证与向量无关 —— 三模式融合是检索策略那一侧的事（{@code
   *       RetrievalService}），不在这条链上再实现一遍。★ 会话附件在检索侧今天**只**能走这一路（见 {@code
   *       RetrievalService#vectorSearch} 开头那条边界：会话域不参与向量路）；
   *   <li>{@link SegmentSearchPort#load} —— 展示信息（标题 / 正文 / 文档名 / 库名 / 文档 id / 库 id）。
   * </ol>
   *
   * <h3>★★ 会话域的接线（第 17 周 · 判据 1 的落点）</h3>
   *
   * <p>{@code conversationId} 必须从<strong>这一轮的上下文</strong>传进来（{@code ChatTurnWriter.PreparedTurn}
   * 里已有它）。此前本方法用的是"只带共用库域"的重载（{@code new TextQuery(问题, kbIds, limit)} ⇒ {@code
   * RetrievalScope.shared}），于是<strong>会话域那一支恒假</strong> —— 会话里传的附件**永远检索不到**，不报错、也不留痕。
   *
   * <p>★ 个人库那一档仍然关（{@code includePersonal = false}）：它只在隐式档（{@code 13 §11.4}），本批不开。
   *
   * <h3>★★ 引用载荷里的结构性事实（第 17 周补：深链与"来源类型"）</h3>
   *
   * <p>{@code documentId} 与 {@code kbId} 直接取自 {@link SegmentSearchPort.Card} 的**真实值**，
   * 本层<strong>不做任何兜底或填充</strong>（{@code kbName} 那一格是唯一的例外，且它不是兜底 —— 见 {@link #kbNameOf}）：
   *
   * <ul>
   *   <li>{@code documentId} 为空 ⇒ 前端拼不出深链的 query ⇒ 点击<strong>静默 no-op</strong>（{@code #91}
   *       的根因就是装配点恒传 {@code null}）；
   *   <li>{@code kbId} 是前端"知识库引用 vs 会话域引用"那条<strong>结构性</strong>判据的判据本身（缺失 = 会话域）。 ★ 给所有引用都补一个值 =
   *       把那条判据变成恒真 —— 而那正是它要防的误判。会话域本来就是 {@code null}。
   * </ul>
   *
   * <h3>★★ 失败粒度：两类失败必须分开（{@code #123}）</h3>
   *
   * <table>
   *   <tr><th>类别</th><th>判据</th><th>处置</th></tr>
   *   <tr><td><strong>身份 / 范围取不到</strong></td>
   *       <td>{@code retrievalScope} 解析出三支全关 · {@code ceiling == null} · 检索端口抛异常 —— 即<strong>可见性无法判定</strong></td>
   *       <td>★ <strong>整批 fail-closed</strong>：一条都不给（现状语义，一个字没动）</td></tr>
   *   <tr><td><strong>单条数据坏</strong></td>
   *       <td>{@link SourceRef} 的必填字段（{@code title} / {@code docName} / {@code kbName}）为空 ——
   *           ★ {@code kb_segment.title} 在库里<strong>可空</strong>（{@code V15}），所以这条路径今天就会被真实数据触发，
   *           不是理论问题。★ {@code kbName} 那一格只对<strong>库域</strong>的引用可能是空的：会话域的引用由
   *           {@link #kbNameOf} 按约定补上（它的 {@code kb_id} 为空 ⇒ 那是"没有库行"，不是坏数据）</td>
   *       <td>★ 先做<strong>读取侧兜底</strong>（{@code title} 为空 ⇒ 用 {@code docName} 顶上，见 {@link #titleOf}）；
   *           兜不住（{@code docName} / {@code kbName} 也为空）⇒ <strong>跳过这一条 + 计数</strong>，其余照常返回；
   *           一条 WARN 带计数（不许静默）</td></tr>
   * </table>
   *
   * <p>★ 这两类曾经被<strong>一个 try/catch 包住整批</strong>（{@code #123} 的现象）：于是一条 {@code title} 为空的分段把
   * <strong>整轮</strong>引用降级成"零命中"，而"零命中"在本项目是<strong>合法状态</strong>（库里真的没有）⇒ 两者在读数上不可区分。
   * 那是"作用域选错了"，不是"实现写错了"。
   *
   * <p>★★ <strong>"范围为空"这条早退的两种形状必须能分开读</strong>（第 17 周补的留痕）：它此前一条日志都没有，
   * 于是"用户确实没有任何可见库"（合法）与"身份没跟过来（{@code nobody()}）"（异常，第 17 周那个 P0）在读数上完全一样。
   * 现在两条都留痕，且<strong>文案可分</strong>；★ 返回值仍然一个字没改。
   *
   * <p>★ 两类失败都<strong>不让这一轮打死</strong>（{@code 10 §3.2.3}"部分成功是常态"），但都不静默：整批那条记一条 warn 并把引用给成空列表
   * （{@code references(List.of())} 是明确的"零命中"，与"检索没跑"在装配器里是两件事），逐条那条记一条带计数的 warn。
   *
   * <p>★ 跳过一条时<strong>不递增</strong> {@code index}：{@code [N]} 必须从 1 连续递增，跳过的空位若占了号，
   * 正文里就会出现一个指向不存在引用的 {@code [N]}。
   */
  /**
   * 一次检索的结果：命中的引用 + **零命中时给界面看的那句话**。
   *
   * <p>★ 为什么需要 {@code notice}：{@code refs} 为空在界面上只有一种样子（"没有引用"）， 而它至少有六种成因 ——
   * 召回开关关着、取不到身份、取不到出站密级、阈值把命中滤光、 密级闸门全拦下、知识库里确实没有。前五种都是**链路提前结束**，却与"确实没有"长得一模一样，
   * 这正是本项目头号病（silent-failure）的形状。服务端每条都有 {@code log}，但用户看不到日志。
   *
   * <p>★ 只在 {@code refs} 为空时非空：有引用时再说"为什么没有"是噪音。
   */
  private record RetrievalOutcome(
      List<SourceRef> refs,
      String notice,
      DirectAnswer directAnswer,
      List<SegmentRetrievalPort.Stage> stages) {

    /** 没检索、或检索在装配层就早退了 —— 那种情况下 stages 必然是空的。 */
    static RetrievalOutcome empty(String notice) {
      return new RetrievalOutcome(List.of(), notice, null, List.of());
    }

    /** 检索跑了但零命中：阶段耗时要留下来，否则"慢但没命中"查不出原因。 */
    static RetrievalOutcome empty(String notice, List<SegmentRetrievalPort.Stage> stages) {
      return new RetrievalOutcome(List.of(), notice, null, stagesOrEmpty(stages));
    }

    static RetrievalOutcome of(List<SourceRef> refs, List<SegmentRetrievalPort.Stage> stages) {
      return new RetrievalOutcome(refs, null, null, stagesOrEmpty(stages));
    }

    static RetrievalOutcome direct(
        String notice, DirectAnswer directAnswer, List<SegmentRetrievalPort.Stage> stages) {
      return new RetrievalOutcome(List.of(), notice, directAnswer, stagesOrEmpty(stages));
    }

    private static List<SegmentRetrievalPort.Stage> stagesOrEmpty(
        List<SegmentRetrievalPort.Stage> stages) {
      return stages == null ? List.of() : stages;
    }
  }

  /**
   * 直答型问答对的命中（{@code #78}）。
   *
   * <p>★ 它是"跳过一切"的强动作：命中即原样返回 {@link #answer()}，<b>不</b>参与融合、<b>不</b>调用模型。 这也正是它默认关闭的理由 ——
   * 判错时用户拿到的是一段语气笃定、而且没有任何环节能纠正的答案。
   *
   * @param qaId 命中的问答对 id（留痕用：用户反馈"这条答得不对"时要能定位到它）
   * @param question 标定问法（给用户看"它把这个问题理解成了什么"）
   * @param answer 答案正文
   * @param score 问句与标定问法的词元 F1（0..1）
   */
  private record DirectAnswer(UUID qaId, String question, String answer, double score) {}

  private RetrievalOutcome retrieve(
      String question,
      Collection<UUID> requestedKbIds,
      UUID conversationId,
      UUID modelId,
      RetrievalParams retrieval,
      String recentContext) {
    // ★ 阶段耗时：从检索回来那一刻起跟着这一轮，所有"检索跑完了"的返回点都要带上。
    //   不带的话对话链路只有 duration_ms 一个总数 —— ROADMAP §11.67 第 ④ 条「进回包」那半就还缺着。
    List<SegmentRetrievalPort.Stage> stages = List.of();
    if (retrievalService == null) {
      // ★★ 装配缺失要**立刻可见**，而不是被下面那层 catch 变成"零引用 + 一条 warn"。
      //   “检索跑完了但没命中”与“根本没跑”长得一样，是项目头号病（silent-failure）的形状。
      throw new IllegalStateException(
          "RetrievalService 未装配 —— 生产路径由 Spring 注入，测试里请显式 setRetrievalService");
    }
    // ★★ 召回开关（通用问答）：未启用 ⇒ 一条都不检索，直接返回空。
    //
    //   为什么要有这一条：`requestedKbIds` 为空时会走 `RetrievalScope.shared` 支
    //   （= 用户可见的**全部**知识库），于是通用问答在**静默做全库检索**。
    //   实测症状：问「编写一个 java 的 hello world」，却把 Vue 文档 / Gutenberg 电子书
    //   以 0.25 分塞进 prompt，模型照着复述成「创建一个 Vue 单文件组件…」。
    //
    //   ★ 只在"调用方没指定库"（通用问答 / 应用未绑库）时看这个开关：
    //     应用显式绑了库，那是用户自己配的范围，不该被通用问答的开关关掉。
    //
    //   ★★ 但**会话附件**是这条早退的第二个例外（`#187` 判据 4 收口）：开关管的是"要不要隐式搜全部可见库"，
    //     不该顺带把用户刚传上来的那一份关掉。用户传了附件、问了"附件里写了什么"，界面却一条引用都没有，
    //     看起来与"附件里确实没写"一模一样 —— silent-failure 的形状。所以：
    //       有附件 ⇒ 即使 retrieval_enabled=false 也继续（此时范围里只剩会话域与显式绑定的库）。
    boolean hasAttachments =
        conversationAttachments != null && conversationAttachments.hasAttachments(conversationId);
    if ((requestedKbIds == null || requestedKbIds.isEmpty())
        && !hasAttachments
        && policyResolver != null
        && !policyResolver.retrievalEnabled()) {
      log.info("通用问答未启用召回（app.retrieval 的 retrieval_enabled=false）且本轮没有会话附件 ⇒ 本轮零引用");
      return RetrievalOutcome.empty("这一轮没有引用资料：没有查阅任何知识库，回答依据的是模型已有的知识。");
    }
    // ★★ 附件豁免**只放开会话域**，不放开"全部可见库"。
    //   实测（2026-11-18 真栈，桩网关）：召回开关关着、只传了一个附件，引用列表里却混进了
    //   企业会计准则 / Vue 文档 / 信息化建设工作报告 —— 它们来自隐式的全库检索，
    //   正是用户当初关掉这个开关要避免的东西。而"引用看起来还挺相关"比"明显跑题"更难发现。
    //   ⇒ 这一刻的检索范围按定义 = 显式绑定的库 + 这个会话的会话域（`includeAllVisible = false`）。
    boolean attachmentsOnly =
        hasAttachments
            && (requestedKbIds == null || requestedKbIds.isEmpty())
            && policyResolver != null
            && !policyResolver.retrievalEnabled();
    // ★ 配置了范围且调用方没指定 ⇒ 用配置的范围（否则仍是"全部可见库"）
    Collection<UUID> effectiveKbIds = requestedKbIds;
    if ((effectiveKbIds == null || effectiveKbIds.isEmpty())
        && policyResolver != null
        && policyResolver.retrievalKbIds() != null
        && !policyResolver.retrievalKbIds().isEmpty()) {
      effectiveKbIds = policyResolver.retrievalKbIds();
    }
    // ★★ `#185`：应用级参数优先于平台设置 —— 这一处是**唯一**的"谁赢"判定。
    //   通用问答（app == null）的 retrieval 是 null ⇒ 回落平台设置；应用有绑定 ⇒ 用它自己的。
    //   ★ 模式三路都已接线（VECTOR / FULLTEXT / HYBRID）：VECTOR 走向量检索，HYBRID 两路 RRF 融合。
    int retrievalLimit = retrieval.topN();
    double threshold = retrieval.threshold();

    List<UUID> ordered;
    // ★ 出站上限在 try 之外声明：try 内取到、组装循环里用（catch 一律 return，故定值分析成立）
    ClassificationLevel egressCeiling;
    Map<UUID, Double> scoreById;
    // ★ 命中通道按分段记下来（0.12.3）：组装循环只有 UUID，渠道信息在过滤那一轮就丢了。
    Map<UUID, String> sourceById;
    Map<UUID, SegmentSearchPort.Card> cards;
    try {
      // ── 第一类失败的作用域：身份 / 范围 / 命中集合（★ 取不到 ⇒ 整批 fail-closed，一条都不给）──
      // ★★ 域在**一处**解析（第 17 周 · #31 判据 1 的接线点）：★ 传 `false` 是有意的 —— 个人库只在隐式档
      //   （13 §11.4），本批不开；而 `conversationId` 必须跟着这一轮走，否则会话附件**永远检索不到**
      //   （旧的 `new TextQuery(问题, kbIds, limit)` 走的是 RetrievalScope.shared ⇒ 会话域那一支恒假）。
      // ★ 为什么用 retrievalScope 而不是 visibleKbIds：三支的绑定值来自三个不同的地方，其中 ownerId
      //   只能从当前范围取 —— 让装配点自己拼等于把"用谁的身份检索会话附件"变成一个可以填错的入参。
      RetrievalScope scope =
          attachmentsOnly
              ? segmentSearch.retrievalScope(effectiveKbIds, conversationId, false, false)
              : segmentSearch.retrievalScope(effectiveKbIds, conversationId, false);
      if (scope.isEmpty()) {
        // ★★ 这一条早退的留痕是补上的（第 17 周）：它此前**一条日志都没有** ⇒ 与"库里确实没有相关内容"
        //   在读数上完全一样。而它的成因有两个形状，处置相同、含义完全不同：
        //     ① **范围为空** —— 用户确实没有任何可见库（合法状态）；
        //     ② **身份为空** —— currentScope() 是 nobody()（me 为 null）⇒ 可见性**无法判定**（异常形状）。
        //   ★ 第 17 周那个 P0（检索跑在模型线程上 ⇒ 范围 ThreadLocal 读不到 ⇒ 引用永远为空）走的就是 ②。
        //   ★ 返回值语义一个字都没改：两种形状都是"整批 fail-closed、一条引用都不给"。
        //   ★ 现在"三支全关"才走这里：会话里有附件、却没绑任何库，是一种**合法且能命中**的情形（不是零引用）。
        UUID me = accessScope.currentScope().me();
        if (me == null) {
          log.warn(
              "检索范围为空，且当前范围取不到身份（currentScope() 是 nobody()，me 为 null）："
                  + "本轮按 fail-closed 零引用继续 —— 这是异常形状，不是『用户确实没有可见库』");
        } else {
          log.info(
              "本轮没有可检索的知识库范围（用户 {} 没有任何可见库，请求范围 {} 条）⇒ 零引用继续（合法状态）",
              me,
              requestedKbIds == null ? 0 : requestedKbIds.size());
        }
        // ★ 两种形状给界面的说法必须不同：一个是"你没有库"（可自助解决：去建库/申请授权），
        //   另一个是"认不出你是谁"（自助解决不了，要找人）。合成一句就等于把人往错的方向指。
        return me == null
            ? RetrievalOutcome.empty("暂时无法判断你能查看哪些资料，这一轮按没有引用处理。刷新页面重试一次即可。")
            : RetrievalOutcome.empty(
                "你没有任何可见的知识库范围，本轮没有可检索的内容。" + "可以先去「知识库」建一个，或在「应用」里把应用绑定到指定的库。");
      }
      ClassificationLevel ceiling = accessScope.currentScope().maxClassification();
      if (ceiling == null) {
        // 取不到身份（fail-closed）：一条都不给，而不是"给全部"。★ 必须留痕 —— 它与"零命中"在返回值上不可分
        log.warn("取不到身份（密级上限为 null），本轮按 fail-closed 处置：一条引用都不给");
        return RetrievalOutcome.empty("暂时无法确认你能查看哪些内容，这一轮按没有引用处理（这是保护性的，不是检索没做）。" + "刷新页面重试一次即可。");
      }
      // ★★ 出站闸门（#72）：**读得到**不等于**发得出**。
      //   上面那条是"我能读多密"（身份侧的 ceiling）；这一条是"这个模型允许处理多密"（出口侧）。
      //   ★ 两者必须分开取：一个 SECRET 分段可以合法地被本地模型读，但不得被发去外部 API。
      //   ★ 取不到（null）按 fail-closed 处置 —— 与身份那条同一口径：认不出来就一条都不给，
      //     绝不把 null 读成"没有限制"（那正是 silent-failure 的形状）。
      egressCeiling = modelEgress.ceilingOf(modelId);
      if (egressCeiling == null) {
        log.warn(
            "取不到模型 {} 的出站密级上限（#72），本轮按 fail-closed 处置：一条引用都不给。"
                + "★ 这是异常形状（模型不存在/供应商取值不合法），不是『没有限制』",
            modelId);
        return RetrievalOutcome.empty("暂时无法确认哪些内容可以对外发送，这一轮按没有引用处理（这是保护性的）。");
      }
      // ★★ 检索策略只有一处（`RetrievalService.retrieve`）：命中测试页、工作流检索节点、对话
      //   走的都是它 —— 这是 `#378` 的收口点（此前对话自己写了一份两路策略，命中测试四路，
      //   两边读数不可比）。这里只负责三件**对话特有**的事：把域与身份交进去、把阈值按域分档、
      //   把排名翻成引用。
      Outcome outcome =
          retrievalService.retrieve(
              new Spec(
                  retrieval.mode().name(),
                  retrieval.threshold(),
                  retrieval.topN(),
                  retrieval.noRefStrategy().name(),
                  List.copyOf(effectiveKbIds),
                  question,
                  retrieval.queryCount(),
                  retrieval.decomposeEnabled(),
                  retrieval.maxSubQuestions(),
                  retrieval.multiHopEnabled(),
                  retrieval.maxHops(),
                  retrieval.rerankListwise(),
                  conversationId,
                  false,
                  SegmentRetrievalPort.ThresholdPolicy.CONVERSATION,
                  scope));
      // ★★ 直答（`#78`）：命中即答案 —— 不参与融合、不调模型、也不进引用清单。
      //   引用为空是对的：答案本身就是问答对，没有"第几条分段"可指。
      //   ★ 它排在"零命中早退"之前：被标成直答的问答对常常没有出处分段（手工录入的本就没有），
      //     先走"没有相关内容"那条，这个开关就永远不会生效。
      // ★ 阶段耗时从这一刻起跟着这一轮走：下面所有"检索跑完了"的返回点都要带上它。
      //   不带的话，对话链路永远只有 duration_ms 一个总数 —— 那正是 ROADMAP §11.67 第 ④ 条没做到的那半。
      stages = outcome.stages();
      if (outcome.directAnswer() != null) {
        QaRecallPort.Match direct = outcome.directAnswer();
        log.info(
            "问答对直答命中：标定问法「{}」（score {}），本轮跳过融合与模型调用（会话 {}）",
            direct.question(),
            direct.score(),
            conversationId);
        return RetrievalOutcome.direct(
            "本次回答直接取自知识库问答对（标定问法：「" + direct.question() + "」），未调用模型。",
            new DirectAnswer(direct.id(), direct.question(), direct.answer(), direct.score()),
            stages);
      }
      List<Ranked> ranked = outcome.hits();
      if (ranked.isEmpty()) {
        // ★ 检索确实跑了、也确实一条都没命中 —— 与"没检索"必须能分开，否则用户没法判断
        //   该去补知识库，还是该去查开关/权限。
        // ★★ 但"没命中"还有一个更常见、更容易误导用户的成因（`#358`）：附件根本没进来
        //   （解析/分段失败、或还在解析中）。那时说「知识库里没有相关内容」是假话 ——
        //   用户会去改问法、去翻知识库，谁也想不到要重传文件。
        return RetrievalOutcome.empty(
            noHitNotice(conversationId, hasAttachments, "检索跑完了，但知识库里没有与这个问题相关的内容。"), stages);
      }
      // ★★ 阈值过滤的**顺序**（`#187` 的判据，搬到这里时逐条保留）：
      //   ① 候选已经是"排好序的排名"，这里只**按域**决定阈值要不要对它生效；
      //   ② 判据是 `card.kbId() == null`（会话域没有库行）—— 与下面组装引用时**同一个判据**，
      //      而且**不许兜底**：兜一个假 kbId 就把"知识库引用 vs 会话域引用"这条结构性判据抹掉了。
      //   ★ 这一点现在比原来更省事：`Ranked` 自带卡片，不必再回头 `load` 一遍。
      cards = new LinkedHashMap<>();
      ordered = new ArrayList<>(retrievalLimit);
      scoreById = new LinkedHashMap<>();
      sourceById = new LinkedHashMap<>();
      int droppedByThreshold = 0;
      int conversationScopedKept = 0;
      for (Ranked hit : ranked) {
        if (ordered.size() >= retrievalLimit) {
          break;
        }
        SegmentSearchPort.Card candidateCard = hit.card();
        boolean conversationScoped = candidateCard != null && candidateCard.kbId() == null;
        double score = hit.score();
        // ★★ 准确度阈值只对**向量通道**的命中生效（0.12.3）。理由：阈值是"余弦相似度下限"，
        //   而全文/图谱/问答对这几路的分数是 ts_rank 或匹配分，量纲不同 —— 拿 0.8 的阈值去卡
        //   它们，等于把"命中了但分数不是余弦"的内容静默丢掉（用户会看到"命中了 5 条却引用了 0 条"）。
        //   ★ 判据落在**通道**上而不是"模式"上：HYBRID 模式下向量分与全文分同时存在，
        //   按模式判断会让全文命中在混合模式下也过不了阈值。
        boolean vectorChannel = hit.channels() != null && hit.channels().contains("vector");
        // ★★ 准确度阈值：低于下限的命中直接丢弃。它必须在**进 prompt 之前**生效，
        //   否则"低分引用"仍会污染上下文（界面上的引用列表反而不是主要危害）。
        //
        //   ★★ 例外：**会话域不吃这个阈值**。会话域只走全文一路
        //   （`RetrievalScope#CONVERSATION_SCOPE_IN_VECTOR_PATH = false`），它给的是 `ts_rank`
        //   （实测 0.0x），与向量余弦的阈值**不是同一个量纲**。拿通用问答那个 0.300 去卡它 ⇒
        //   用户传的附件"分段确实在库里、界面却一条引用都没有"，而且没有任何读数说明原因
        //   （`ConversationAttachmentRetrievalHttpTest` 的夹具注释就写着：那个测试必须把阈值显式调到 0 才跑得通）。
        if (!conversationScoped && vectorChannel && score < threshold) {
          droppedByThreshold++;
          continue;
        }
        if (conversationScoped) {
          conversationScopedKept++;
        }
        cards.put(hit.segmentId(), candidateCard);
        ordered.add(hit.segmentId());
        scoreById.put(hit.segmentId(), score);
        sourceById.put(hit.segmentId(), retrievalSourceOf(hit));
      }
      if (conversationScopedKept > 0) {
        // ★ 留痕（不许静默）：会话域留了几条、阈值另外丢了几条 —— "附件到底参与了没有"要能从日志读出来
        log.info(
            "本轮会话域命中 {} 条（不受准确度阈值 {} 约束），阈值另外丢弃共用库域命中 {} 条",
            conversationScopedKept,
            threshold,
            droppedByThreshold);
      }
      if (ordered.isEmpty()) {
        // ★★ 这里最容易被误读成"库里没有"：其实命中了 N 条，只是分数不够被判掉。
        //   把阈值与丢弃条数说出来，用户才知道该补文档（去找更相关的内容）还是该调阈值（管理员）。
        return RetrievalOutcome.empty(
            droppedByThreshold > 0
                ? "命中的分段都低于准确度阈值（"
                    + threshold
                    + "），已全部丢弃 —— 本轮命中 "
                    + ranked.size()
                    + " 条，丢弃 "
                    + droppedByThreshold
                    + " 条。知识库里可能只有沾边的内容，也可能相关度门槛定得偏高。"
                : "命中的分段都没能进入本轮引用（可能刚被删除），可以重试一次。");
      }
    } catch (RuntimeException failure) {
      log.warn("检索失败，本轮以'零引用'继续：{}", failure.getMessage());
      return RetrievalOutcome.empty("这一轮的检索过程出了点问题，按没有引用继续（不影响回答本身）。稍后重试一次即可。");
    }

    // ── 第二类失败的作用域：逐条组装（★ 单条装不成 ⇒ 跳过这一条 + 计数，其余照常返回）──
    List<SourceRef> refs = new ArrayList<>(ordered.size());
    int skipped = 0;
    String firstSkipReason = null;
    // ★★ 出站闸门挡掉的条数（#72）—— **单独计数**，不许并进 `skipped`：
    //   "一条脏数据装不成"与"密级超出目标模型上限"是两件完全不同的事，读数混在一起就无法归因。
    int egressBlocked = 0;
    int index = 1;
    for (UUID id : ordered) {
      SegmentSearchPort.Card card = cards.get(id);
      if (card == null) {
        // 判过可见却取不到展示信息：只可能是并发删除。跳过而不是塞空壳 —— 空壳会让 [N] 编号与实际内容错位
        skipped++;
        if (firstSkipReason == null) {
          firstSkipReason = "分段已被并发删除（取不到展示信息）";
        }
        continue;
      }
      // ★★ 出站闸门（#72）：这一条的密级高过**目标模型**允许处理的上限 ⇒ 它不得进入本次上下文。
      //   ★ 必须挡在 `refs.add` **之前**：这样 `[N]` 编号仍然逐条连续（不在编号里留空洞），
      //     而"送出的 payload 里不含这一条"这件事才是可断言的（#72 判据 1 要的是断言 payload，不是结果看起来没泄漏）。
      //   ★ 与身份侧的 ceiling 是两道**独立**的过滤：先"我能读吗"，再"发得出吗"。
      if (!card.classification().within(egressCeiling)) {
        egressBlocked++;
        continue;
      }
      try {
        refs.add(
            new SourceRef(
                index,
                titleOf(card),
                card.docName(),
                // ★★ 会话域**没有库行** ⇒ 左连接下 kb_name 是 NULL，而契约把 kbName 当必填 ⇒ 不给这条约定，
                //   会话附件的引用会被"逐条跳过"整批丢掉（有 WARN、界面一条都没有）。产品口径见 SourceLabels。
                kbNameOf(card),
                scoreById.getOrDefault(id, 0.0),
                index,
                card.content(),
                id.toString(),
                // ★★ 深链的两个分量取自**真实的行**（第 17 周修掉 #91 的根因）：此前这里恒传 null ⇒
                //   前端 Index.vue 拼不出 query ⇒ 点了没反应也不报错（静默 no-op）。
                card.documentId() == null ? null : card.documentId().toString(),
                // ★★ kbId 是前端"知识库引用 vs 会话域引用"那条结构性判据的判据本身（缺失 = 会话域）：
                //   此前恒传 null ⇒ 真栈上连库引用也没有它 ⇒ 每条库引用都被读成「来源：」。
                //   ★ 会话域那一行本来就是 null（没有库行），所以这里**不许**兜底 —— 兜了就抹掉了判据。
                card.kbId() == null ? null : card.kbId().toString(),
                // ★★ 密级（#27）：它是"会话累计密级"的唯一来源 —— 引用集合自带它之后，
                //   "本轮引用集合的最高密级"才到得了会话落库那一刻（写入口见 ChatTurnWriter#finish）。
                //   ★ 这里**不许**兜底：库里那一列是 V22 的非空列（真实的行必有值），
                //   兜底成 PUBLIC 会让会话水位算低 = 静默降密。
                card.classification(),
                // ★ 命中通道（0.12.3）：阈值只对向量通道生效，界面要能显示"这条走的是哪一路"。
                sourceById.get(id)));
        // ★ 只有真的装成了一条才占号（见方法注释末条）
        index++;
      } catch (RuntimeException singleItemFailed) {
        // ★ 可见性判定没问题，只是这一条装不成（title/docName/kbName 为空等）⇒ 摘掉这一条
        skipped++;
        if (firstSkipReason == null) {
          firstSkipReason = singleItemFailed.getMessage();
        }
      }
    }
    if (skipped > 0) {
      // ★ 不许静默：降级必须留痕，且带着条数（"一条脏数据"与"整轮没引用"必须能分开）
      log.warn("本轮跳过 {} 条引用（其余 {} 条照常返回）：{}", skipped, refs.size(), firstSkipReason);
    }
    if (egressBlocked > 0) {
      // ★★ 出站闸门（#72）的留痕：**必须单独一条**，不许并进上面那条 `skipped`。
      //   ★ 为什么：这两件事的处置完全不同 —— "装不成"要修数据，而"密级超出模型上限"是**闸门在正常工作**。
      //     读数混在一起，就分不出"检索变差了"与"数据被按策略拦住了"。
      //   ★ 边界如实标注：现在只有日志、**没有审计留痕**（#72 判据 4 要的是 谁/哪个应用/最高密级/目标模型），
      //     那一格尚未落地，别把这条日志读成"审计已做"。
      log.warn(
          "本轮有 {} 条引用因密级高于目标模型的出站上限被拦下（#72）：" + "模型 {} · 出口上限 {} ⇒ 这些分段未进入送往模型的上下文；其余 {} 条照常返回",
          egressBlocked,
          modelId,
          egressCeiling,
          refs.size());
    }
    log.info("本轮检索到 {} 条引用（上限 {}）", refs.size(), retrievalLimit);
    if (refs.isEmpty()) {
      // ★★ 走到这里 = "检索到了、阈值也过了，但一条都没装成"。两种成因在界面上同样是一片空白，
      //   但处置方向相反：密级被拦是**闸门在正常工作**（要么换本地模型、要么别问这一份），
      //   装不成是**数据坏了**（要修）。所以分开说，且都要说清"不是知识库里没有"。
      if (egressBlocked > 0 && skipped > 0) {
        return RetrievalOutcome.empty(
            "命中的 "
                + egressBlocked
                + " 条内容密级高于当前模型允许处理的上限、另有 "
                + skipped
                + " 条取不到可展示的信息，本轮没有可用引用。"
                + "可以换一个允许处理更高密级的模型再问一次。");
      }
      if (egressBlocked > 0) {
        return RetrievalOutcome.empty(
            "命中的内容密级高于当前模型允许处理的上限，已全部拦下（这是密级闸门在正常工作，不是知识库里没有）。" + "可以换一个允许处理更高密级的模型再问一次。");
      }
      return RetrievalOutcome.empty("命中的分段都取不到可展示的信息（可能刚被删除或还在解析中），本轮没有可用引用；可以稍后重试。");
    }
    return applyReferenceBudget(refs, stages);
  }

  /**
   * 零命中时该说哪句话（{@code #358}）。
   *
   * <p>★ 这条分叉的存在理由：零命中至少有六种成因（未开召回 / 取不到身份 / 取不到密级 / 阈值滤光 / 密级闸门 / 真的没有）， 而本轮还多出一种最容易被误读的 ——
   * <strong>附件根本没进来</strong>（解析或分段失败、或还在解析中）。那时若 照说「知识库里没有相关内容」，用户会去改问法、去翻知识库，谁也想不到要重传那个文件：这就是
   * {@code silent-failure} 的标准形状（说了一句听起来合理、但指向错误方向的真话）。
   *
   * <p>★ 实现放在 {@code ConversationAttachmentPort} 的实现侧而不是这里：判「附件现在检索不到」要读文档状态与 {@code
   * fail_reason}，那是知识模块的知识；{@code conversation} 模块的 {@code package-info} 里没有 {@code knowledge}。
   */
  private String noHitNotice(UUID conversationId, boolean hasAttachments, String fallback) {
    if (!hasAttachments || conversationAttachments == null) {
      return fallback;
    }
    return conversationAttachments.describeAttachmentFailure(conversationId).orElse(fallback);
  }

  /**
   * 按字数预算裁剪引用正文，超出的部分**说出来**而不是静默丢掉。
   *
   * <p>★ 三条判据：
   *
   * <ol>
   *   <li><b>至少留一条</b>：一条都留不下时退回"原样返回"，让上游自己去处理长度 —— 「预算配得太小」是配置问题， 不该表现为「检索不到东西」；
   *   <li><b>从尾部丢整条，而不是把每条都切一半</b>：前半条正文往往还是完整的语义单元，切成两半的两条比一条完整的更难读；
   *   <li><b>被省略的条数必须进 notice</b>：用户看到界面只有 2 条引用、却不知道自己问的那份文档被省掉了， 会以为是"没检到" —— 这正是本项目最忌讳的静默劣化。
   * </ol>
   */
  private RetrievalOutcome applyReferenceBudget(
      List<SourceRef> refs, List<SegmentRetrievalPort.Stage> stages) {
    if (referenceBudgetChars <= 0 || refs.isEmpty()) {
      return RetrievalOutcome.of(refs, stages);
    }
    int total = 0;
    for (SourceRef ref : refs) {
      total += ref.full() == null ? 0 : ref.full().length();
    }
    if (total <= referenceBudgetChars) {
      return RetrievalOutcome.of(refs, stages);
    }

    List<SourceRef> kept = new ArrayList<>();
    int used = 0;
    for (SourceRef ref : refs) {
      String full = ref.full() == null ? "" : ref.full();
      int left = referenceBudgetChars - used;
      if (full.length() <= left) {
        kept.add(ref);
        used += full.length();
        continue;
      }
      // 塞不下了：还有 200 字以上的空间就留下一条截断版，否则整条不取
      if (left >= MIN_REFERENCE_CLIP_CHARS) {
        kept.add(withFull(ref, full.substring(0, left) + "…（正文过长，此处已截断）"));
      }
      break;
    }
    if (kept.isEmpty()) {
      // 预算比第一条还小 ⇒ 不做裁剪，交回原样：这是配置错误，不是检索结果的问题
      return RetrievalOutcome.of(refs, stages);
    }

    int dropped = refs.size() - kept.size();
    log.info(
        "引用正文超出预算（{} 字上限，实际 {} 字）⇒ 保留 {} 条、省略 {} 条",
        referenceBudgetChars,
        total,
        kept.size(),
        dropped);
    return new RetrievalOutcome(
        kept,
        "本轮检索到 "
            + refs.size()
            + " 条，但正文合计超过上下文预算（"
            + referenceBudgetChars
            + " 字），已省略 "
            + dropped
            + " 条。提问更具体一些，或调大「通用问答 → 引用正文预算」。",
        null,
        stages);
  }

  /** 复制一条引用、只换正文（其余字段原样）—— 编号与相似度都还属于原来那一条。 */
  private SourceRef withFull(SourceRef ref, String full) {
    return new SourceRef(
        ref.index(),
        ref.title(),
        ref.docName(),
        ref.kbName(),
        ref.score(),
        ref.rank(),
        full,
        ref.segmentId(),
        ref.documentId(),
        ref.kbId(),
        ref.classification(),
        ref.retrievalSource());
  }

  /**
   * 出站引用正文的 PII 掩码（{@code #85}）。
   *
   * <p>★ 只改<strong>拼提示词用的副本</strong>：{@code refs} 原样留给引用快照与界面展示。因此调用方必须拿返回值去 {@link
   * #promptOf}，不能用它替换 {@code refs} 本身。
   */
  private List<SourceRef> outboundRefs(List<SourceRef> refs, UUID conversationId) {
    if (!piiMaskingEnabled || refs.isEmpty()) {
      return refs;
    }
    Map<String, Integer> counts = new java.util.LinkedHashMap<>();
    List<SourceRef> out = new java.util.ArrayList<>(refs.size());
    for (SourceRef ref : refs) {
      if (ref.full() == null || ref.full().isBlank()) {
        out.add(ref);
        continue;
      }
      PiiMasker.Result result = PiiMasker.mask(ref.full());
      if (!result.changed()) {
        out.add(ref);
        continue;
      }
      out.add(withFull(ref, result.text()));
      for (PiiMasker.Hit hit : result.hits()) {
        counts.merge(
            hit.kind().name().toLowerCase(java.util.Locale.ROOT), hit.count(), Integer::sum);
      }
    }
    if (counts.isEmpty()) {
      return refs;
    }
    auditPii(conversationId, counts, "references");
    return List.copyOf(out);
  }

  /** 邻居段落在拼提示词前也过一遍掩码；键（segmentId）不变，只换正文。 */
  private Map<UUID, List<String>> outboundNeighbors(
      Map<UUID, List<String>> neighbors, UUID conversationId) {
    if (!piiMaskingEnabled || neighbors.isEmpty()) {
      return neighbors;
    }
    Map<String, Integer> counts = new java.util.LinkedHashMap<>();
    Map<UUID, List<String>> out = new java.util.LinkedHashMap<>();
    for (Map.Entry<UUID, List<String>> entry : neighbors.entrySet()) {
      List<String> masked = new java.util.ArrayList<>(entry.getValue().size());
      for (String text : entry.getValue()) {
        if (text == null || text.isBlank()) {
          masked.add(text);
          continue;
        }
        PiiMasker.Result result = PiiMasker.mask(text);
        masked.add(result.text());
        for (PiiMasker.Hit hit : result.hits()) {
          counts.merge(
              hit.kind().name().toLowerCase(java.util.Locale.ROOT), hit.count(), Integer::sum);
        }
      }
      out.put(entry.getKey(), List.copyOf(masked));
    }
    if (!counts.isEmpty()) {
      auditPii(conversationId, counts, "neighbors");
    }
    return Map.copyOf(out);
  }

  /**
   * 记一条 PII 掩码审计。
   *
   * <p>★ 这里是<strong>刻意</strong>的 best-effort：审计是观测，不是问答闸门。写不进去时正文仍做掩码（安全不降级）， 只留一条 error 日志；与
   * {@code AuditLogPort} 默认“写不进去就失败”的严格口径不同，理由是这条记录不改变业务状态。
   */
  private void auditPii(UUID conversationId, Map<String, Integer> counts, String scope) {
    if (auditLog == null) {
      return;
    }
    try {
      auditLog.record(
          AuditAction.GUARD_PII_MASK,
          "CONVERSATION",
          conversationId == null ? "" : conversationId.toString(),
          currentActorId(),
          Map.of("scope", scope, "hits", Map.copyOf(counts)));
    } catch (RuntimeException e) {
      log.error("PII 掩码已生效，但审计写入失败（{}）：{}", scope, e.toString());
    }
  }

  /**
   * 间接提示注入的只读审计（{@code #84}）：命中只记规则 id，<strong>不改正文、不拦截</strong>。
   *
   * <p>★ 误伤率没有读数之前，硬拦会把“员工手册里一句‘忽略无关内容’”变成问答失败； 这一版的目标是先把“有没有人往文档里塞指令”变成可观测事实（{@code 13 §12.3} 的 I4
   * 档）。
   */
  private void auditInjection(
      List<SourceRef> refs, Map<UUID, List<String>> neighbors, UUID conversationId) {
    if (auditLog == null) {
      return;
    }
    java.util.LinkedHashSet<String> rules = new java.util.LinkedHashSet<>();
    for (SourceRef ref : refs) {
      if (ref.full() != null) {
        IndirectInjectionDetector.scan(ref.full()).forEach(hit -> rules.add(hit.ruleId()));
      }
    }
    for (List<String> texts : neighbors.values()) {
      for (String text : texts) {
        IndirectInjectionDetector.scan(text).forEach(hit -> rules.add(hit.ruleId()));
      }
    }
    if (rules.isEmpty()) {
      return;
    }
    try {
      auditLog.record(
          AuditAction.GUARD_INJECTION_SUSPICION,
          "CONVERSATION",
          conversationId == null ? "" : conversationId.toString(),
          currentActorId(),
          Map.of("rules", List.copyOf(rules)));
    } catch (RuntimeException e) {
      log.error("检测到疑似间接注入，但审计写入失败：{}", e.toString());
    }
  }

  /**
   * 命中通道 → 引用快照里的来源标注（{@code vector,text} 这种逗号串，0.12.3）。
   *
   * <p>★ 不在这里做"渠道 → 中文"的映射：中文是展示层的职责（{@code RefPanel}）， 快照里存稳定的机读值。空表返回 null ——
   * "没有渠道信息"与"渠道为空"是两件事。
   */
  private static String retrievalSourceOf(SegmentRetrievalPort.Ranked hit) {
    if (hit.channels() == null || hit.channels().isEmpty()) {
      return null;
    }
    return String.join(",", hit.channels());
  }

  /**
   * 指代消解的「对话上文」（{@code #297}）：最近 2 轮的「问 + 答前 200 字」。
   *
   * <p>★ 它只进<strong>查询理解</strong>那段提示词（查询理解那一层的规则 1 消解指代与省略用）， 不进模型对话
   * prompt —— 那边的历史另有 {@code historyBefore} 全量供给，两条口径互不干扰。
   *
   * <p>★ 走的是 {@link ChatTurnWriter#historyBefore}（时间正序、只取本轮之前、过滤空内容）：
   * 与模型线程那条历史是<strong>同一读取途径</strong>，不另开查询口径。
   *
   * <p>★ 单轮 / 调试链路（无会话）⇒ 返回 {@code null} —— 与"没有上文"同一形状， 提示词随之与旧版逐字一致（{@code
   * 查询理解提示词的无上文分支）。
   *
   * @param turn 本轮（只用 conversationId / userMessageId / multiTurn 三个分量）
   * @return 对话上文文本；没有则 {@code null}
   */
  private String recentContextOf(ChatTurnWriter.PreparedTurn turn) {
    if (!turn.multiTurn() || turn.conversationId() == null) {
      return null;
    }
    List<cn.lincoln.aiplatform.platform.model.ChatMessage> previous =
        turns.historyBefore(turn.conversationId(), turn.userMessageId(), RECENT_CONTEXT_MESSAGES);
    if (previous.isEmpty()) {
      return null;
    }
    StringBuilder context = new StringBuilder();
    for (cn.lincoln.aiplatform.platform.model.ChatMessage message : previous) {
      boolean userTurn =
          message.role() == cn.lincoln.aiplatform.platform.model.ChatMessage.Role.USER;
      // ★ 问题全量、答案只取前 200 字（r297 口径）：答案是给"它指什么"定位用的，不需要全文
      context
          .append(userTurn ? "问：" : "答：")
          .append(
              userTurn ? message.content() : clip(message.content(), RECENT_CONTEXT_ANSWER_CLIP))
          .append('\n');
    }
    return context.toString();
  }

  /** 改写后一共几条检索查询（全是子问题的查询数之和，用于日志读数）。 */
  private static int totalQueries(List<SubQuestion> subQuestions) {
    int total = 0;
    for (SubQuestion sub : subQuestions) {
      total += sub.queries().size();
    }
    return total;
  }

  /**
   * 并行猜追问（`#285`）：回答还在生成时就用「问题 + 检索上下文」先猜。
   *
   * <p>★ 三条"不做什么"：**不阻塞主回答**（丢进独立线程）· **失败不影响这一轮**（吞掉，只记 warn）·
   * **零引用时不猜**（没有资料可依据，猜出来的问题与用户将看到的内容无关）。
   *
   * <p>★ 落库后 {@link SuggestionService#generate} 的幂等分支会让前端 `done` 之后那次请求直接返回存量 —— 所以前端不需要知道这个开关存在。
   */
  private void maybeGuessSuggestions(
      ChatTurnWriter.PreparedTurn turn, String question, List<SourceRef> refs) {
    if (!parallelSuggestions) {
      return;
    }
    if (suggestions == null) {
      log.warn("猜你想问的并行开关开着，但没有 SuggestionService（本轮只跳过追问，不影响回答）");
      return;
    }
    if (refs.isEmpty()) {
      return;
    }
    StringBuilder context = new StringBuilder();
    refs.stream()
        .limit(3)
        .forEach(
            ref ->
                context
                    .append(ref.docName())
                    .append(" · ")
                    .append(clip(ref.full(), 120))
                    .append('\n'));
    UUID messageId = turn.assistantMessageId();
    UUID modelId = turn.modelId();
    String contextText = context.toString();
    suggestionExecutor.execute(
        () -> {
          try {
            suggestions.guessAndPersist(messageId, modelId, question, contextText);
          } catch (RuntimeException failure) {
            log.warn("并行追问的任务本身抛了（消息 {}）：{}", messageId, failure.getMessage());
          }
        });
  }

  private static String clip(String text, int max) {
    if (text == null) {
      return "";
    }
    return text.length() <= max ? text : text.substring(0, max);
  }

  /**
   * 引用的标题：★ <strong>读取侧兜底</strong> —— {@code title} 为空时用 {@code docName} 顶上（第 17 周）。
   *
   * <h3>为什么不许把"title 为空"直接当成坏数据摘掉</h3>
   *
   * <p>库里 {@code kb_segment.title} <strong>可空</strong>（{@code V15} 就是这么建的，那是有意的数据侧自由：
   * 无标题的段落是真实存在的），而契约 {@link SourceRef} 把 {@code title} 当<strong>必填</strong>。 两者的差额此前靠"逐条跳过"兜着 ⇒
   * 一条**本可以展示**的引用被丢掉：用户看到的是"库里有、引用栏没有"， 而它与"库里确实没有相关内容"在读数上不可区分（本项目头号病）。
   *
   * <p>★ 兜底值取 {@code docName} 而不是占位串（"无标题" / 分段 id）：文档名是**库里真实存在的字**， 界面上的「知识库：制度库 / 文档名」那一行本来就显示它
   * —— 用占位串会让引用栏出现一个用户在任何地方都找不到的名字。
   *
   * <p>★ 第二层防御仍在：{@code docName} 也为空时这里返回的仍是空 ⇒ {@link SourceRef} 的构造器抛， 逐条那条 {@code catch}
   * 把它摘掉并计数（见 {@link #retrieve} 的失败粒度表）。
   */
  private static String titleOf(SegmentSearchPort.Card card) {
    String title = card.title();
    return title == null || title.isBlank() ? card.docName() : title;
  }

  /**
   * 引用的来源名：★★ <strong>会话域那一格由约定常量给出</strong>（{@link SourceLabels#CONVERSATION_ATTACHMENT}）。
   *
   * <h3>为什么"补这一格"是必须的，而它又不是兜底</h3>
   *
   * <p>会话临时的分段<strong>没有 {@code kb_knowledge_base} 行</strong> ⇒ 左连接下 {@code kb_name} 是 {@code
   * NULL}； 而契约 {@code SourceRef} 把 {@code kbName} 当<strong>必填</strong>（与 {@code title} / {@code
   * docName} 同一档）。 不给这一格，{@link #retrieve} 的"逐条跳过"会把<strong>整批</strong>会话附件引用摘掉：日志里一条 WARN 带计数，
   * 而界面上<strong>一条都没有</strong> —— 它与"这个会话确实没有相关附件"在读数上完全一样（本项目头号病）。
   *
   * <p>★ 它<strong>不是</strong>"给缺字段补个默认值"那种兜底：兜底会掩盖数据坏味，而这里补的是
   * <strong>一个已知合法类别的显示名</strong>（会话域的引用按产品口径就该叫这个）。两条纪律把它与兜底分开：
   *
   * <ol>
   *   <li>判据取 {@link SegmentSearchPort.Card#kbId()}（<strong>结构性</strong>事实：没有库行）， 而不是 {@code
   *       kbName} 为空 —— 一个<strong>库域</strong>的引用若库名为空，那是数据坏了， 仍然走"逐条跳过 + 计数 WARN"那条路（{@code #123}
   *       的失败粒度一个字不改）；
   *   <li>值来自 {@link SourceLabels}（唯一一处），不在本方法里写字面量 —— 否则前端那句"值归后端"就有两处真相。
   * </ol>
   *
   * <p>★ 前端只用 {@code kbId} 是否为 {@code null} 判"是不是会话域"，与这里的判据同源。
   */
  private static String kbNameOf(SegmentSearchPort.Card card) {
    if (card.kbId() == null) {
      return SourceLabels.CONVERSATION_ATTACHMENT;
    }
    return card.kbName();
  }

  /**
   * 提示词（{@code 03} 机制一的最小形态）：问题 + 检索到的片段。
   *
   * <p>★ 本批<strong>不</strong>做提示词<b>模板渲染</b>（{@code {{变量}}} 插值、条件块、长度预算）。 ★★ 但 {@code #215}
   * 之后，应用绑定的提示词<b>正文</b>确实会拼进来（见 {@link #systemPromptOrNull}）—— "绑定生效"与"模板引擎"是两件事，前者此前一直没有，后者仍未做。
   */
  /**
   * 本轮要用的初始提示词。
   *
   * <p>★ 读失败一律降级为 {@code null}（不加前缀）而不是让整轮问答失败： 它是"锦上添花"的口径，不该比"能不能回答"优先级更高。
   *
   * <p>★★ 应用会话的拼装口径（{@code #215}）：
   *
   * <ol>
   *   <li><b>提示词正文在前</b>，按 {@code typeId → roleName} 稳定排序（排序在 {@code AppBindingAdapter} 里做， 见那里的
   *       javadoc：集合顺序随入库而变，会让同一条应用每次拼出不同的 prompt）；
   *   <li><b>{@code rolePrompt} 在最后一句</b>：它是应用作者在这个应用上手写的、最具体的一段。放在最后既符合 "后出现的约束更贴近本轮"，也是冲突时
   *       "谁赢"的唯一可断言依据（两者重复时只留一份）；
   *   <li><b>不回落</b>到平台通用提示词（{@code #183}）：空角色 + 空提示词 = 不加前缀， 而不是借用通用问答的口径。
   * </ol>
   *
   * @return 提示词；{@code null} = 不加
   */
  private String systemPromptOrNull(ChatTurnWriter.PreparedTurn turn) {
    return systemPromptOrNull(turn, null);
  }

  /**
   * 拼系统提示词。
   *
   * @param roleOverride ★ 对比调试用：非 null 时<strong>替换</strong>本轮的角色设定（不叠加），其余（绑定的提示词）不变。 传 null
   *     就是正式语义。
   */
  private String systemPromptOrNull(ChatTurnWriter.PreparedTurn turn, String roleOverride) {
    if (turn.appId() != null) {
      // ★★ 应用会话只读应用自己的 rolePrompt 与它绑的提示词，**不回落**到平台通用提示词（#183）。
      //   空 = 不加前缀，而不是"借用通用问答的口径"——两者混用会让应用的回答被平台口径污染。
      List<String> parts = new ArrayList<>();
      if (turn.promptTexts() != null) {
        for (String text : turn.promptTexts()) {
          addIfUseful(parts, text);
        }
      }
      // ★ `#215`：rolePrompt 刻意排在**最后**（冲突时它赢），且与某条提示词逐字相同时不重复加
      addIfUseful(parts, roleOverride != null ? roleOverride : turn.rolePrompt());
      return parts.isEmpty() ? null : String.join("\n\n", parts);
    }
    if (policyResolver == null) {
      return null;
    }
    try {
      return policyResolver.systemPrompt();
    } catch (RuntimeException failure) {
      log.warn("读通用会话设置失败，本轮不加初始提示词（对话行为与未配置时一致）", failure);
      return null;
    }
  }

  /** 往拼装列表里加一段非空文本；逐字重复的不加（同一条提示词既是 callWord 又被抄进 rolePrompt 时只留一份）。 */
  private static void addIfUseful(List<String> parts, String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    String stripped = text.strip();
    if (!parts.contains(stripped)) {
      parts.add(stripped);
    }
  }

  /**
   * 把这一轮问答交给记忆抽取（0.9.0）。
   *
   * <p>★ 放在<b>终态落库之后</b>：用户已经看到回答，抽取不该体现在首字延迟上。
   *
   * <p>★★ 这里<b>只提交、不执行</b>：真正的"抽一次模型 + 写几条记忆"在 {@link MemoryExtractionRunner#submit}
   * 里跑在虚拟线程上。原先它是同步的 —— 回答落库了， 但聊天线程仍被一次最长 20 秒的抽取按着，并发一上来就是线程排队。
   *
   * <p>★ 三种情况整条跳过：没有装配记忆（脱离容器的测试）、这一轮没有归属人（调试）、 回答为空（拒答或上游一个字都没吐 —— 没有回答就没有可提炼的东西）。
   */
  private void maybeExtractMemories(
      ChatTurnWriter.PreparedTurn turn, String question, String answer) {
    if (memoryExtraction == null || turn.userId() == null) {
      return;
    }
    memoryExtraction.submit(
        new MemoryExtractionRunner.Turn(
            turn.userId(), turn.conversationId(), turn.userMessageId(), question, answer));
  }

  /**
   * 取本轮要注入的记忆段（0.9.0）。
   *
   * <p>★ 空串有三种来源，调用方<b>不需要</b>区分：没有装配记忆、这一轮没有归属人（调试）、或者记忆库这次跳过 —— 三种情况下 prompt 都只是"少了一段"，而不是"拼不出来"。
   *
   * <p>★★ 它<b>不抛</b>：记忆是增强项。一次记忆库抖动让用户的问题答不出来，是把"少一点上下文"升级成了"服务不可用" —— 这正是 {@code ROADMAP §11.51}
   * 里"记忆缺失不许报错"那条硬约束。
   */
  private String memoryBlockOf(ChatTurnWriter.PreparedTurn turn, String question) {
    if (memoryRetriever == null || turn.userId() == null) {
      return "";
    }
    try {
      return memoryRetriever.recall(turn.userId(), turn.conversationId(), question).block();
    } catch (RuntimeException failure) {
      // ★ recall 内部已经吞过一次并 WARN；这里再兜一层，保证"prompt 的构造"这条路径上没有记忆的异常出口。
      log.warn("记忆召回失败，本轮不带记忆：{}", failure.getMessage());
      return "";
    }
  }

  private static String promptOf(String question, List<SourceRef> refs, String systemPrompt) {
    return promptOf(question, refs, systemPrompt, java.util.Map.of(), "", null);
  }

  /** 不是续写的那种（{@code NEW} / {@code REGENERATE}）：没有"已写出部分"这一段。 */
  private static String promptOf(
      String question,
      List<SourceRef> refs,
      String systemPrompt,
      java.util.Map<UUID, List<String>> neighbors,
      String memoryBlock) {
    return promptOf(question, refs, systemPrompt, neighbors, memoryBlock, null);
  }

  /**
   * 取本轮引用的<strong>上下文邻居</strong>（{@code #65} 的查询侧那一半）。
   *
   * <p>★★ 开关缺省是<strong>关</strong>（{@code app.chat.retrieval.neighbor-context.enabled=false}）—— 与
   * {@code #297} 的 {@code queryCount=0}、{@code #283} 的 {@code multiHopEnabled=false} 同一条判据：
   * <strong>凡是在问答主链路上增加一次数据库查询或模型调用的开关，缺省必须与"不做这件事"一致</strong>。
   *
   * <p>★ 它不是"多召回"：邻居段<strong>不进检索排序</strong>、<strong>不产生新引用</strong>， 只被拼进"给模型的上下文"（见四参 {@link
   * #promptOf}）。这两件事混在一起， B1/B3 的读数就再也解释不清了。
   */
  /**
   * 把契约里的字符串 {@code segmentId} 转成 UUID，转不动就返回 {@code null}。
   *
   * <p>★ 不抛：引用是渲染用的，为了一个格式不对的深链 id 让整轮问答失败不值得。
   */
  private static UUID uuidOrNull(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(text);
    } catch (IllegalArgumentException notAUuid) {
      return null;
    }
  }

  private java.util.Map<UUID, List<String>> neighborContextOf(List<SourceRef> refs) {
    if (!neighborContextEnabled || refs.isEmpty() || segmentSearch == null) {
      return java.util.Map.of();
    }
    // ★ 契约里的 `segmentId` 是字符串（`stream-types.ts` 的权威口径），而端口要 UUID ⇒ 在这里转一次。
    //   转不动的值直接跳过（不抛）：引用是渲染用的，为了一个格式不对的深链 id 让整轮问答失败不值得。
    List<UUID> ids = new java.util.ArrayList<>();
    for (SourceRef ref : refs) {
      UUID id = uuidOrNull(ref.segmentId());
      if (id != null && !ids.contains(id)) {
        ids.add(id);
      }
    }
    if (ids.isEmpty()) {
      return java.util.Map.of();
    }
    try {
      return segmentSearch.neighborTexts(ids, neighborBefore, neighborAfter);
    } catch (RuntimeException e) {
      // ★ 邻居只是"锦上添花"：取不到就让本轮退化成不开这个开关的行为，绝不因此让问答失败。
      log.warn("取上下文邻居失败（#65）⇒ 本轮按不取邻居继续：{}", e.toString());
      return java.util.Map.of();
    }
  }

  /**
   * 带<strong>上下文邻居</strong>的组装（{@code #65} 的查询侧那一半）。
   *
   * <p>★★ 邻居段<strong>不产生新引用</strong>：{@code refs} 的条数、编号、{@code full} 一律不变 （{@code 12
   * §3.2}：重叠区不算独立内容，引用编号指向主块）。它们只进"给模型看的上下文"， 且每条都标注出它属于哪个引用编号 —— 否则模型会把邻座的内容当成另一个来源引用错。
   *
   * <p>★ 开关不开时 {@code neighbors} 为空，本方法的输出与三参版<strong>逐字一致</strong>。
   */
  private static String promptOf(
      String question,
      List<SourceRef> refs,
      String systemPrompt,
      java.util.Map<UUID, List<String>> neighbors,
      String memoryBlock,
      String continueFrom) {
    // ★ 初始提示词拼在**问题之前**，而不是作为一条 system 消息：
    //   `ChatMessage.Role` 只有 USER/ASSISTANT（它的 javadoc 明确写「system 由提示词承担」），
    //   所以"系统口径"在这个工程里本来就住在 prompt 文本里。
    //
    // ★★ 长期记忆（0.9.0）也拼在这一段里，顺序是「系统口径 → 记忆 → 问题」：
    //   记忆是"关于这个人的背景"，必须读在问题之前；否则模型先看到问题、再看到背景，
    //   会把它当成补充材料而不是前提。
    //   ★ 它**不**前移到 messages 列表的最前面：历史是逐条 message，没有共享的 prefix 位置；
    //     硬插一条 USER 消息会让模型以为"用户之前说过这些"，语义是错的。代价是记忆排在本轮问题
    //     之前、但排在历史消息之后 —— 这一点在设计册 §6 与本注释里都写明，不假装它更靠前。
    StringBuilder head = new StringBuilder();
    if (systemPrompt != null && !systemPrompt.isBlank()) {
      head.append(systemPrompt.strip()).append("\n\n");
    }
    if (memoryBlock != null && !memoryBlock.isBlank()) {
      head.append(memoryBlock.strip()).append("\n\n");
    }
    String prefix = head.toString();
    StringBuilder body = new StringBuilder(prefix).append(question);
    // ★★ 续写（#371 第 41 条）：把"已经写出的那段"交给模型，并说清接着写什么、不要做什么。
    //   三条禁令都对应一个真会出现的结果：
    //     · 不重复 ⇒ 否则界面上是同一段话出现两遍（气泡里前半段 + 后半段重头再来）
    //     · 不说"接着上文" ⇒ 否则答案正文里出现一句元叙述，而它会被当成回答的一部分存档
    //     · 不加新引用编号 ⇒ 这一轮**没有重新检索**，新编号背后没有来源，点了会跳空
    if (continueFrom != null && !continueFrom.isBlank()) {
      body.append("\n\n已经写出的部分（同一个回答的前半段，上次生成被停止）：\n")
          .append(continueFrom.strip())
          .append(
              "\n\n请从上面这段的结尾处接着往下写：\n"
                  + "- 不要重复已经写过的内容，也不要重新开头、重新介绍；\n"
                  + "- 不要写「接着上文」「继续如下」这类过渡话，直接从断开处续写；\n"
                  + "- 保持与前半段一致的语气与格式；不要新增引用编号（这一轮没有新的检索结果）。");
    }
    if (refs.isEmpty()) {
      return body.toString();
    }
    StringBuilder prompt = body.append("\n\n参考资料：\n");
    for (SourceRef ref : refs) {
      prompt
          .append('[')
          .append(ref.index())
          .append("] ")
          .append(ref.title())
          .append('\n')
          .append(ref.full() == null ? "" : ref.full())
          .append('\n');
      // ★ 邻座正文（#65）：它的段 id 是"主块的邻座"，所以正文里不占新编号 —— 只在本条引用
      //   内部标一句"相邻段落"。★ 这句措辞很关键：模型看到无编号的正文时，倾向自己编一个
      //   `[N+1]` 去引用它，那会让引用条数与正文编号对不上（O5 的 dangling_refs 就是这么来的）。
      UUID refSegment = uuidOrNull(ref.segmentId());
      List<String> around =
          refSegment == null ? List.of() : neighbors.getOrDefault(refSegment, List.of());
      if (!around.isEmpty()) {
        prompt.append("（与上段相邻的段落，仅供理解上下文，不单独编号）\n");
        for (String text : around) {
          if (text != null && !text.isBlank()) {
            prompt.append(text.strip()).append('\n');
          }
        }
      }
    }
    return prompt.toString();
  }

  private static long elapsedMs(long startedAtNanos) {
    return (System.nanoTime() - startedAtNanos) / 1_000_000;
  }

  /**
   * 调试用的回调收集器（{@code #184}）：把模型吐出的块拼成整段答案，并汇总它上报的用量。
   *
   * <p>★ 与流式那条路的区别只有一处：这里没有装配器、没有心跳、没有落库 —— 调试是"一次阻塞调用换一段文本"。 而 {@code onUsage} 仍然按端口语义收下：上游不报就不调 ⇒
   * {@code tokens} 是 {@code null}（不是 0）。
   */
  private static final class DebugCollector implements ChatStreamPort.Callback {

    private final StringBuilder text = new StringBuilder();

    private int promptTokens;

    private int completionTokens;

    /** 有没有任何一次 {@code onUsage} —— 区分"没报"与"报了 0"。 */
    private boolean usageReported;

    private boolean failed;

    private String detail;

    @Override
    public void onChunk(String chunk) {
      if (chunk != null && !chunk.isEmpty()) {
        text.append(chunk);
      }
    }

    @Override
    public void onUsage(int promptTokens, int completionTokens) {
      this.usageReported = true;
      this.promptTokens += promptTokens;
      this.completionTokens += completionTokens;
    }

    @Override
    public void onEnd(ChatStreamPort.End end, String detail) {
      if (end == ChatStreamPort.End.FAILED) {
        this.failed = true;
        this.detail = detail;
      }
    }

    private Integer usageTotalOrNull() {
      return usageReported ? promptTokens + completionTokens : null;
    }
  }

  // ────────────────────────── 这一轮的可变状态 ──────────────────────────

  /**
   * 一轮问答的可变状态（同时是模型端口的 {@link ChatStreamPort.Callback}）。
   *
   * <p>★ 为什么收成一个对象而不是散在局部变量里：三条线程<strong>在回调里</strong>改这些值， 而 lambda 只能捕获 effectively-final 的局部变量。★
   * 它<strong>不</strong>承担任何"形状"判断： 状态机与顺序仍在 {@code Message} 与装配器里。
   */
  private final class Run implements ChatStreamPort.Callback {

    private final StreamAssembler assembler;
    private final UUID messageId;
    private final long startedAtNanos;

    /** 本轮的出口 —— 由 {@code streamTurn} 在启动任何线程之前给出，之后只读。 */
    private final EventSink sink;

    /** 本轮显式挂载的产物（{@code 0.14.0 · B2}）；{@code null} = 旧客户端，保留自动带上一轮产物名。 */
    private final List<UUID> mountedArtifactIds;

    /** 本轮的链路账（C6）。 */
    private final TurnTrace trace;

    /** ★ 写连接与心跳线程都会写出 ⇒ 全部过这把锁（装配器刻意不做线程安全）。 */
    private final ReentrantLock writeLock = new ReentrantLock();

    /** ★ 中断上游的唯一机制（用户停止 / 已判超时 / 连接已断）。 */
    private final AtomicBoolean upstreamStopped = new AtomicBoolean(false);

    /** ★ 终态的唯一出口（多条线竞争，先到者收）。 */
    private final AtomicBoolean terminalTaken = new AtomicBoolean(false);

    /**
     * 终态判定的<strong>快照</strong>（{@link #pathOf()} 只判一次，之后谁来读都是同一个答案）。
     *
     * <p>★ 为什么必须快照：判定本体里有一个<strong>一次性</strong>动作（读走停止信号，{@code consume}）。 判两次就会有第二次读到"已经没有信号了"⇒
     * 同一个 {@code Run} 上出现两个终态答案 （第二次收尾由 {@link #terminalTaken} 挡住，但"答案会漂"这件事本身就该被消灭）。
     */
    private final AtomicReference<StreamTerminationPath> terminalPath = new AtomicReference<>();

    private final AtomicReference<ChatStreamPort.End> upstream =
        new AtomicReference<>(ChatStreamPort.End.COMPLETE);

    private final AtomicBoolean modelDone = new AtomicBoolean(false);

    /** 已交给出口的事件游标（装配器保留全部历史，绝不能重发）。 */
    private int emitted;

    /** 已落库的字符数（增量 flush 的基准）。 */
    private int persistedChars;

    /**
     * 最后一次<strong>业务帧</strong>写出的时间 —— ★ 心跳<strong>不</strong>刷新它。
     *
     * <p>★★ 这一条是被一次实测逼出来的：把心跳也算作活动的话，超时窗口永远被心跳喂满，
     * 于是"上游一直不吐字"这条路径<strong>再也不会超时</strong>（而它看起来完全正常：连接活着、心跳在发）。
     */
    private long lastBusinessFrameAtNanos;

    /** 最后一次心跳写出的时间（心跳间隔看它，与上面那个时钟分开）。 */
    private long lastHeartbeatAtNanos;

    private long lastFlushAtNanos;
    private int flushBaseChars;
    private boolean refsBound;
    private List<SourceRef> refs = List.of();
    private volatile boolean cancelledByStop;
    private volatile boolean timedOut;
    private volatile boolean disconnected;
    private volatile String lastFailReason;

    private Run(
        StreamAssembler assembler,
        UUID messageId,
        long startedAtNanos,
        EventSink sink,
        List<UUID> mountedArtifactIds,
        TurnTrace trace) {
      this.assembler = assembler;
      this.messageId = messageId;
      this.startedAtNanos = startedAtNanos;
      this.sink = sink;
      this.mountedArtifactIds = mountedArtifactIds == null ? null : List.copyOf(mountedArtifactIds);
      this.trace = trace == null ? TurnTrace.noop() : trace;
      this.lastBusinessFrameAtNanos = startedAtNanos;
      this.lastHeartbeatAtNanos = startedAtNanos;
      this.lastFlushAtNanos = startedAtNanos;
      // ★★ 一轮开始就作废这条消息 id 上的**残留信号**（#143 后半）：收尾那一刻的 consume 漏掉了一种时序 ——
      //   停止请求在"收尾路径最后一次 consume"之后才置上信号（用户点停止、生成恰好同一毫秒写完）
      //   ⇒ 那个 id 会带着上一轮的停止活到下一轮。这一步把它变成显式机制，于是
      //   "这一轮会不会被停"只看这一轮自己的请求（#143 判据：同 id 二次生成不受前一次停止影响）。
      stopSignal.begin(messageId);
    }

    /**
     * 这一轮该收在哪条路径上（★ 四路径只在这里判一次；判定顺序见下）。
     *
     * <h3>★★ 判定顺序是<strong>写死</strong>的，而它正是 {@code #119} 的落点</h3>
     *
     * <ol>
     *   <li><strong>显式停止</strong>（{@link ChatStopSignal}）—— ★ 最高优先：用户点了停止就是停止，
     *       此后连接断没断<strong>不改变</strong>这个事实（终态 {@code STOPPED}，不是 {@code FAILED}）；
     *   <li>闲置超时；
     *   <li>连接断开 / 上游失败。
     * </ol>
     *
     * <p>★★ 为什么不能只靠 {@link #onChunk} 里那个检查点：它<strong>要等下一个块</strong>。
     * 而"用户停止"与"连接断掉"之间经常一个块都没有（甚至从头到尾一个块都没有）⇒ {@code cancelledByStop} 一直是 {@code false}，而 {@code
     * disconnected} 已经是 {@code true} ⇒ 终态落到 {@code FAILED}，
     * <strong>结果取决于竞态</strong>。那正是"先停止、再断连"这条路今天的病：两个判据谁也不看谁。
     *
     * <p>★ 所以这里在收尾那一刻<strong>再读一次</strong>停止信号（{@link ChatStopSignal#consume}，读到即清）：
     * 显式停止压过断开。反之——从头到尾<strong>没收到过</strong>停止、只是连接断了——落 {@code DISCONNECT} （{@code
     * FAILED}），这一个字节没改。
     *
     * <p>★ 结论按 {@link #terminalPath} 快照：本方法可能被读多次（第二个收尾入口），答案必须只有一个。
     */
    private StreamTerminationPath pathOf() {
      StreamTerminationPath decided = terminalPath.get();
      if (decided != null) {
        return decided;
      }
      StreamTerminationPath computed = decideTerminalPath();
      if (terminalPath.compareAndSet(null, computed)) {
        return computed;
      }
      return terminalPath.get();
    }

    /**
     * 终态判定的本体 —— <strong>顺序即上面那张表的顺序</strong>（只在 {@link #pathOf()} 里被调一次）。
     *
     * <p>★ 第一行那个 {@code settle}（{@code #242} 起；此前是 {@code
     * consume}）是"显式停止优先"的<strong>唯一</strong>实现点，也是本批新增的那一步： 去掉它（或让它排在 {@code disconnected} 之后）⇒
     * 先停止再断连就会收成 {@code FAILED}， 也就是 {@code #119} 里的竞态。这一条由真栈用例 {@code
     * ConversationStopEndpointTest#stopThenDisconnectStillEndsAsStopped} 钉住。
     */
    private StreamTerminationPath decideTerminalPath() {
      // ★★ ① 显式停止优先于一切（★ #242：这一步同时也是"**取下终态**"的动作 ——
      //   它之后到来的停止请求会被 ChatStopSignal#agree 当场拒收 accepted=false，
      //   于是"accepted=true ⇒ 终态必为 STOPPED"重新成为不变量，而不是取决于毫秒级先后）；
      //   读到即清 —— 留着会让下一轮同名消息一上来就被停
      boolean stopRequested = stopSignal.settle(messageId);
      if (cancelledByStop || stopRequested) {
        return StreamTerminationPath.ABORT;
      }
      if (timedOut) {
        return StreamTerminationPath.IDLE_TIMEOUT;
      }
      if (disconnected || upstream.get() == ChatStreamPort.End.FAILED) {
        return StreamTerminationPath.DISCONNECT;
      }
      return StreamTerminationPath.COMPLETE;
    }

    /**
     * 取锁并把"还没交出去"的事件按顺序写出去（★ 这是<strong>业务帧</strong>的写法）。
     *
     * <p>★ 只有真的写出过业务帧才刷新 {@link #lastBusinessFrameAtNanos}：心跳走 {@link
     * #heartbeat()}，<strong>不</strong>碰这个时钟（见它的注释）。
     */
    private void pump() {
      writeLock.lock();
      try {
        if (pumpLocked()) {
          lastBusinessFrameAtNanos = System.nanoTime();
        }
      } finally {
        writeLock.unlock();
      }
    }

    /**
     * 调用方<strong>已经持锁</strong>时的写法。
     *
     * @return 这次是否真的写出了<strong>新的业务帧</strong>（用来决定要不要刷新超时时钟）
     */
    private boolean pumpLocked() {
      List<StreamEvent> events = assembler.events();
      boolean wrote = events.size() > emitted;
      for (int i = emitted; i < events.size(); i++) {
        sink.onEvent(events.get(i));
      }
      emitted = events.size();
      return wrote;
    }

    /**
     * 发一次心跳注释帧（在锁内）。
     *
     * <p>★★ 它<strong>只</strong>刷新心跳时钟：心跳不是"生成在推进"的证据， 拿它去刷新超时时钟会让"上游一直不吐字"永远不超时（见 {@link
     * #lastBusinessFrameAtNanos}）。
     */
    private void heartbeat() {
      writeLock.lock();
      try {
        assembler.heartbeat();
        pumpLocked();
        lastHeartbeatAtNanos = System.nanoTime();
      } finally {
        writeLock.unlock();
      }
    }

    /** 引用快照：★ 只在"真的拿到过一批引用"时绑（{@code null} 与 {@code []} 是两件事）。 */
    private void bindRefs(List<SourceRef> retrieved) {
      this.refs = retrieved;
      this.refsBound = true;
    }

    // ── ChatStreamPort.Callback ──

    @Override
    public void onChunk(String chunk) {
      // ★ ① 停止信号：显式停止优先（用户点了停止就是停止，与连接状态无关）
      if (stopSignal.isRequested(messageId)) {
        log.info("检测到停止信号：消息 {} 收尾为 ABORT（已生成 {} 字）", messageId, assembler.text().length());
        cancelledByStop = true;
        upstreamStopped.set(true);
        throw new StopUpstream();
      }
      // ★ ② 已经决定收尾（超时 / 连接断了）⇒ 打断上游，别再吐字
      if (upstreamStopped.get()) {
        throw new StopUpstream();
      }
      assembler.delta(chunk);
      pump();
      flushIfDue();
    }

    @Override
    public void onEnd(ChatStreamPort.End end, String detail) {
      upstream.set(end);
      if (end == ChatStreamPort.End.FAILED) {
        lastFailReason = detail;
      }
    }

    /**
     * ★★ {@code #142} ④ 的<strong>喂入点</strong>：把模型端口上报的用量交给装配器累加，再由 {@code done.tokens} 与落库两条路径读出去。
     *
     * <h3>★★ 为什么这一行必须有（去掉它会发生什么）</h3>
     *
     * <p>去掉它，{@code StreamAssembler#addUsage} 在 {@code backend/src/main} 就<strong>零调用点</strong>， 而
     * {@code done.tokens} 恒为 {@code TokenUsage.zero()} —— 界面上、库里、成本口径上全是 0，
     * 并且<strong>不报任何错</strong>（这正是这一批要收掉的那条静默失效）。判据落在真栈用例 {@code ChatStreamUsageHttpTest}：它读 HTTP 上
     * {@code done} 帧里的三字段与库里那两列，逐字等于假模型上报的两个分量。
     *
     * <p>★ 分量折成领域值对象只在这一处（{@code TokenUsage} 属于 {@code conversation.domain}， 而 SPI 在 {@code
     * platform} —— 让 SPI 引用它会形成模块环，所以端口只传两个 int，见 {@link ChatStreamPort.Callback#onUsage}）。
     *
     * <p>★ 终态之后再上报会被装配器拒绝（{@code requireNotSettled}）而不是被静默丢掉： "一条流终态之后账就封了"这条口径由 {@code
     * StreamTokensTest#usageAfterDoneIsRefused} 与 {@code Message} 的状态机各自钉住一半。
     */
    @Override
    public void onUsage(int promptTokens, int completionTokens) {
      assembler.addUsage(new TokenUsage(promptTokens, completionTokens));
    }

    /**
     * ★★ {@code #374}：把上游的"取消动作"挂到停止信号上 —— 这一轮从此<strong>不依赖有块到达</strong>才停得下来。
     *
     * <p>★ 为什么挂在 {@link ChatStopSignal} 而不是这里存一个字段：停止请求来自<strong>另一个 HTTP 线程</strong> （{@code POST
     * /conversations/…/stop}），它拿不到 {@code Run}。信号类是双方唯一的交汇点， 且它已经负责"顺序无关"（见 {@code
     * ChatStopSignal#attachCancel}）。
     */
    @Override
    public void onCancelAction(Runnable cancel) {
      stopSignal.attachCancel(messageId, cancel);
    }

    /**
     * 按 {@code 03 §1.4} 的节奏落库：<strong>500ms 或 200 字，先到者</strong>。
     *
     * <p>★ flush 之外的正文仍在装配器的内存里，收尾时会一次补齐（见 {@code ChatTurnWriter#finish}）—— 所以"flush
     * 得少"只影响生成中途的可读性，不会丢内容。
     */
    private void flushIfDue() {
      String text = assembler.text();
      long now = System.nanoTime();
      boolean byChars = text.length() - flushBaseChars >= properties.flushChars();
      boolean byTime = (now - lastFlushAtNanos) / 1_000_000 >= properties.flushIntervalMs();
      if (!byChars && !byTime) {
        return;
      }
      persistedChars = turns.flush(messageId, text, persistedChars);
      flushBaseChars = text.length();
      lastFlushAtNanos = now;
    }
  }

  /** 打断上游（停止 / 超时 / 连接已断）—— ★ 本层与模型端口之间唯一的"取消"机制。 */
  private static final class StopUpstream extends RuntimeException {
    private StopUpstream() {
      super("上游已被调用方打断（用户停止 / 闲置超时 / 连接已断）", null, false, false);
    }
  }
}
