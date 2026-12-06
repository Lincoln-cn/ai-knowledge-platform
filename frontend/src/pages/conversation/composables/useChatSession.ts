import { computed, reactive, ref, type Ref } from 'vue'
import { conversationsApi, streamApi } from '@/api'
import type {
  ChatAttachment,
  ChatMessage,
  Conversation,
  MessageStatus
} from '@/api/conversations'
import type {
  ChatMode,
  RetrievalStage,
  SourceRef,
  StreamHandle,
  StreamQuestion,
  TaskProgress
} from '@/api/stream-types'
import { ApiError } from '@/api/types'

/* ── 本模块展示用扩展类型（契约字段之外的可选补充） ── */

export interface AppBrief {
  id: string
  name: string
  icon: string
  description: string
  type: string
  modelName: string
  modelId: string
  prologue: string
  quickQuestions: string[]
  kbNames: string[]
  multiTurn: boolean
  thinkingEnabled: boolean
  hasKnowledge: boolean
}

export type ConversationEx = Conversation & { app?: AppBrief }

/** 契约 ChatMessage.attachments 落盘前后的兼容读写（字段可选） */
export type ChatMessageEx = ChatMessage & {
  attachments?: ChatAttachment[]
  /**
   * 后端关于这一轮引用的说明（见 `stream-types.ts` 的 `onRefs`）。
   *
   * ★ 只活在**本轮流式过程**里，不落库、也不从历史接口回读：它解释的是"这一轮"，
   *   刷新之后那句话已经没有意义（引用区读的是 `reference_snapshot`）。
   *
   * ★ 两种形态都要显示：零命中时是"为什么没有引用"，有引用时是"因为太长省略了几条"。
   */
  refsNotice?: string | null

  /**
   * 检索分段耗时（`null` = 这一轮没测）。
   *
   * ★ 与 `refsNotice` 同生命周期：只活在流式过程里，刷新后不回来。引用区读的是
   *   `reference_snapshot`，它不含分段读数（那是另一列 `retrieval_stages`，
   *   历史接口暂时不回传）——这条"没做"写在这里，而不是留给读者从缺口里猜。
   */
  refsStages?: RetrievalStage[] | null

  /**
   * 工具调用的过程态（`0.10.x` · S4）。
   *
   * ★ 只活在本次流式的内存里：`tool_call/tool_result` 两条事件不落库，
   *   刷新之后这里必然是空的 —— 别把它当成"历史里也能看到"。
   */
  toolProgress?: ToolStep[]

  /**
   * 智能体任务的进度（`0.11.0` · A5）。
   *
   * ★ 与 `toolProgress` 同生命周期：只活在本次流式里；历史回读没有它（`task` 事件不落库，
   *   落库的是 `tk_task` 那一行，运行时页能查到）。
   */
  task?: TaskProgress
}

/** 一次工具调用的展示态：`CALLING` 是"已经请求、结果还没回" */
export interface ToolStep {
  callId: string
  toolName: string
  status: 'CALLING' | 'SUCCEEDED' | 'FAILED' | 'DENIED' | 'TIMEOUT' | 'CANCELLED'
  /** 参数原文（可能被后端截断） */
  args: string
  /** 结果摘要（成功时是内容前若干字；失败时是原因） */
  summary: string
  durationMs?: number
}

/** 契约 SourceRef 已带 segmentId/documentId/kbId —— 这里保留别名，兼容既有引用 */
export type SourceRefEx = SourceRef

/** 附件上传态。发送时只带上「已就绪」的真实 id，失败的必须能看见原因并移除 */
export type AttachmentStatus = 'uploading' | 'ready' | 'failed'

export interface AttachmentDraft {
  /** 上传前是本地临时 id，上传成功后换成服务端真实 id */
  id: string
  name: string
  size: number
  mime?: string
  status: AttachmentStatus
  /** 上传失败的可读原因 */
  error?: string
}

export function formatBytes(size: number): string {
  if (size < 1024) return `${size} B`
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
  return `${(size / 1024 / 1024).toFixed(1)} MB`
}

/** 已生成但正文为空：要给提示，不能留白还照出操作条 */
export function isEmptyAnswer(msg: ChatMessage): boolean {
  return msg.role === 'ASSISTANT' && msg.status === 'GENERATED' && !msg.content.trim()
}

