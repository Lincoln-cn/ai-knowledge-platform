/**
 * 流式问答契约 —— 全平台**唯一**一套。
 *
 * 原项目有 4 个来源（api/chat.js、api/chat/chat.js、workFlowChat 内手写解析、
 * axios.js 的 postStream），各自解析、各自管中断。这里固定为一套事件契约：
 *
 *   meta     连接建立，带 messageId / traceId / model
 *            —— 先有 meta 才谈得上「生成中停止」
 *   refs     检索先于生成，引用先到，可边看答案边点引用
 *   delta    逐字增量
 *   question 向用户提问（用户答完后同一轮继续）
 *   artifact 结构化产物（当前为 suggestions）
 *   done     终态收尾：GENERATED / STOPPED / FAILED
 *   error    失败原因与下一步；之后仍会走 done 收尾
 *
 * 传输层保证（lib/sse.ts）：无论正常收尾、用户 abort、半途断流还是闲置超时，
 * onDone **恰好回调一次**；abort 场景不触发 onError，且已生成内容一律保留。
 *
 * 后端用 SSE(text/event-stream) 实现；前端换传输只需替换 lib 层实现，本文件不变。
 */
/* ────────────────────────── 传输层硬保证（契约，不是注释装饰） ────────────────────────── *
 *
 * 下面四条是**后端必须实现**的形状与行为。没写进这里的保证，后端可以合理地不做；
 * 写进来了就必须做，前端按此验收。
 */

// ★ 密级的机器码类型 —— 与 `types.ts` 同一处定义（标识符 = 线上值 = 库存值三者同名）
import type { ClassificationLevel } from './types'

/**
 * ① 心跳帧 —— wire 形状。
 *
 * SSE **注释帧**：一整行以 `:` 开头，推荐载荷 `keep-alive`：
 *
 *     : keep-alive\n\n
 *
 * - 不是业务事件，没有 `event:`/`data:`；解析端必须**跳过**（不得当成 message）
 * - 用途：证明连接仍活着（反向代理 60s 空闲超时会掐断无字节的连接）
 * - 发送方在**无业务帧可发**的间隙（模型思考、检索）按 `HEARTBEAT_INTERVAL_MS` 发
 */
export type HeartbeatComment = `:${string}`

/** 心跳注释帧的行首（SSE 规范 comment line） */
export const HEARTBEAT_PREFIX = ':'

/** 心跳推荐载荷。解析端只认前缀 `:`，不按载荷匹配 */
export const HEARTBEAT_PAYLOAD = 'keep-alive'

/**
 * 心跳间隔（毫秒），后端在无业务帧时按此间隔发。
 * **契约约束**：`HEARTBEAT_INTERVAL_MS × 3 ≤ IDLE_TIMEOUT_MS`
 * —— 连续丢 2 个心跳仍不会被前端闲置超时误判，第 3 个间隔到来前必有新帧。
 */
export const HEARTBEAT_INTERVAL_MS = 20_000

/**
 * 前端闲置超时（毫秒）：连续此时长内**一帧都未收到**（业务帧或心跳都算）即判连接吊死。
 * 数值关系（契约，两边都要遵守）：
 *   心跳 20s × 3 = 60s = 闲置超时
 *   ⇒ 心跳必须**重置**闲置计时器（心跳是存活信号）；
 *   ⇒ 后端最长静默 20s，前端最长容忍 60s，留两个心跳的余量。
 */
// ★★ 300_000 而不是 60_000（`#181` 的第三道同类上限，这一道在**前端**）
//
//   实测：CPU + qwen2.5:1.5b 上，一轮 400 字的回答，后端要 **62~90 秒**才写出第一个字节
//   （`ChatPortFallbackStreamAdapter` 是"先完整生成再回放"，首字节 = 全量生成时间）。
//   而这里原来是 60_000 ⇒ 前端在 60 秒时 abort 并报「连接中断」，
//   后端却继续生成、照常落库 ⇒ 用户看到的是
//   **「没有流式渲染 + 报错，重进会话却有回复」**（完全符合实测日志：17:49:04 开始，
//   17:50:34 上游才返回，而前端早在 60 秒就放弃了）。
//
//   ⇒ 它必须 **≥ 后端 `app.chat.idle-timeout-ms`（240s）**，否则前端永远比后端先放弃，
//     后端的 idle 配多大都没意义。这里取 300s（留 60s 余量）。
//
//   ★ 同时维持契约约束：`HEARTBEAT_INTERVAL_MS × 3 ≤ IDLE_TIMEOUT_MS`
//     （20_000 × 3 = 60_000 ≤ 300_000 ✔）。
//   ★ 这不是"把超时调大就完了"：首字节 = 全量生成时间这件事本身是缺陷（见 #181 的正文），
//     真解法是让流式**边生成边发**（Ollama `stream=true`）。在那之前，前端不能比后端先死。
export const IDLE_TIMEOUT_MS = 300_000

