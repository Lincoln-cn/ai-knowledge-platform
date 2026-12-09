import { request } from '@/lib/http'
import type { RetrievalParams } from './retrieval'
import type { ToolBundle } from './tools'
import type { ClassificationLevel, Grant, PageQuery, PageResult, ResourceVisibility } from './types'
import type { WorkflowGraph } from './workflow'

/* ────────────────────────── 契约类型 ────────────────────────── */

/**
 * 应用类型。**创建时选定，之后不可更改**（SRS 02 / FR-04）。
 *
 * 「简单」只需要提示词约束 + 知识库 + 检索参数，配置面在本文件；
 * 「编排」是画布式流程，配置面在 `api/workflow.ts`（流程定义格式在那里冻结）。
 * 两者共用 Assistant 的元信息（名称、图标、发布态、凭证），差异只在配置体。
 */
export type AssistantType = 'SIMPLE' | 'AGENT' | 'WORKFLOW'

export interface Assistant {
  id: string
  name: string
  icon: string
  description: string
  type: AssistantType
  /** 内置应用不可编辑对话设定，仅供问答 */
  builtin: boolean
  published: boolean
  /**
   * 对话模型。
   *
   * **编排应用没有这个字段** —— 它的模型在各 AI 节点里，可以一个流程用多个模型，
   * 应用壳上放一个"默认模型"会让人以为整条流程就用那一个（列表卡片上就是这个误导）。
   * 简单应用必填。
   */
  modelId?: string
  modelName?: string
  /** 编排应用的流程摘要；简单应用没有这个字段 */
  workflow?: WorkflowBrief
  kbIds: string[]
  /** 角色设定 */
  rolePrompt: string
  /** 使用的提示词模板 id 列表 */
  promptIds: string[]
  /**
   * AGENT 任务预算（0.14.0 A3）。null = 跟随部署默认。
   * 只有 AGENT 会有非空值；SIMPLE / WORKFLOW 一律 null。
   */
  agentMaxSteps?: number | null
  agentMaxToolRounds?: number | null
  agentMaxCallsPerRound?: number | null
  agentMaxTotalSeconds?: number | null
  retrieval: RetrievalParams
  /** 是否开启多轮上下文 */
  multiTurn: boolean
  thinkingEnabled: boolean
  /** 开场白 */
  prologue: string
  /** 推荐问题 */
  quickQuestions: string[]
  callCount: number
  tokenCount: number
  satisfaction: number | null
  /** 归属与可见性（07 §3.1）。由后端写入，创建时 ownerId = 当前用户 / private */
  ownerId?: string
  /**
   * 归属人显示名。广场卡片要回答「这应用是谁给的」—— 只有 `ownerId` 这个 id
   * 显示不出来（#8），所以列表/详情响应补这一个可选字段。
   */
  ownerName?: string
  visibility?: ResourceVisibility
  grants?: Grant[]
  /** 分类/标签（市场筛选用）。可选 —— 老数据可以没有 */
  tags?: string[]
  /** 创建时间（市场「最新」排序用）。可选 */
  createdAt?: string
  /** 当前用户是否已收藏。收藏按用户存，故在响应装饰里下发 */
  favorited?: boolean
  /**
   * 定时触发的 cron（`#295`，5 段：分 时 日 月 周）。`null` / 缺省 = 不自动触发。
   *
   * ★ 判断"触发器开着没有"只认这一格：它是**配置的输入**，而 `triggerNextAt` 是它的产物 ——
   * 拿产物判断会得到一个奇怪的中间态（"配了 cron 但这辈子不会再触发"时产物是 null）。
   */
  triggerCron?: string | null
  /** 下一次该跑的时刻（由后端算，前端只显示）。`null` = 不会自动跑 */
  triggerNextAt?: string | null
  /** 最近一次真的跑起来的时刻 */
  triggerLastAt?: string | null
  /** 上一轮**跳过了几班**（服务停机跨过的周期数）。界面要能说"这是补跑，中间漏了 N 次" */
  triggerMissed?: number
}