export function readAppBrief(raw: unknown): AppBrief | null {
  if (!raw || typeof raw !== 'object') return null
  const a = raw as Partial<AppBrief>
  if (!a.id || !a.name) return null
  return {
    id: a.id,
    name: a.name,
    icon: a.icon || a.name.slice(0, 1),
    description: a.description || '',
    type: a.type || '知识应用',
    modelName: a.modelName || '',
    modelId: a.modelId || '',
    prologue: a.prologue || '',
    quickQuestions: a.quickQuestions || [],
    kbNames: a.kbNames || [],
    multiTurn: a.multiTurn ?? true,
    thinkingEnabled: a.thinkingEnabled ?? false,
    hasKnowledge: a.hasKnowledge ?? (a.kbNames?.length ? true : false)
  }
}

export function toRefEx(ref: SourceRef): SourceRefEx {
  return { ...ref }
}

export function errText(error: unknown, fallback: string): { reason: string; hint?: string } {
  if (error instanceof ApiError) return { reason: error.message, hint: error.hint }
  if (error instanceof Error) return { reason: error.message || fallback }
  return { reason: fallback }
}

export function groupLabel(updatedAt: string): string {
  const t = new Date(updatedAt).getTime()
  const dayMs = 24 * 3600_000
  const startToday = new Date()
  startToday.setHours(0, 0, 0, 0)
  if (t >= startToday.getTime()) return '今天'
  if (t >= startToday.getTime() - dayMs) return '昨天'
  return '更早'
}

/**
 * 必须是 reactive：往响应式数组里 push 一个原始对象、再在外部改它的属性，
 * 不会触发重渲染（onDelta/onRefs/onStatus 全都反映不到界面上）。
 */
function toReactiveMessage(raw: ChatMessage): ChatMessage {
  // ★★ 为什么这里要兜底（实测症状）：
  //
  //   某个会话的**用户消息**里 `refs` 是 `null`（后端有意为之，见下），
  //   而 `MessageList` 的模板读的是 `msg.refs.length` ⇒ 抛
  //   `Cannot read properties of null (reading 'length')`；
  //   那个异常发生在 `.center` 的渲染过程中 ⇒ **整块消息列表都不渲染**，
  //   页面上只剩 Composer，看起来就是「输入框跑到上方、没有内容区」。
  //
  //   ★★ 但 `refs` 的 `null` 是**有语义的**，不许在这里抹平：
  //     `ChatMessageView` 的 javadoc：「`null` = 这一批引用从来没到过，`[]` = 明确的零命中 ——
  //     两者不许糊成一个」。所以 `refs` 原样保留，**由模板用 `?.` 防御**。
  //
  //   ★ 其余三个字段没有这种区分（`content` 恒是串、`suggestions` 后端恒 `[]`、
  //     `attachments` 没有就是没有）⇒ 在这里一次兜掉，免得每个模板各写一遍 `?? []`。
  return reactive({
    ...raw,
    content: raw.content ?? '',
    suggestions: raw.suggestions ?? [],
    attachments: raw.attachments ?? []
  }) as ChatMessage
}

/* ── 会话列表 ── */

const HISTORY_PAGE_SIZE = 50