/**
 * ② 终态必达 —— `done` / `error` 的收口纪律。
 *
 * 任何终止路径（正常完成 / 用户停止 / 连接断开 / 超时）**恰好产出一次**终态：
 * `onDone` 有且仅有一次回调，`StreamDone.status ∈ StreamStatus`。
 *
 * 中断路径（连接断开、超时、半途断流）必须至少给出 `onError` 或 `onDone` 之一；
 * **不允许「无错且无终态」** —— 那会让界面永远停在「生成中」。
 *
 * 服务端 `error` 帧之后仍必须跟 `done` 帧收尾（error 不是终态，done 才是）。
 */
export type StreamTerminationPath =
  /** 正常写完 → done(GENERATED|FAILED) */
  | 'COMPLETE'
  /** 用户主动停止 → done(STOPPED) */
  | 'ABORT'
  /** 连接断开 / 半途断流 → error? + done(FAILED) */
  | 'DISCONNECT'
  /** 闲置超时 → error + done(FAILED) */
  | 'IDLE_TIMEOUT'

/**
 * ★★ `ABORT` 与 `DISCONNECT` 靠什么分开（`#119` 的收口，读这一段的都是要动这条链的人）。
 *
 * `ABORT` 是**用户意图**，它必须由一次**显式请求**表达，不能由"连接没了"推断 ——
 * 而 `abort()`（`lib/sse.ts` 掐 fetch）在服务端**只表现为"连接断了"**。
 * 所以停止的表达位是契约里的 `stopMessage`
 * （`POST /conversations/:conversationId/messages/:messageId/stop`，见 `conversations.ts`）。
 *
 * 调用方的顺序是**写死的**（`useChatSession` 的 `stop`）：先发停止请求、**再** `abort()`，
 * 且请求成功与否都要 `abort()`（只发不 abort ⇒ 流一直挂着；只 abort 不发 ⇒ 服务端分不出这两件事）。
 *
 * ★ 「还没收到 `meta` 就点停止」的降级**写在 `stopMessage` 的注释里**：那时拿不到 `messageId`，
 * 只能跳过请求直接 `abort()` —— 服务端按 `DISCONNECT` 收（`FAILED`）。这条降级是契约的一部分，
 * 不许在实现里悄悄改成别的形状。
 */

/**
 * ③ 任务推进与前端连接无关。
 *
 * 任务（问答生成、向量化进度、导入等）的**唯一真相源在后端**；
 * 前端断连**不得**导致后端停止、回滚或取消任务进程 —— 断连只影响「看到」，不影响「做」。
 *
 * 前端轮询 / SSE 都只是**读取通道**：有进行中任务时前端才轮询或订阅；
 * 重连后靠 REST 补拉状态，不得假设服务端会因连接关闭而取消任务。
 * （本条是硬保证，不是「目前恰好这么做」。）
 */
export interface TaskProgressOwnership {
  /** 唯一真相源在后端 */
  readonly sourceOfTruth: 'server'
  /** 前端断连不影响任务推进 */
  readonly survivesClientDisconnect: true
}

export interface StreamMeta {
  messageId: string
  traceId: string
  model: string
  /**
   * 这一轮落到哪条会话。
   *
   * ★ 请求不带 `conversationId` 时，后端**续写"最近一条同 (归属人, 应用) 的会话"**
   * （那样子，公开面/免登录调用才不会因为每轮新建而"刷新后读不回历史"）。
   * 所以调用方维护自己的会话状态只能靠这个字段 —— 去列表里猜最新一条，并发下必然猜错。
   *
   * 可选：应用调试卷等"没有终端用户会话"的档位不下发。
   */
  conversationId?: string
}