/**
 * 编排应用在**列表层**需要的摘要。
 *
 * 列表做不到"每张卡片再打一次 workflow 接口"（N+1），所以摘要随应用一起下发。
 * 它只够列表显示，**不是**流程真相源 —— 真相源永远是 `api/workflow.ts` 的草稿与版本。
 */
export interface WorkflowBrief {
  /** 画布节点数 */
  nodeCount: number
  /** 线上版本号；从未发布为 null */
  publishedVersion: number | null
}

/**
 * 广场的来源分段（§六）：官方 / 他人分享 / 我的。
 * 判据是 `builtin` + `ownerId`，可客户端分流；作为查询参数时由服务端在分页前过滤。
 */
export type AssistantOrigin = 'OFFICIAL' | 'SHARED' | 'MINE'

export interface AssistantQuery extends PageQuery {
  published?: boolean
  /** 按类型筛选；不传为全部 */
  type?: AssistantType
  /** 只看自己名下的（07 §六 阶段 1）。不传 = 按数据范围给全部可见的 */
  mine?: boolean
  /** 按来源分段筛选；不传为全部 */
  origin?: AssistantOrigin
  /** 排序：人气（调用次数）/ 最新（创建时间）/ 名称。不传 = 服务端默认序（2.4 补录换码） */
  sort?: 'POPULAR' | 'LATEST' | 'NAME'
  /** 只看已收藏 */
  favorite?: boolean
  /** 按标签筛选 */
  tag?: string
}

/**
 * 新建/更新应用。
 *
 * `type` 只在**创建**时需要：创建后不允许更改（改成编排或反之等于换了一个应用，
 * 应新建）。更新时后端应忽略该字段，传了也不生效。
 * 编排应用的对话配置不在本结构里，走 `api/workflow.ts` 的流程定义。
 */
export interface UpsertAssistantBody {
  name: string
  icon: string
  description: string
  type: AssistantType
  /**
   * 对话模型。**编排应用不传** —— 它的模型在各节点里，后端 `requireTypeModelPair`
   * 见到 WORKFLOW + 非 null 的 modelId 会直接拒绝（#281）。
   *
   * 这里从必填改成可选，与 `Assistant.modelId?: string` 对齐：原来写成必填，
   * 调用方为了过类型检查只能硬塞一个字符串，编排应用就必然踩到后端的拒绝规则。
   */
  modelId?: string
  kbIds: string[]
  rolePrompt: string
  promptIds: string[]
  retrieval: RetrievalParams
  multiTurn: boolean
  thinkingEnabled: boolean
  prologue: string
  quickQuestions: string[]
  /**
   * 是否启用应用级任务预算（0.14.0 A3）。
   * false = 三格清空、跟随部署；不传 = 本次不改。
   */
  agentBudgetConfigured?: boolean
  agentMaxSteps?: number | null
  agentMaxToolRounds?: number | null
  agentMaxCallsPerRound?: number | null
  agentMaxTotalSeconds?: number | null
}

/** 发布前校验项。任一项不通过则不允许发布（AS-I2~I5） */
export interface PublishCheckItem {
  key: string
  label: string
  passed: boolean
  /** 不通过时的可读原因与修法 */
  detail: string | null
}

export interface PublishCheckResult {
  passed: boolean
  items: PublishCheckItem[]
}

/** 免登录访问凭证。撤销是终态，不可重新启用 */
export interface AccessCredential {
  id: string
  token: string
  enabled: boolean
  /** 有效期；null 表示长期有效 */
  expiresAt: string | null
  /**
   * ★ **创建时冻结**的密级上限 = 创建者当时的 clearance（`13 §5.2` ①）。
   *
   * 它不是"应用现在有多密"，而是**这条凭证被允许看到的最敏感内容**。两条后果：
   * ① 访客每次访问都用它**重新过滤**（不是复用创建时命中的那些结果 —— `13 §5.2` ②）；
   * ② 应用内容**升密后原链接立即失效**（`13 §5.3`）。
   *
   * ★ **必填**（后端一定返回）：它是"受限查询凭证"这个认知的载体。若把它做成可选，
   * 就等于允许"没有冻结值的链接"存在 —— 而那种链接只能靠"创建时命中过"放行，
   * 正是 `13 §5.2` 的「⚠️ 不得」。★ 也**后加不可追溯**（`13:291`）：已发出的链接
   * 没有这份记录，事后补不回来。
   */
  maxClassification: ClassificationLevel
  accessCount: number
  lastAccessAt: string | null
  revokedAt: string | null
  createdAt: string
}

