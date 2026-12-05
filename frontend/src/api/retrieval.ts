import { request } from '@/lib/http'

/* ────────────────────────── 契约类型 ────────────────────────── */

/** 三种检索模式（取值域就是这三个；传别的值后端返 400「检索模式只支持 VECTOR / FULLTEXT / HYBRID」）。混合模式用 RRF 融合向量与全文结果 */
export type RetrievalMode = 'VECTOR' | 'FULLTEXT' | 'HYBRID'

/** 无引用时的策略（2.4 补录） */
export type NoRefStrategy = 'REFUSE' | 'FREE_ANSWER'

export interface RetrievalParams {
  mode: RetrievalMode
  /** 相似度阈值。先过滤后取 TopN —— 顺序反了会把噪声带进上下文 */
  threshold: number
  /**
   * 取回条数，**合法区间是 `[1, 20]`**（`#231`）：越界后端返 400「TopN 应在 1～20 之间」。
   * 界面的输入框一律 `:min="1" :max="20"`（助手配置、知识库设置、命中测试三处）。
   *
   * ★ 写读数脚本时最容易踩的两处，症状都是「命中 0 条」而不是报错：
   *   · `topN > 20` ⇒ 后端返 **400**「TopN 应在 1～20 之间」，而 `body.data.items`
   *     在 400 时不存在 ⇒ 脚本读到空数组 ⇒ 把一次被拒的请求读成「检索完全不通」
   *     （B1 凭空归零）；
   *   · 命中项的文档名字段是 `HitItem.docName`，不是 `documentName` ⇒
   *     取错键得到空串，同样被读成「没命中」。
   * ⇒ 读数脚本必须先判状态码、再用 `items`，不许写 `or []` 把 400 吃掉。
   */
  topN: number
  /** 无引用时的策略 */
  noRefStrategy: NoRefStrategy

  /* ↓ 第 12 周查询理解（10-RAG-检索策略设计 §8.1）。全部可选：
     不传即「后端按平台默认值处理」，老后端收到也不认识、忽略即可 */
  /** 改写 + 扩展一次产出的查询条数。1 = 只改写；0 = 不做。缺省 3 */
  queryCount?: number
  /** 是否允许把多意图问题拆成子问题。缺省 true */
  decomposeEnabled?: boolean
  /** 子问题上限。缺省 3 */
  maxSubQuestions?: number

  /* ↓ 第 14 周多跳（10-RAG-检索策略设计 §3.4 / §6.2 第 5 项）。★ `#283` 起**落库**：
     知识库与应用各两列（`retrieval_multi_hop_enabled` / `retrieval_max_hops`），
     对话链路真的读它。以前只在命中测试那侧当临时参数 —— 参数存在、生产链路不消费（同 `#65` 的形状） */
  /** 是否开启多跳迭代；缺省 false —— 每轮多花一次模型调用，默认把这个成本留给想付的人 */
  multiHopEnabled?: boolean
  /** 多跳轮数上限（含首轮），1～3；缺省 2（= 首轮 + 最多再检一轮） */
  maxHops?: number
  /**
   * 列表重排（LLM listwise）的**应用级**开关。
   *
   * ★ 三态：`undefined`/`null` = 跟随全局（`app.retrieval.rerank.listwise-enabled`，默认关）·
   * `true` = 本应用开 · `false` = 本应用强制关。`false` 与 `null` 语义不同，不能合并 ——
   * 合并之后"跟随全局"就没法表达了。优先级：请求 > 应用 > 全局。
   */
  rerankListwise?: boolean | null
}

export interface HitItem {
  rank: number
  segmentId: string
  title: string
  /** ★ 就是这个键名（不是 `documentName`）。读数脚本取错键 ⇒ 空串 ⇒ 被读成「命中 0 条」（#231） */
  docName: string
  kbName: string
  score: number
  content: string
  /**
   * 这一条是被哪几路召回的：`vector` / `text` / `entity` / `relation`。
   *
   * ★ 顺序由后端固定（向量 → 关键词 → 实体 → 关系），界面上那排徽标不该这次与上次次序不同。
   * ★ 可选：老后端不返回 ⇒ 不画徽标，而不是画一排「未知」。
   */
  channels?: string[]
}

/** 问句里认出来的一个实体（后端 `EntityRecallPort.Entity`）。 */
export interface DetectedEntity {
  name: string
  /** ORG / PERSON */
  type: string
  /** 这个实体在这个库里被多少段提到 */
  mentions: number
}