export interface SourceRef {
  /** 正文里 [N] 的编号，从 1 连续递增 */
  index: number
  title: string
  docName: string
  kbName: string
  score: number
  rank?: number
  full?: string
  /** 分段 id —— 「跳转到分段管理」深链用（`/knowledge?segment=`） */
  segmentId?: string
  /** 所属文档 id —— 深链用（`/knowledge?doc=`） */
  documentId?: string
  /** 所属知识库 id —— 深链用（`/knowledge?kb=`） */
  kbId?: string
  /**
   * 这一条引用（分段）的密级（机器码 `PUBLIC` / `INTERNAL` / `SECRET` / `CONFIDENTIAL`）。
   *
   * ★ **它的用途只有一处**：会话累计密级 = `max(历史引用的 classification)` —— 「一旦引用过机密，
   * 整个会话就是机密的」，语义见 `13 §2.2`；跨轮只升不降，落库在 `cv_conversation.max_classification`。
   *
   * ★★ **写入侧（后端）是必填，这里的 `?` 只服务两件事**（与 `title` / `docName` / `kbName`
   * 同一落法：契约允许缺、生产端不许缺）：
   *   1. mock 与历史快照可以不写它；
   *   2. 今天**没有前端消费点**，缺了照样渲染。
   *
   * ★ 为什么"缺了"必须被当成错误而不是兜底成 `PUBLIC`：兜底 = 会话水位算低 ⇒ **静默降密**
   * （会话从机密掉回公开，不报错、不留痕）。后端 `SourceRef` 的构造器因此对它做非空校验。
   */
  classification?: ClassificationLevel
  /**
   * 命中通道（`vector,text` 这种逗号串，0.12.3）—— 阈值只对向量通道生效，
   * 界面要能显示「这条走的是哪一路」，否则用户看到低于阈值的引用会以为阈值没生效。
   *
   * ★ 放在 `classification` 之后：契约的冻结顺序是「后端 record 的分量序」，新字段只能追加在末尾。
   */
  retrievalSource?: string
}

export type Artifact =
  | { type: 'suggestions'; items: string[] }
  | { type: 'chart'; spec: unknown }
  | { type: 'mindmap'; spec: unknown }

export type StreamStatus = 'GENERATED' | 'STOPPED' | 'FAILED'

export interface StreamDone {
  status: StreamStatus
  messageId: string
  tokens: { prompt: number; completion: number; total: number }
  durationMs: number
}

/**
 * 生成模式。缺省 `NEW` = 正常新一轮。
 *  - `REGENERATE` 覆盖 `targetMessageId` 对应的原答案（不新增消息对）
 *  - `CONTINUE`   接着 `targetMessageId` 已生成的内容续写（不伪造新问句）
 */
export type ChatMode = 'NEW' | 'REGENERATE' | 'CONTINUE'

/** 检索分段耗时（与后端 `SegmentRetrievalPort.Stage` 同名同形）。
 *
 * ★ 与引用同一帧到达（后端 `StreamEvent.References` 的第三个分量）：
 *   它回答的是"这批引用花了多久才来"，与 refs 是同一件事的两面。
 *   分成两个事件就允许了"refs 到了、读数没跟上"。
 */
export interface RetrievalStage {
  /** 阶段名，例如「查询理解」「全文检索」「重排」。 */
  name: string
  /** 该阶段耗时（毫秒）。 */
  ms: number
  /** 该阶段产出的条数（没有条数概念时后端不填）。 */
  count?: number
}

export interface ChatStreamOptions {
  /** 应用 id；不传为通用问答 */
  appId?: string
  conversationId?: string
  question: string
  attachmentIds?: string[]
  /** 是否允许模型思考（由应用配置与模型能力共同决定） */
  thinking?: boolean
  /** 免登录场景的访问凭证，替代 Authorization 头 */
  credentialToken?: string
  /** 生成模式；不传按 `new` 处理 */
  mode?: ChatMode
  /** 重生成 / 继续生成的目标助手消息 id */
  targetMessageId?: string
  /**
   * 列表重排（LLM listwise）的**请求级**开关：`undefined`/`null` = 跟随应用 / 全局 ·
   * `true` = 本次强制开 · `false` = 本次强制关。优先级：请求 > 应用 > 全局。
   */
  rerankListwise?: boolean | null

  /**
   * 续跑哪个智能体任务（`0.11.0` · A6）：不传 = 普通一轮。
   *
   * ★ 它表达的是"接着上一次暂停的任务跑"，服务端会读回那个任务的计划与已走步数，
   *   不重新规划。`question` 仍然要带（那是这一轮要问的话），目标以任务表的 `goal` 为准。
   */
  resumeTaskId?: string

  /**
   * 本轮显式挂载的产物（`0.14.0` · B2）：不传 = 旧客户端（服务端保留自动带上一轮产物名）；
   * 空数组 = 明确不带；非空 = 只带这些（服务端会校验属于本会话）。
   */
  mountedArtifactIds?: string[]