/** 程序化调用的 API Key，与访问凭证是两套机制（06 FR-06-04） */
export interface ApiKeyItem {
  id: string
  key: string
  enabled: boolean
  createdAt: string
  lastUsedAt: string | null
}

/**
 * 导出包里的配置体。
 *
 * 比 `UpsertAssistantBody` 多一个可选 `workflow`：编排应用的流程定义随包走，
 * 否则导出再导入后画布是空的，得从零重画。简单应用没有这个字段。
 */
export interface AssistantBundleConfig extends UpsertAssistantBody {
  workflow?: WorkflowGraph
}

/** 导出包：配置 + 依赖清单，可选带文档内容 */
export interface AssistantBundle {
  format: string
  exportedAt: string
  includesDocuments: boolean
  config: AssistantBundleConfig
  dependencies: BundleDependency[]
}

/** 依赖种类（2.4 补录）。「WORKFLOW」是编排应用的画布定义；简单应用的清单里没有这一档 */
export type BundleDependencyKind = 'MODEL' | 'KNOWLEDGE_BASE' | 'PROMPT' | 'WORKFLOW'

export interface BundleDependency {
  /** 「WORKFLOW」是编排应用的画布定义；简单应用的清单里没有这一档 */
  kind: BundleDependencyKind
  name: string
  /** 描述，如「本地推理 · 已加载」「128 个文档 · 412 个分段」 */
  detail: string
  /** 在导入方环境是否存在 */
  satisfied: boolean
  /** 缺失时的降级后果，导入方必须看到 */
  degrade: string | null
}

export interface BundleCheckResult {
  format: string
  legacy: boolean
  dependencies: BundleDependency[]
  /** 存在缺失项时为 true；此时必须显式确认「跳过引用导入」才允许导入 */
  hasMissing: boolean
}

/* ────────────────────────── 接口 ────────────────────────── */

export const listAssistants = (query: AssistantQuery = {}) =>
  request<PageResult<Assistant>>({ method: 'GET', url: '/assistants', query })

export const getAssistant = (id: string) =>
  request<Assistant>({ method: 'GET', url: '/assistants/:id', path: { id } })

export const createAssistant = (body: UpsertAssistantBody) =>
  request<Assistant>({ method: 'POST', url: '/assistants', body })

export const updateAssistant = (id: string, body: Partial<UpsertAssistantBody>) =>
  request<Assistant>({ method: 'PUT', url: '/assistants/:id', path: { id }, body })

export const deleteAssistant = (id: string) =>
  request<void>({ method: 'DELETE', url: '/assistants/:id', path: { id } })

/** 发布前校验。前端在点「发布」之前先调，把不通过项列给人看 */
export const checkAssistantBeforePublish = (id: string) =>
  request<PublishCheckResult>({ method: 'GET', url: '/assistants/:id/publish-check', path: { id } })

export const setAssistantPublished = (id: string, published: boolean) =>
  request<Assistant>({
    method: 'PATCH',
    url: '/assistants/:id/published',
    path: { id },
    body: { published }
  })

/* ── 工具绑定（0.10.x · S7） ──
 *
 * 语义（与后端 `as_assistant_tool` 一致）：有行 = 这个应用只允许这几件；没有行 = 不挂工具。
 * 所以保存空数组是合法且明确的 —— 它意味着"这个应用不再给模型任何工具"，不是"回到默认"。
 */