export function useHistoryPanel() {
  const list: Ref<ConversationEx[]> = ref([])
  const loading = ref(false)
  const loadingMore = ref(false)
  const loadError = ref<{ reason: string; hint?: string } | null>(null)
  /** 还有更早的会话没拉完 */
  const hasMore = ref(false)
  /** 当前搜索词；空串 = 不筛 */
  const keyword = ref('')
  let page = 1

  const groups = computed(() => {
    const map = new Map<string, ConversationEx[]>()
    for (const c of list.value) {
      const key = groupLabel(c.updatedAt)
      const arr = map.get(key) ?? []
      arr.push(c)
      map.set(key, arr)
    }
    return [...map.entries()]
  })

  const fetchPage = async (
    appId: string | undefined,
    p: number,
    genericOnly?: boolean
  ) => {
    const result = await conversationsApi.listConversations({
      appId,
      genericOnly,
      keyword: keyword.value.trim() || undefined,
      page: p,
      size: HISTORY_PAGE_SIZE
    })
    return result
  }

  const mapConvs = (raw: Conversation[]): ConversationEx[] =>
    raw.map((c) => {
      const ex = c as ConversationEx
      if (!ex.app && ex.appId) ex.app = readAppBrief((c as ConversationEx).app) ?? undefined
      return ex
    })

  const load = async (appId?: string, genericOnly?: boolean) => {
    loading.value = true
    loadError.value = null
    page = 1
    try {
      const result = await fetchPage(appId, 1, genericOnly)
      list.value = mapConvs(result.list)
      hasMore.value = result.total > list.value.length
    } catch (error) {
      loadError.value = errText(error, '加载历史会话失败')
    } finally {
      loading.value = false
    }
  }

  /** 加载更早的一页并接在后面（历史列表按更新时间倒序，后面的更早） */
  const loadMore = async (appId?: string, genericOnly?: boolean) => {
    if (loadingMore.value || !hasMore.value) return
    loadingMore.value = true
    try {
      page += 1
      const result = await fetchPage(appId, page, genericOnly)
      const seen = new Set(list.value.map((c) => c.id))
      list.value = [...list.value, ...mapConvs(result.list).filter((c) => !seen.has(c.id))]
      hasMore.value = result.total > list.value.length
    } catch (error) {
      // 加载更多失败不该把已有列表清掉 —— 只报错并把页码退回去
      page -= 1
      loadError.value = errText(error, '加载更多历史会话失败')
    } finally {
      loadingMore.value = false
    }
  }

  /** 按关键词搜索（空串 = 恢复全量）。搜索结果从第一页重来 */
  const search = async (appId: string | undefined, kw: string) => {
    keyword.value = kw
    await load(appId)
  }

  const remove = async (id: string) => {
    await conversationsApi.deleteConversation(id)
    list.value = list.value.filter((c) => c.id !== id)
  }

  const rename = async (id: string, title: string) => {
    const updated = (await conversationsApi.renameConversation(id, title)) as ConversationEx
    const idx = list.value.findIndex((c) => c.id === id)
    if (idx >= 0) list.value[idx] = { ...list.value[idx], ...updated }
  }

  const prepend = (conv: ConversationEx) => {
    list.value = [conv, ...list.value.filter((c) => c.id !== conv.id)]
  }

  const touch = (conv: ConversationEx) => {
    const idx = list.value.findIndex((c) => c.id === conv.id)
    const next = { ...conv, updatedAt: new Date().toISOString() }
    if (idx >= 0) {
      list.value.splice(idx, 1)
      list.value.unshift(next)
    } else {
      list.value.unshift(next)
    }
  }

  return {
    list,
    groups,
    loading,
    loadingMore,
    loadError,
    hasMore,
    keyword,
    load,
    loadMore,
    search,
    remove,
    rename,
    prepend,
    touch
  }
}

/* ── 问答会话（流式） ── */

/**
 * 停止请求的等待上限（毫秒）。
 *
 * ★ 为什么这里**必须等**：服务端能不能分出"用户停止"（`ABORT ⇒ STOPPED`）与"连接断了"
 *   （`DISCONNECT ⇒ FAILED`），取决于显式停止请求**先到**服务端。先 `abort()` 再发请求的话，
 *   服务端那边连接已经没了 ⇒ 终态落到 `FAILED`，`#119` 的病就还在（只是换了个位置）。
 * ★ 为什么这里**必须有上限**：停止请求卡住（网络抖动 / 网关吞请求）时不许把用户留在"生成中" ——
 *   超时即按"已经发过请求"处置，照常 `abort()`。**失败不能把用户卡住**。
 */
const STOP_REQUEST_TIMEOUT_MS = 3000

export interface ChatSessionOptions {
  /** 应用 id；不传为通用问答 */
  appId?: string
  credentialToken?: string
  thinking?: Ref<boolean>
  /**
   * 本会话的列表重排（LLM listwise）开关（请求级）。
   *
   * 三态：`null` = 跟随应用 / 全局（默认）· `true` = 本次强制开 · `false` = 本次强制关。
   * ★ `false` 与 `null` 语义不同，不能合并 —— 合并之后"跟随"就没法表达了。
   */
  rerankListwise?: Ref<boolean | null>
  onConversationCreated?: (conv: ConversationEx) => void
  onNeedConversation?: () => Promise<string | null>
}

/**
 * 把「面向用户的失败原因」兜成人话（`#164`）。
 *
 * ★ 判据：界面上的失败文案**不许出现**内部 JS 错误标记 —— 那是实现细节，不是原因。
 * ★ 原话不丢：打到 `console.error`，排查时仍能看到真东西。
 *
 * @param reason 上游/框架给的原始原因（可能是任意文本，包括异常消息）
 * @returns 可以给用户看的那一句
 */
function guardUserFacingReason(reason: string): string {
  const JS_ERROR_MARKERS = [
    'is not a function',
    'TypeError',
    'Cannot read',
    'undefined is not',
    '[object Object]',
    'Uncaught'
  ]
  const leaked = JS_ERROR_MARKERS.some((marker) => reason.includes(marker))
  if (!leaked) return reason
  console.error('[chat] 失败原因里出现了内部错误文本，已换成可读提示：', reason)
  return '生成失败，请稍后重试'
}