/** 一条命中的关系陈述（后端 `RelationRecallPort.Relation`）。 */
export interface DetectedRelation {
  /** BELONGS_TO / CONTAINS / PART_OF / RESPONSIBLE_FOR / DEFINES / WORKS_AT / REFERENCES */
  type: string
  from: string
  to: string
  /** 这条关系是从哪一段读出来的 —— 点它要能回到原文 */
  segmentId: string
}

/**
 * 命中测试的「为什么命中」诊断块。
 *
 * ★ `note` 与 `entities/relations` 是**互补**的：有东西可念时 note 为 null，
 * 没东西可念时 note 说清是哪一种（没认出实体 / 认出了没关系 / 某一路失败）。
 * 三种情形在界面上的处置完全不同，压成一句「没有」就等于把缺陷藏起来。
 */
export interface HitTestDetected {
  entities: DetectedEntity[]
  relations: DetectedRelation[]
  /** 第五路命中的问答对；老后端不下发时是 undefined（不是空数组，两者含义不同） */
  qaMatches?: HitTestQaMatch[]
  note: string | null
}

/**
 * 命中的问答对（第五路）。
 *
 * ★ `directAnswer` = 命中即直答：直接把 `answer` 当回答返回，不融合、不调模型。
 * ★ `segmentId` 可空：手工编辑的问答对常常没有出处分段，它们进不了 RRF（没有段就没有名次），
 * 只能作为答案候选 —— 界面上必须能看出这一条"无出处"。
 */
export interface HitTestQaMatch {
  id: string
  question: string
  answer: string
  segmentId: string | null
  directAnswer: boolean
  score: number
}

export interface HitTestRequest extends RetrievalParams {
  /** 限定检索的知识库；不传则用应用绑定的全部 */
  kbIds?: string[]
  question: string
}

/**
 * 一次检索里查询理解层的实际发生情况（10-RAG-检索策略设计 §6.3 / §7.1）。
 * 数值一律是**实测值**而不是配置值 —— 配置 3 条但解析失败退回 1 条时，
 * 界面要看到的是 1，否则这块展示就成了「把配置念一遍」。
 */
export interface HitTestTrace {
  /** M：实际拆出的子问题数 */
  subQuestionCount: number
  /** N：实际发出去的总查询数 */
  queryCount: number
  /** 总检索路数（受总路数预算截断后的值，§6.2 默认 6） */
  pathCount: number
  /** 降级档位 0..4；4 = 回退到原始问题单路，是永不低于的底线（§6.3） */
  degradeLevel: number
  degradeReason?: string
  /** 子问题数 / 查询数是否被上限截断过 */
  truncated: boolean

  /* ↓ 第 14 周多跳（§3.4 / §7.1）。★ 全部可选：老后端不返回这一层，
     界面要按「没有它」处理，而不是把缺失读成 0（0 会被读成「多跳一轮都没跑」） */
  /** 是否触发了多跳判定（规则判定：最高分 < threshold 或 命中数 < 3） */
  hopTriggered?: boolean
  /** 实际跑掉的轮数（含首轮）：至少 1 */
  hopRounds?: number
  /** 为什么停下 —— 机器可判的前缀 + 人读的说明（例：SUFFICIENT：模型判定：已有命中足够回答） */
  hopStopReason?: string
  /** 最后一轮带来的新分段数：0 说明那一轮白跑（§7.1 要的「多跳的边际收益」） */
  hopNewSegments?: number
}

export interface HitTestResult {
  mode: RetrievalMode
  items: HitItem[]
  /** 本次检索耗时，用于界面展示与调参对比 */
  elapsedMs: number
  /** 可选：老后端与老 mock 不返回，界面必须照常工作 */
  trace?: HitTestTrace
  /** 可选：问句里认出了什么、命中了哪几条关系（0.9.9 起后端返回） */
  detected?: HitTestDetected
}

/* ────────────────────────── 接口 ────────────────────────── */

/** 命中测试。一次请求返回单模式结果；对比模式由前端并发三次调用 */
export const hitTest = (body: HitTestRequest) =>
  request<HitTestResult>({ method: 'POST', url: '/retrieval/test', body })

/** 并发跑三种模式，用于「对比模式」并列展示 */
export const hitTestCompare = (body: Omit<HitTestRequest, 'mode'>) =>
  Promise.all(
    (['VECTOR', 'FULLTEXT', 'HYBRID'] as RetrievalMode[]).map((mode) =>
      hitTest({ ...body, mode })
    )
  )