/** 一件平台工具，以及这个应用绑没绑。 */
export interface AssistantToolItem {
  code: string
  name: string
  description: string
  enabled: boolean
  bound: boolean
}

/** 一件由「选用的角色提示词」带入的工具（0.13.2 · A1），只读。 */
export interface AssistantPromptTool {
  code: string
  name: string
  promptId: string
  promptName: string
}

/** 工具视图：平台有哪些 + 这个应用绑了哪些（含工具包与提示词带入）。 */
export interface AssistantToolsView {
  available: AssistantToolItem[]
  /** 应用**直接**绑定的工具名（可勾选、可取消的那一层）。 */
  bound: string[]
  /** 全部工具包（0.13.x 加；老后端没有这个字段时前端按空数组处理）。 */
  bundles?: ToolBundle[]
  /** 这个应用绑定过的包。 */
  boundBundleIds?: string[]
  /** 选用的角色提示词带入的工具；只读，取消要去提示词配置里改。 */
  promptTools?: AssistantPromptTool[]
  /** 运行期真正生效的集合 = `bound` ∪ `promptTools` 的工具名。 */
  effective?: string[]
}

export const getAssistantTools = (id: string) =>
  request<AssistantToolsView>({ method: 'GET', url: '/assistants/:id/tools', path: { id } })

/**
 * 全量替换绑定（空数组 = 一件都不给）。
 *
 * ★ 选了包时后端会把包内工具**展开成单个工具名**再落库（运行时仍按工具名判定），
 *   `boundBundleIds` 只用来在界面上回显"选过哪些包"与提示"该包被 N 个应用引用"。
 */
export const setAssistantTools = (id: string, codes: string[], bundleIds: string[] = []) =>
  request<AssistantToolsView>({
    method: 'PUT',
    url: '/assistants/:id/tools',
    path: { id },
    body: { codes, bundleIds }
  })

/**
 * 设置 / 清除定时触发（`#295`，0.7.3）。
 *
 * ★ **传空串等价于关掉触发器**（后端会把 `next_at` 与 `missed` 一起清空），所以"关闭"不需要另一个端点。
 * ★ 不用 `updateAssistant` 送这一格：那是 `Partial<UpsertAssistantBody>`，而触发时间不属于草稿 ——
 * 它一旦生效就与画布草稿无关（草稿没发布也会按时跑，跑的是**已发布版本**）。
 */
export const setAssistantTrigger = (id: string, cron: string | null) =>
  request<Assistant>({
    method: 'PUT',
    url: '/assistants/:id/trigger',
    path: { id },
    body: { cron }
  })

/**
 * 调试问答不产生正式会话记录，故走独立接口。
 *
 * `context` 非空时只调模型、不检索：把这段文字直接作为参考资料拼进提示词，
 * 用于 D7 的受控 A/B 与“只测模型”排障；响应里的 `refs` 始终为空。
 */
export const debugAssistant = (id: string, question: string, context?: string) =>
  request<{
    answer: string
    refs: unknown[]
    elapsedMs: number
    /** ★ `null` = 上游没有上报用量（不是 0；见 #142） */
    tokens: number | null
  }>({
    method: 'POST',
    url: '/assistants/:id/debug',
    path: { id },
    body: { question, context }
  })

/**
 * 对比调试：同一个问题，跑「已保存的角色设定」与「表单里那版」各一次。
 *
 * ★ 请求体里带的那版**不落库**，它只作为对照项 —— 与「调试时用 A、线上用 B」是两件事（`BR-02-08`）：
 * 这里两份都跑、两份都返回，响应里明确分成 `saved` 与 `draft`。
 */
export const compareAssistant = (
  id: string,
  question: string,
  draftRolePrompt: string | null
) =>
  request<{
    saved: { answer: string; refs: unknown[]; elapsedMs: number; tokens: number | null }
    draft: { answer: string; refs: unknown[]; elapsedMs: number; tokens: number | null } | null
    /** ★ false = 草稿与已保存的逐字相同（或草稿为空），只跑了一次 —— 不是失败 */
    draftRan: boolean
  }>({
    method: 'POST',
    url: '/assistants/:id/debug/compare',
    path: { id },
    body: { question, draftRolePrompt }
  })