export function useChatSession(options: ChatSessionOptions = {}) {
  const messages: Ref<ChatMessageEx[]> = ref([])
  const loadingHistory = ref(false)
  const loadingEarlier = ref(false)
  const loadError = ref<{ reason: string; hint?: string } | null>(null)
  const generating = ref(false)
  /** 生成失败时的可读原因与下一步 —— 绝不静默失败 */
  const streamError = ref<{ reason: string; hint?: string } | null>(null)
  /** 模型中途提出的问题（收到即弹卡片；回答后这条流继续） */
  const pendingQuestion = ref<StreamQuestion | null>(null)
  /** 还有更早的消息没拉完（长会话截断的出口） */
  const hasEarlier = ref(false)

  let handle: StreamHandle | null = null
  /** 当前会话 id；加载更早时要用 */
  let activeConvId = ''
  /** 已拉到的最早一页（page 从后往前走，-1 是最后一页） */
  let earliestPage = 1
  const MSG_PAGE_SIZE = 50

  const lastAssistant = computed(() => {
    for (let i = messages.value.length - 1; i >= 0; i -= 1) {
      if (messages.value[i].role === 'ASSISTANT') return messages.value[i]
    }
    return null
  })

  /**
   * 统一从响应式数组取代理对象再改属性 —— 否则赞踩/流式回调不会触发视图。
   * 返回的可能是本地扩展消息（带 attachments），调用方按 ChatMessageEx 读写。
   */
  const resolveMsg = (msg: ChatMessage): ChatMessageEx => {
    const found = messages.value.find((m) => m.id === msg.id)
    return (found as ChatMessageEx | undefined) ?? (msg as ChatMessageEx)
  }

  /**
   * 打开会话：默认先拿**最近**一页（page=-1），再由「加载更早」往前翻。
   * 固定 size:100 且只取 page:1 会把 >100 条后的消息永久截断 —— 这里按页可回溯。
   *
   * `around`：深链到某条消息时，以它为中心取窗口（与 page 互斥，见 MessageQuery）。
   */
  const loadHistory = async (conversationId: string, opts: { around?: string } = {}) => {
    loadingHistory.value = true
    loadError.value = null
    messages.value = []
    activeConvId = conversationId
    hasEarlier.value = false
    earliestPage = 1
    try {
      if (options.credentialToken) {
        const list = await conversationsApi.listPublicMessages(options.credentialToken)
        messages.value = list.map((m) => toReactiveMessage(m) as ChatMessageEx)
        return
      }
      if (opts.around) {
        // 深链：围绕目标消息取窗口，目标必须落在结果里（mock 找不到会 404）
        const result = await conversationsApi.listMessages(conversationId, {
          around: opts.around,
          size: MSG_PAGE_SIZE
        })
        messages.value = result.list.map((m) => toReactiveMessage(m) as ChatMessageEx)
        // 窗口前还有更早的一页才算可回溯；around 不改 earliestPage 语义，按 total 估
        earliestPage = Math.max(1, Math.ceil(result.total / MSG_PAGE_SIZE))
        hasEarlier.value = earliestPage > 1
        return
      }
      // page=-1 = 最后一页（mock 按此语义实现；真实后端可按 around/offset 等价实现）
      const result = await conversationsApi.listMessages(conversationId, {
        page: -1,
        size: MSG_PAGE_SIZE
      })
      messages.value = result.list.map((m) => toReactiveMessage(m) as ChatMessageEx)
      earliestPage = Math.max(1, Math.ceil(result.total / MSG_PAGE_SIZE))
      hasEarlier.value = earliestPage > 1
    } catch (error) {
      loadError.value = errText(error, '加载消息失败')
    } finally {
      loadingHistory.value = false
    }
  }

  /** 加载更早一页，接在消息列表前面（长会话「加载更多」） */
  const loadEarlier = async () => {
    if (loadingEarlier.value || !hasEarlier.value || !activeConvId) return
    loadingEarlier.value = true
    try {
      earliestPage -= 1
      const result = await conversationsApi.listMessages(activeConvId, {
        page: earliestPage,
        size: MSG_PAGE_SIZE
      })
      const seen = new Set(messages.value.map((m) => m.id))
      const older = result.list
        .filter((m) => !seen.has(m.id))
        .map((m) => toReactiveMessage(m) as ChatMessageEx)
      messages.value = [...older, ...messages.value]
      hasEarlier.value = earliestPage > 1
    } catch (error) {
      earliestPage += 1
      loadError.value = errText(error, '加载更早消息失败')
    } finally {
      loadingEarlier.value = false
    }
  }

  /**
   * 发一次**显式停止请求**（契约 `stopMessage`）；无论成败都 resolve —— 调用方在它之后一定要 `abort`。
   *
   * <h3>★★ 为什么不能只 abort（`#119` 的病因）</h3>
   *
   * 契约把"用户停止"（`ABORT ⇒ done(STOPPED)`，不发 `error`，保留已生成内容）与"连接断开"
   * （`DISCONNECT ⇒ error + done(FAILED)`）定成**两条路径、两个终态**，而 `abort()` 掐的是 fetch ——
   * 服务端只看到"连接没了"，分不出这两件事。停下的**用户意图**只能由这一次请求表达。
   *
   * <h3>★ 三种发不出去 / 发不成的情形，各自怎么处置（都写下来，不静默）</h3>
   *
   * <ol>
   *   <li><strong>还没收到 `meta`</strong> ⇒ 拿不到 `messageId` ⇒ 发不出（契约里写明的降级：
   *       直接 `abort()`，服务端按 `DISCONNECT` 收）。见 `api/conversations.ts` 的 `stopMessage` 注释；
   *   <li><strong>公开面（免登录）</strong> ⇒ 走**另一条**操作 `stopPublicMessage(token, messageId)`
   *       （`#143` 前半，2026-10-16）：公开面只发消息 id，会话由服务端从消息行反解
   *       —— 公开页的 `conversationId` 是合成串 `public:<token>`，用它打登录面那条 UUID 路径必 400；
   *   <li><strong>请求失败 / 超时</strong> ⇒ 吞掉异常：终态由 `abort()` 那条路径收口。
   *       失败原因不往界面上抛 —— 用户按的是"停止"，给他看一条报错是错的。
   * </ol>
   */
  const requestServerStop = async (conversationId: string, messageId: string): Promise<void> => {
    if (!messageId) return
    // ★ 公开面：令牌在 options 里（`sse.ts` 把它当 X-Access-Credential 头发出去），而停止走公开面那条端点 ——
    //   它**不需要** conversationId（那正是这条端点存在的理由：公开页拿不出一个真的 UUID）。
    const stopRequest = options.credentialToken
      ? conversationsApi.stopPublicMessage(options.credentialToken, messageId)
      : !conversationId
        ? null
        : conversationsApi.stopMessage(conversationId, messageId)
    if (!stopRequest) return
    try {
      await Promise.race([
        stopRequest,
        new Promise<void>((resolve) => setTimeout(resolve, STOP_REQUEST_TIMEOUT_MS))
      ])
    } catch {
      // 停止请求失败不改变收尾方式：下面那次 abort 才是"一定会发生"的那件事
    }
  }

  /**
   * 主动停止。
   *
   * <h3>★★ 顺序写死：先发停止请求，**再** abort（两件都要做）</h3>
   *
   * <ul>
   *   <li><strong>只 abort 不发请求</strong> ⇒ 服务端分不出"用户停止"与"连接断了"
   *       （`DISCONNECT ⇒ FAILED`），用户点了停止却看到"出故障了"——`#119`；
   *   <li><strong>只发请求不 abort</strong> ⇒ 流一直挂着、界面停在"生成中"
   *       （`sse.ts` 的"恰好一次 onDone"里那条 abort 分支也就永远走不到）；
   *   <li>所以：请求的成败<strong>只影响服务端能不能判成 `ABORT`</strong>，不影响"这一轮一定收尾"。
   * </ul>
   *
   * <p>★ 立即收口呈现（转圈停掉、状态改掉）仍然放在**发请求之前**：
   * 界面反馈不该等一次网络往返；`onDone` 再以终态覆盖一遍 —— 两处一致。
   */
  const stop = () => {
    if (!handle) return
    const target = handle
    // ★ 停止请求要用「停哪一条」：messageId 由 meta 帧给出（没收到就是空串 ⇒ 降级为直接 abort）
    const messageId = target.messageId
    const pending = messages.value.find(
      (m) => m.role === 'ASSISTANT' && m.status === 'GENERATING'
    )
    const conversationId = pending?.conversationId ?? activeConvId

    handle = null
    generating.value = false
    for (const m of messages.value) {
      if (m.status === 'GENERATING') {
        m.status = 'STOPPED'
        // ★ 任务卡立刻改成「已暂停」（0.11.0 · A6）：服务端收到停止会把任务落成 PAUSED，
        //   但那时连接已断、它不会再发一帧，所以由前端补这一下；刷新后以服务端状态为准。
        const task = (m as ChatMessageEx).task
        if (task && task.status === 'RUNNING') task.status = 'PAUSED'
      }
    }

    // ★★ 唯一的一处顺序（本文件里"停止"只有这一个出口）：请求 → 无论成败 → abort
    void requestServerStop(conversationId, messageId).finally(() => target.abort())
  }

  interface StartStreamInput {
    conversationId: string
    question: string
    assistant: ChatMessage
    attachmentIds?: string[]
    /** 重新生成：覆盖原答案；「继续生成」不传，保留已生成内容并追加 */
    overwrite?: boolean
    /** 生成模式：显式告诉后端这是新一轮 / 覆盖重生成 / 续写 */
    mode?: ChatMode
    /**
     * 续跑哪个智能体任务（`0.11.0` · A6）：不传 = 普通一轮。
     * ★ 它只改"怎么跑"，不改"问什么"——`question` 仍要带（用户点继续时通常就是一句「继续」）。
     */
    resumeTaskId?: string
    /**
     * 本轮显式挂载的产物（0.14.0 · B2）。
     * ★ undefined = 旧行为（服务端自动带上一轮产物名）；空数组 = 明确不带。
     */
    mountedArtifactIds?: string[]
  }

  const startStream = (input: StartStreamInput) => {
    const { conversationId, question, attachmentIds, overwrite, mode, resumeTaskId, mountedArtifactIds } = input
    // 始终写响应式代理：外部传入的可能是原始对象
    const assistant = resolveMsg(input.assistant)
    generating.value = true
    streamError.value = null

    if (overwrite) {
      assistant.content = ''
      assistant.refs = []
      assistant.suggestions = []
      assistant.feedback = null
      assistant.failReason = null
      assistant.failHint = null
    }
    assistant.status = 'GENERATING'
    // ★ 新一轮从零开始：上一轮的工具过程态不能跟着走（它是"这一轮发生过什么"）
    assistant.toolProgress = []

    pendingQuestion.value = null
    handle = streamApi.chatStream({
      appId: options.appId,
      conversationId: options.credentialToken ? undefined : conversationId,
      question,
      attachmentIds,
      thinking: options.thinking?.value ?? false,
      credentialToken: options.credentialToken,
      // 重生成/继续生成把目标消息 id 一并带上：服务端据此覆盖/续写，而不是新增一轮
      mode,
      targetMessageId: mode && mode !== 'NEW' ? assistant.id : undefined,
      // ★ 0.11.0 · A6：续跑 —— 服务端据此读回暂停任务的计划与步数，不重新规划
      resumeTaskId,
      // ★ 0.14.0 · B2：显式挂载产物（undefined = 旧行为）
      mountedArtifactIds,
      // ★ 请求级重排开关：只有它被显式设过值才发（`undefined` 就不带 ⇒ 服务端按"跟随"处理）
      rerankListwise: options.rerankListwise?.value ?? undefined,

      onMeta: (meta) => {
        assistant.id = meta.messageId || assistant.id
      },
      onRefs: (refs, notice, stages) => {
        // ★★ `#164`：服务端在失败/异常路径上可能发 `refs: null` 或干脆不带这个字段
        //   ⇒ 裸调 `refs.map(...)` 会抛 `refs.map is not a function`，而那个异常随后被当成
        //   **"失败原因"** 显示给用户（实测界面逐字：`生成失败：refs.map is not a function`）。
        //   ★ 面向用户的原因只能来自后端的 `failReason` / `failHint`（它们是可读的中文），
        //     前端**不许**把自己的类型错误拼进去。
        assistant.refs = Array.isArray(refs) ? refs.map(toRefEx) : []
        // ★ 后端这句话现在有两种用法：零命中时说"为什么没有引用"，有引用时也可能说
        //   "因为太长省略了几条"（上下文预算闸门）。两种都必须显示 —— 静默少给几条引用，
        //   用户只会以为"没检到"，而这两种情况的处置完全不同。
        assistant.refsNotice = notice ?? null
        // ★ 分段耗时与引用同一帧；`null` 与 `[]` 是两件事（没测 vs 测了没阶段）。
        assistant.refsStages = Array.isArray(stages) ? stages : null
      },
      onDelta: (chunk) => {
        assistant.content += chunk
      },
      onArtifact: (artifact) => {
        if (artifact.type === 'suggestions') {
          assistant.suggestions = artifact.items
        }
      },
      // ★ 工具过程态（0.10.x · S4）：一次调用一行，结果回来时原地更新那一行。
      //   同名的两次调用是两条（callId 不同）—— 模型重试不该被合并掉。
      onToolCall: (call) => {
        assistant.toolProgress = [
          ...(assistant.toolProgress ?? []),
          {
            callId: call.callId,
            toolName: call.toolName,
            status: 'CALLING',
            args: call.args,
            summary: ''
          }
        ]
      },
      onToolResult: (result) => {
        const step = (assistant.toolProgress ?? []).find((s) => s.callId === result.callId)
        if (!step) return
        step.status = result.status as ToolStep['status']
        step.summary = (result.content || '').slice(0, 120)
        step.durationMs = result.durationMs
      },
      // ★ 任务进度（0.11.0 · A5）：同一个 taskId 多条，按最新一条覆盖 —— 进度天然是多次上报的。
      onTask: (task) => {
        assistant.task = { ...task }
      },
      onQuestion: (question) => {
        pendingQuestion.value = question
      },
      onError: (reason, hint) => {
        // 失败必须说话：原因 + 下一步。
        // ★★ `#164`：**兜底一道** —— 面向用户的原因只许是可读中文。
        //   任何看起来像 JS 报错的文本一律换成人话，原话打到 console 供排查。
        //   ★ 为什么需要兜底：`refs.map` 那处已加类型守卫，但"异常被当成原因"这个**通道**
        //     只要还在，下一个类型错误就会以同样的形状出现在用户面前。
        const readable = guardUserFacingReason(reason)
        streamError.value = { reason: readable, hint }
        assistant.status = 'FAILED'
        assistant.failReason = readable
        assistant.failHint = hint ?? null
      },
      onDone: (result) => {
        assistant.status = result.status as MessageStatus
        assistant.tokens = result.tokens.total
        assistant.durationMs = result.durationMs
        generating.value = false
        handle = null
        if (result.status === 'FAILED') {
          if (!assistant.failReason) {
            assistant.failReason = '生成失败'
            assistant.failHint = '请稍后重试；若持续失败请联系管理员'
          }
          streamError.value = {
            reason: assistant.failReason,
            hint: assistant.failHint ?? undefined
          }
          return
        }
        // 空回答：done=已生成但正文为空 —— 给可读提示，不留白、不照出操作条
        if (result.status === 'GENERATED' && !assistant.content.trim()) {
          assistant.failReason = '本次没有返回内容'
          assistant.failHint = '可以点「重新生成」再试一次，或换个问法'
          return
        }
        // ★ 推荐追问（「猜你想问」）：**回答完成之后**再拉一次。
        //
        //   为什么不塞进这一轮的 SSE：契约里 artifact 要落在 done 之前 ⇒ 那会拖慢"完成"本身
        //   （1.5B 生成 3 个短问题要 10~20 秒）。用户已经在读答案了，这一步慢一点无所谓。
        //   ★ 失败静默：追问生成不出来，界面上只是不显示 chips —— 不该在这里弹一个错误。
        void loadSuggestions(assistant)
      }
    })
  }

  /**
   * 拉这条回答的推荐追问（「猜你想问」）。
   *
   * <p>★ 失败的处置是**静默**：追问生成不出来，界面上只是不显示那排 chips。
   * 用户刚拿到一条正常回答，不该因为"锦上添花的东西没生成出来"看到一个错误。
   *
   * <p>★ 只在 {@code GENERATED} 时拉：失败/停止的回答上没有"可以继续问什么"这回事。
   *
   * @param assistant 刚完成的那条助手消息（就地填 `suggestions`）
   */
  const loadSuggestions = async (assistant: ChatMessageEx) => {
    if (assistant.status !== 'GENERATED' || !assistant.id) {
      return
    }
    try {
      const items = await conversationsApi.suggestForMessage(assistant.id)
      if (Array.isArray(items) && items.length) {
        assistant.suggestions = items
      }
    } catch {
      // ★ 静默（理由见上）
    }
  }

  /** 发送一条问题。conversationId 为空时由调用方先建会话 */
  const send = async (params: {
    conversationId: string
    question: string
    attachments?: AttachmentDraft[]
    /** 续跑哪个智能体任务（0.11.0 · A6）：不传 = 普通一轮 */
    resumeTaskId?: string
    /** 本轮显式挂载的产物（0.14.0 · B2）：不传 = 旧行为 */
    mountedArtifactIds?: string[]
  }) => {
    const { conversationId, question, attachments = [], resumeTaskId, mountedArtifactIds } = params
    const text = question.trim()
    if (!text || generating.value) return

    // 只带上传就绪的真实 id；失败/上传中的不允许混进请求
    const ready = attachments.filter((a) => a.status === 'ready' && a.id)
    const userMsg = toReactiveMessage({
      id: `u_${Date.now().toString(36)}`,
      conversationId,
      role: 'USER',
      kind: 'ANSWER',
      content: text,
      status: 'GENERATED',
      refs: [],
      suggestions: [],
      feedback: null,
      tokens: 0,
      durationMs: 0,
      failReason: null,
      failHint: null,
      createdAt: new Date().toISOString(),
      attachments: ready.map(
        (a): ChatAttachment => ({
          id: a.id,
          name: a.name,
          size: a.size,
          mime: a.mime
        })
      )
    } as ChatMessageEx)
    const assistantMsg = toReactiveMessage({
      id: `a_${Date.now().toString(36)}`,
      conversationId,
      role: 'ASSISTANT',
      kind: 'ANSWER',
      content: '',
      status: 'GENERATING',
      refs: [],
      suggestions: [],
      feedback: null,
      tokens: 0,
      durationMs: 0,
      failReason: null,
      failHint: null,
      createdAt: new Date().toISOString()
    })
    messages.value.push(userMsg, assistantMsg)

    startStream({
      conversationId,
      question: text,
      assistant: assistantMsg,
      attachmentIds: ready.map((a) => a.id),
      resumeTaskId,
      mountedArtifactIds
    })
  }

  /** 重新生成：用同一个问题覆盖原答案（带 messageId，服务端就地替换，不新增消息对） */
  const regenerate = (input: ChatMessage) => {
    if (generating.value) return
    const assistant = resolveMsg(input)
    const idx = messages.value.findIndex((m) => m.id === assistant.id)
    if (idx < 0) return
    let userMsg: ChatMessageEx | null = null
    for (let i = idx - 1; i >= 0; i -= 1) {
      if (messages.value[i].role === 'USER') {
        userMsg = messages.value[i]!
        break
      }
    }
    if (!userMsg) return

    startStream({
      conversationId: assistant.conversationId,
      question: userMsg.content,
      assistant,
      attachmentIds: (userMsg.attachments ?? []).map((a) => a.id),
      overwrite: true,
      mode: 'REGENERATE'
    })
  }

  /**
   * 从暂停处续跑（`0.11.0` · A6）：用户点任务卡片上的「继续」。
   *
   * ★ 它发一条新消息（「继续」）而不是原地接着写：续跑是**新一轮**问答 —— 落库会多一条助手消息，
   *   任务表的 `resume_count` 加一。原地接着写是「续写（CONTINUE）」，那个针对的是同一条回答被中断，
   *   两件事在任务表上留下的东西完全不同（前者有 plan 复用与步数累加，后者没有）。
   */
  const resumeTask = async (input: ChatMessage) => {
    const task = (input as ChatMessageEx).task
    if (!task || generating.value) return
    await send({
      conversationId: input.conversationId,
      question: '继续',
      resumeTaskId: task.taskId
    })
  }

  /**
   * 停止后的「继续」：保留已生成内容，在其后追加。
   * 带 `mode:'continue'` + 目标 messageId —— **不伪造问句**，否则历史里会多出一条重复问题。
   */
  const continueGenerate = (input: ChatMessage) => {
    if (generating.value) return
    const assistant = resolveMsg(input)
    const idx = messages.value.findIndex((m) => m.id === assistant.id)
    let userMsg: ChatMessageEx | null = null
    for (let i = idx - 1; i >= 0; i -= 1) {
      if (messages.value[i].role === 'USER') {
        userMsg = messages.value[i]!
        break
      }
    }
    if (!userMsg) return

    startStream({
      conversationId: assistant.conversationId,
      // 原问题原样发 —— 伪造后缀会让服务端把「继续」当成新一轮，历史里多一条重复问句
      question: userMsg.content,
      assistant,
      attachmentIds: (userMsg.attachments ?? []).map((a) => a.id),
      mode: 'CONTINUE'
    })
  }

  /** 赞踩互斥且可撤销 */
  const toggleFeedback = async (input: ChatMessage, type: 'UP' | 'DOWN') => {
    const msg = resolveMsg(input)
    const next = msg.feedback === type ? null : type
    const updated = await conversationsApi.submitMessageFeedback(msg.id, next)
    msg.feedback = updated.feedback
  }

  /** 回答当前问题；成功后收掉卡片，同一条 SSE 会继续出 delta。 */
  async function answerPendingQuestion(answers: Record<string, string>): Promise<void> {
    const current = pendingQuestion.value
    if (!current) return
    await conversationsApi.answerQuestion(current.conversationId, current.questionId, answers)
    pendingQuestion.value = null
  }

  return {
    messages,
    loadingHistory,
    loadingEarlier,
    loadError,
    generating,
    streamError,
    pendingQuestion,
    answerPendingQuestion,
    hasEarlier,
    lastAssistant,
    loadHistory,
    loadEarlier,
    send,
    stop,
    regenerate,
    resumeTask,
    continueGenerate,
    toggleFeedback
  }
}