export const getRetrievalParams = (kbId: string) =>
  request<RetrievalParams>({ method: 'GET', url: '/knowledge-bases/:kbId/retrieval', path: { kbId } })

export const updateRetrievalParams = (kbId: string, body: Partial<RetrievalParams>) =>
  request<RetrievalParams>({
    method: 'PUT',
    url: '/knowledge-bases/:kbId/retrieval',
    path: { kbId },
    body
  })

/**
 * 检索引擎**全局**运行参数（`/settings/retrieval`）。
 *
 * ★ 与上面两个「按库」的函数是两件不同的东西：{@link RetrievalParams} 描述**一个库**怎么检索
 * （多跳、模式、阈值），这里描述**这台机器**怎么算（查询理解开不开、重排窗口多大、每条一次前向算几段）。
 * 后者没有库的维度 —— 重排模型与批大小是整机共享的，挂到库上就没法回答"谁拖慢了机器"。
 */
export interface RetrievalEngineSettings {
  queryUnderstandingEnabled: boolean
  queryUnderstandingRetry: boolean
  rerankEnabled: boolean
  rerankTopK: number
  /** 0 = 整个窗口一次前向 */
  rerankForwardBatch: number
  /** 重排的截断长度（token）。截到 256 大约省一半前向计算，代价是长条文会被砍掉尾巴。 */
  rerankMaxLength: number
  listwiseEnabled: boolean
  listwiseTopK: number
  updatedAt?: string | null
}

export type RetrievalEngineSettingsUpdate = Omit<RetrievalEngineSettings, 'updatedAt'>

export const getEngineSettings = () =>
  request<RetrievalEngineSettings>({ method: 'GET', url: '/retrieval/settings' })

export const updateEngineSettings = (body: RetrievalEngineSettingsUpdate) =>
  request<RetrievalEngineSettings>({ method: 'PUT', url: '/retrieval/settings', body })

/* ──────────────────── 分段耗时聚合（只读 · 第 3 部分） ──────────────────── */

/**
 * 一个分段名在窗口内的分布。
 *
 * ★ 为什么给的是 p50/p95/max 而不是平均：用户感受到的"慢"是尾巴。
 *   平均值会被大量 0ms 的段（没命中的实体扩召回）稀释成一个很好看的数，而那就把这个功能的意义抹掉了。
 */
export interface RetrievalStageStat {
  name: string
  /** 窗口内出现次数（不是消息条数 —— 一条消息里同一段只记一次） */
  samples: number
  p50Ms: number
  p95Ms: number
  maxMs: number
}

export interface RetrievalStageReport {
  days: number
  /** 窗口内**带读数**的消息条数。没测过的不进这个数，也不进上面那些百分位的分母 */
  measuredMessages: number
  /** 按 p95 倒序 */
  stages: RetrievalStageStat[]
}

/**
 * 最近若干天的检索分段耗时（`GET /conversations/retrieval-stats`）。
 *
 * ★ 路径挂在 `conversations` 下而不是 `retrieval` 下：数据在 `cv_message`，
 *   而后端 `retrieval` 模块不得依赖 `conversation`（模块金丝雀守的那条分层边）。
 */
export const getRetrievalStageStats = (days = 7) =>
  request<RetrievalStageReport>({
    method: 'GET',
    url: '/conversations/retrieval-stats',
    query: { days }
  })

/* ────────────────────── 本地 ONNX 模型（读状态 / 释放） ────────────────────── */

/**
 * 一个本地 ONNX 模型的加载状态。
 *
 * ★ `releasable` 是**实现事实**而不是可选项：重排与实体识别只持有 `OrtSession`，可关；
 * 向量化的 `TransformersEmbeddingModel.close()` 自 ONNX Runtime 1.11 起是 no-op，环境与进程同生共死。
 */
export interface OnnxModelStatus {
  id: string
  label: string
  loaded: boolean
  releasable: boolean
  detail: string
}

export interface OnnxModelReleaseResult {
  released: number
  /** 想释放但刚好有在途推理而跳过的个数（不是失败） */
  skipped: number
  models: OnnxModelStatus[]
}

/** 读三个模型的状态（**不触发加载**）。 */
export const getOnnxModels = () =>
  request<OnnxModelStatus[]>({ url: '/system/onnx-models', method: 'GET' })

/** 释放所有可释放的模型；常驻的跳过（`released` 是真正释放了几个）。 */
export const releaseOnnxModels = () =>
  request<OnnxModelReleaseResult>({ url: '/system/onnx-models/release', method: 'POST' })