/* ── 分享写（07 §3.1 / §8.1；阶段 1 只落了可选响应字段，分享是写） ── */

/**
 * 改可见性：`private` 仅自己 · `shared` 指定主体 · `public` 登录用户里人人可见。
 * ★ `public` 不等于免登录 —— 免登录只有访问凭证那条链路。
 */
export const setAssistantVisibility = (id: string, visibility: ResourceVisibility) =>
  request<Assistant>({
    method: 'PATCH',
    url: '/assistants/:id/visibility',
    path: { id },
    body: { visibility }
  })

/** 覆盖式写入共享授权。主体形状见 `Grant`（MVP 只填 user / role 两种） */
export const setAssistantGrants = (id: string, grants: Grant[]) =>
  request<Assistant>({
    method: 'PUT',
    url: '/assistants/:id/grants',
    path: { id },
    body: { grants }
  })

/* ── 收藏（市场） ── */

/** 收藏。幂等：重复收藏不报错 */
export const favoriteAssistant = (id: string) =>
  request<Assistant>({ method: 'POST', url: '/assistants/:id/favorite', path: { id } })

/** 取消收藏。幂等 */
export const unfavoriteAssistant = (id: string) =>
  request<Assistant>({ method: 'DELETE', url: '/assistants/:id/favorite', path: { id } })

/** 取全部标签（市场筛选用）。静态段路由，排在 :id 之前 */
export const listAssistantTags = () =>
  request<string[]>({ method: 'GET', url: '/assistants/tags' })

/* ── 访问凭证 ── */

export const listCredentials = (appId: string) =>
  request<AccessCredential[]>({ method: 'GET', url: '/assistants/:appId/credentials', path: { appId } })

export const createCredential = (appId: string, body: { expiresAt: string | null }) =>
  request<AccessCredential>({
    method: 'POST',
    url: '/assistants/:appId/credentials',
    path: { appId },
    body
  })

export const setCredentialEnabled = (appId: string, id: string, enabled: boolean) =>
  request<AccessCredential>({
    method: 'PATCH',
    url: '/assistants/:appId/credentials/:id/enabled',
    path: { appId, id },
    body: { enabled }
  })

/** 撤销为终态：撤销后不可重新启用，只能重新生成 */
export const revokeCredential = (appId: string, id: string) =>
  request<AccessCredential>({
    method: 'POST',
    url: '/assistants/:appId/credentials/:id/revoke',
    path: { appId, id }
  })

/* ── API Key ── */

export const listApiKeys = (appId: string) =>
  request<ApiKeyItem[]>({ method: 'GET', url: '/assistants/:appId/api-keys', path: { appId } })

export const regenerateApiKey = (appId: string) =>
  request<ApiKeyItem>({ method: 'POST', url: '/assistants/:appId/api-keys', path: { appId } })

/** 单条启停。形状与 `setCredentialEnabled` 同构：停用后 Key 保留，可再启用 */
export const setApiKeyEnabled = (appId: string, id: string, enabled: boolean) =>
  request<ApiKeyItem>({
    method: 'PATCH',
    url: '/assistants/:appId/api-keys/:id/enabled',
    path: { appId, id },
    body: { enabled }
  })

/* ── 导入导出 ── */

export const exportAssistant = (id: string, options: { includeDocuments: boolean }) =>
  request<AssistantBundle>({
    method: 'GET',
    url: '/assistants/:id/export',
    path: { id },
    query: options
  })

export const checkBundleDependencies = (bundle: Pick<AssistantBundle, 'format' | 'dependencies'>) =>
  request<BundleCheckResult>({ method: 'POST', url: '/assistants/import/check', body: bundle })

export const importAssistant = (body: {
  bundle: AssistantBundle
  skipMissingReferences: boolean
}) => request<Assistant>({ method: 'POST', url: '/assistants/import', body })