  onMeta?: (meta: StreamMeta) => void
  /**
   * 引用到达（**零命中也会回调**，`refs` 为空数组）。
   *
   * @param refs 引用列表，可能为空
   * @param notice **零命中时**给用户看的一句话原因（`null` = 后端没有可说的）。
   *   ★ 有引用时后端一律不发它；没有它，界面分不出"没开召回 / 取不到身份 / 阈值滤光 /
   *     密级拦下 / 库里确实没有"—— 五件完全不同的事，界面长得一模一样。
   */
  onRefs?: (
    refs: SourceRef[],
    notice?: string | null,
    stages?: RetrievalStage[] | null
  ) => void
  onDelta?: (chunk: string) => void
  onArtifact?: (artifact: Artifact) => void
  onDone?: (result: StreamDone) => void
  onError?: (reason: string, hint?: string) => void
  /**
   * 模型请求执行一个工具（`0.10.x` · S2 事件 `tool_call`）。
   *
   * ★ 执行是后端同步做的，前端只负责「让人看见这一步在发生」—— 它不是授权，
   *   真正的权限闸门在注册表的可见集与 executor 那一侧（`ToolLoop` 的判据）。
   */
  onToolCall?: (call: ToolCallProgress) => void
  /**
   * 工具执行结束（`0.10.x` · S2 事件 `tool_result`）。
   *
   * ★ 失败不是异常：`status` 除了 SUCCEEDED 之外的值都是"这条工具没成"，界面据此显示原因，
   *   而这一轮对话本身仍然可以正常收尾（`ToolLoop` 的失败口径）。
   */
  onToolResult?: (result: ToolResultProgress) => void
  /**
   * 智能体任务进度（`0.11.0` · A5 事件 `task`）。
   *
   * ★ 同一个 `taskId` 会有多条（开始、推进、终态），前端按最新一条覆盖即可 —— 它不是"一次性事件"。
   */
  onTask?: (task: TaskProgress) => void
  /**
   * 模型在对话中途向用户提问（`0.15.0` · 社区工具 AskUserQuestion）。
   *
   * ★ 回答走独立 REST（`answerQuestion`），不是 SSE 回写 —— SSE 是单向的；回答后同一条流继续出
   *   `delta`，所以页面**不能**因为收到 question 就结束"生成中"。
   */
  onQuestion?: (question: StreamQuestion) => void
  /**
   * 传输层心跳（`: keep-alive` 注释帧）。收到即回调；业务层通常忽略。
   * 有它才谈得上「心跳帧被真的发出」可被观测/断言（见 mock/stream.ts）。
   */
  onHeartbeat?: () => void
}

/** 模型向用户提出的一个问题（`question` 事件）。 */
export interface StreamQuestion {
  questionId: string
  conversationId: string
  questions: StreamQuestionItem[]
}

export interface StreamQuestionItem {
  header?: string
  question: string
  multiSelect: boolean
  options: { label: string; description?: string }[]
}

/** 工具调用的过程态：只活在本次流式过程中，不落库（历史回读看不到它） */
export interface ToolCallProgress {
  callId: string
  toolName: string
  /** 参数 JSON 原文；界面上用它说清"它打算做什么" */
  args: string
  seq: number
}

/** 工具结果的过程态 */
export interface ToolResultProgress {
  callId: string
  toolName: string
  /** `SUCCEEDED` / `FAILED` / `DENIED` / `TIMEOUT` / `CANCELLED`（后端五态原样透传） */
  status: string
  content: string
  truncated: boolean
  durationMs: number
}

/**
 * 智能体任务的进度（`0.11.0` · A5 事件 `task`）。
 *
 * ★ 与 `tool_call/tool_result` 是两层：任务说"这一轮在完成什么"，工具说"为了完成它调用了什么"。
 *   进度不进正文 —— 它是过程，正文是结果；前端把它渲染成卡片。
 *
 * ★ `step` 是**已完成**步数，`totalSteps` 是计划步数（`0` = 没拿到计划，按最小步骤推进）。
 */
export interface TaskProgress {
  taskId: string
  /** `RUNNING` / `PAUSED` / `SUCCEEDED` / `FAILED` / `CANCELLED`（后端原样透传） */
  status: string
  step: number
  totalSteps: number
}

export interface StreamHandle {
  readonly messageId: string
  /** 主动停止。停止后已生成内容必须保留，不做清屏 */
  abort: () => void
}
