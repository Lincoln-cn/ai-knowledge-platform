import { request } from '@/lib/http'
import type { Grant, PageQuery, PageResult, ResourceVisibility } from './types'

/* ────────────────────────── 契约类型 ────────────────────────── */

/** 导入类型在创建时选定，之后不可更改（BR-03-01） */
export type ImportType = 'LOCAL' | 'ONLINE'

export interface KnowledgeBase {
  id: string
  name: string
  category: string
  description: string
  icon: string
  importType: ImportType
  /** 绑定的向量模型。已有向量化内容时后端拒绝更换（KB-I4） */
  embeddingModelId: string
  embeddingModelName: string
  /** 已有向量化内容 → 向量模型被锁定 */
  embeddingLocked: boolean
  enabled: boolean
  documentCount: number
  segmentCount: number
  charCount: number
  createdAt: string
  /**
   * 库的密级上限（ceiling，13 §6）：这个库**允许装**的最高密级。
   * ★ 与「谁能看这个库」（Role.maxClassification）正交，不要混。
   * 服务端必填校验：创建时缺失 ⇒ 400「库的密级上限必填」。
   */
  maxClassification?: string
  /**
   * 库的种类：`SHARED` 进共享列表；`PERSONAL` 是「我的资料」，只走个人入口，
   * **不出现在列表 / 选择器 / 分享对话框**（13 §11.2）。
   */
  kind?: 'SHARED' | 'PERSONAL'
  /**
   * 归属与可见性（07 §3.1 的 `OwnedResource`）。**由后端写入**：创建时自动写
   * `ownerId = 当前用户` / `visibility = 'PRIVATE'`，所以契约里没有对应的请求字段。
   * `ownerId` 不可变 —— 转让是显式动作，不是改个字段。
   */
  ownerId?: string
  visibility?: ResourceVisibility
  grants?: Grant[]
}

export interface KnowledgeCategory {
  id: string
  name: string
  baseCount: number
}

export interface KnowledgeBaseQuery extends PageQuery {
  category?: string
  enabled?: boolean
  /** 只看自己名下的（07 §六 阶段 1 的唯一新增查询参数）。不传 = 按数据范围给全部可见的 */
  mine?: boolean
}

export interface CreateKnowledgeBaseBody {
  name: string
  category: string
  description: string
  icon: string
  importType: ImportType
  embeddingModelId: string
  /**
   * 库的密级上限（ceiling，13 §6）。★ **服务端必填**（缺失 ⇒ 400「库的密级上限必填」），
   * 契约上仍声明为可选以守住「只加可选字段」的冻结约定。
   */
  maxClassification?: string
  /**
   * 幂等键（#12）。同一 `clientRequestId` 重复创建返回**既有库**而不是「名称已存在」——
   * 建库成功但后续上传失败后，重试「开始导入」不应被卡死，也不该留下孤儿库。
   */
  clientRequestId?: string
}

/* ────────────────────────── 接口 ────────────────────────── */

export const listKnowledgeBases = (query: KnowledgeBaseQuery = {}) =>
  request<PageResult<KnowledgeBase>>({ method: 'GET', url: '/knowledge-bases', query })

/** 我的个人库；没有时返回 null（独立入口，不是共享列表里的一张卡） */
export const getPersonalKnowledgeBase = () =>
  request<KnowledgeBase | null>({ method: 'GET', url: '/knowledge-bases/personal' })

/** 创建我的个人库：只问名字，其余（分类/密级/向量模型）由服务端取默认 */
export const createPersonalKnowledgeBase = (name: string) =>
  request<KnowledgeBase>({ method: 'POST', url: '/knowledge-bases/personal', body: { name } })

export const getKnowledgeBase = (id: string) =>
  request<KnowledgeBase>({ method: 'GET', url: '/knowledge-bases/:id', path: { id } })

export const createKnowledgeBase = (body: CreateKnowledgeBaseBody) =>
  request<KnowledgeBase>({ method: 'POST', url: '/knowledge-bases', body })

export const updateKnowledgeBase = (id: string, body: Partial<CreateKnowledgeBaseBody>) =>
  request<KnowledgeBase>({ method: 'PUT', url: '/knowledge-bases/:id', path: { id }, body })

export const setKnowledgeBaseEnabled = (id: string, enabled: boolean) =>
  request<KnowledgeBase>({
    method: 'PATCH',
    url: '/knowledge-bases/:id/enabled',
    path: { id },
    body: { enabled }
  })

/**
 * 覆盖式写入共享授权（`07 §8.1`；与助手的 `setAssistantGrants` 同形状，前端可复用同一套对话框逻辑）。
 *
 * - 主体形状见 `Grant`：`USER` / `ORG` 的 `id` 是 uuid，`ROLE` 的 `id` 是角色 **code**（`kind` 与 `id` 一起比）
 * - ★ 传**空数组 = 收回全部共享**（库回到 `private`），后端据此把可见性从 `shared` 收回
 * - ★ 共享给**部门**（`kind: 'ORG'`）的含义是"该部门**及下级**都看得见"——含下级由判定侧（`ScopeFilter`）负责，写入口不必知道
 */
export const setKnowledgeBaseGrants = (id: string, grants: Grant[]) =>
  request<KnowledgeBase>({
    method: 'PUT',
    url: '/knowledge-bases/:id/grants',
    path: { id },
    body: { grants }
  })

/** 删除会连同文档与分段一并移除。这是不可逆操作，前端必须先二次确认 */
export const deleteKnowledgeBase = (id: string) =>
  request<void>({ method: 'DELETE', url: '/knowledge-bases/:id', path: { id } })

export const listKnowledgeCategories = () =>
  request<KnowledgeCategory[]>({ method: 'GET', url: '/knowledge-bases/categories' })

/* ──────────────────── 实体归并（第二档，§11.36.1 的 D 项） ──────────────────── */

/**
 * 一条待确认的合并候选。
 *
 * ★ **第二档不自动合并**：属性重叠只是「可能」相同，而并入哪一边会直接改权限归属。
 * `reason` 是给人看的依据（例如「共同属性 department=财务」），不是分数 —— 只给分数等于让人盲选。
 */
export interface EntityMergeCandidate {
  keepId: string
  keepName: string
  mergeId: string
  mergeName: string
  reason: string
}

/** 列出属性重叠的候选（只读，不改任何数据） */
export const listEntityMergeCandidates = (kbId: string) =>
  request<EntityMergeCandidate[]>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entity-merge/candidates',
    path: { kbId }
  })

/**
 * 一条已确认的人工合并（撤销列表的一行）。
 *
 * ★ `source` 只会有 `MANUAL`：`IMPORT` 是强键归并的确定性结果，撤销它下一次导入会写回来，
 * 那种「撤销」是假动作，所以后端不列。
 */
export interface EntityMergedAlias {
  /** 别名行 id —— 撤销时用它 */
  id: string
  /** 别名指向的规范实体 */
  entityId: string
  entityName: string
  /** 被合进来的名字 */
  aliasName: string
  /** 记录时间（东八区 `yyyy-MM-dd HH:mm`） */
  createdAt: string
}

/**
 * 已确认的人工合并（最近的在前）。
 *
 * ★ 这是「合错可撤销」的读侧：不列出来，用户只知道"合过了"，不知道合了哪一条。
 */
export const listEntityMerges = (kbId: string, limit = 50) =>
  request<EntityMergedAlias[]>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entity-merge/aliases',
    path: { kbId },
    query: { limit }
  })

/**
 * 撤销一条人工合并：删掉那一行别名。
 *
 * ★ 只删别名，不删实体行 —— 与合并对称。别名参与检索召回，撤销后「这个名字解析成谁」立刻回到合并前。
 * ★ 后端带 `kbId` 校验：不存在或不属于这个库返回 404，不会静默成功。
 */
export const revokeEntityMerge = (kbId: string, aliasId: string) =>
  request<{ deleted: number }>({
    method: 'DELETE',
    url: '/graph/knowledge-bases/:kbId/entity-merge/aliases/:aliasId',
    path: { kbId, aliasId }
  })

/**
 * 确认一条合并：把 `mergeName` 记成 `keepId` 的别名。
 *
 * ★ 不会删除 `mergeId` 那一行 —— 合并必须可拆，否则「这个别名是不是当初合错了」无从回答。
 * 返回值 `added` 为 0 表示这条别名已经记过（幂等），不是失败。
 */
export const confirmEntityMerge = (kbId: string, keepId: string, mergeName: string) =>
  request<{ added: number }>({
    method: 'POST',
    url: '/graph/knowledge-bases/:kbId/entity-merge',
    path: { kbId },
    body: { keepId, mergeName }
  })
/**
 * 判一对实体「完全无关」：以后不再出现在候选里。
 *
 * ★ 这是**判断**不是删除 —— 两个实体都还在，检索、图谱、关系都不受影响，只影响这一张候选清单。
 * ★ 一对实体没有主次，`a` 与 `b` 的顺序不影响结果（后端按 UUID 排成有序对存）。
 * ★ 暂不提供撤销入口：判错了要清 `kb_entity_merge_dismiss` 里那一行（留缝，见提交说明）。
 */
export const dismissEntityMergePair = (kbId: string, a: string, b: string) =>
  request<{ added: number }>({
    method: 'POST',
    url: '/graph/knowledge-bases/:kbId/entity-merge/dismiss',
    path: { kbId },
    body: { a, b }
  })

/* ──────────────────── 实体与关系（0.9.8 ④⑤⑥，`#370`） ──────────────────── */

/**
 * 图上的一个实体。
 *
 * ★ `mentions`（被多少段提到）与「图里有几条边」是两个数：关系靠标记词规则抽取，
 * 一个实体可以被 200 段提到而没有任何边。合成一个数会让「0 条边」被读成「不重要」。
 */
export interface EntityGraphNode {
  id: string
  name: string
  type: string
  source: string
  confidence: number
  mentions: number
  /** 分布在多少篇文档里。★ 比 `mentions` 更能说明"这个名字是不是真的指一个东西" */
  documents: number
  /** 最早提到它的是哪一篇（点它跳到那篇的分段）。没有出处 = 只来自规则层，没落进任何分段 */
  firstDocumentId?: string | null
  firstDocumentName?: string | null
}

/** 图上的一条边。`segmentId` 是取证位置 —— 没有它，这条边就回不到原文那一段。 */
export interface EntityGraphEdge {
  id: string
  type: string
  from: string
  to: string
  documentId: string | null
  segmentId: string | null
  confidence: number
}

export interface EntityGraph {
  /** 只含「出现在关系里」的实体 —— 图里不会有孤立的点，每个点都至少连着一条边 */
  nodes: EntityGraphNode[]
  edges: EntityGraphEdge[]
  truncated: boolean
  totalEntities: number
  totalRelations: number
  /** 图上实际画了几个节点（与 totalEntities 的差 = 没有任何关系的实体有多少） */
  involvedEntities: number
  relationLimit: number
}

/** 关系表格的一行：两端名字与类型都带上，每一行能独立念出来「谁 —什么关系→ 谁」。 */
export interface RelationRow {
  id: string
  type: string
  fromId: string
  fromName: string
  fromType: string
  toId: string
  toName: string
  toType: string
  documentId: string | null
  segmentId: string | null
  confidence: number
}

/**
 * 图谱。
 *
 * ★ 2026-11-29 与实体/关系表格拆开：以前一次取齐三样，在 1400 实体的真实库里只能是"截断 + 靠文案补"。
 * 现在图谱只取有边的实体（天然有界），表格各自分页。
 */
export const getEntityGraph = (kbId: string, query: { relationLimit?: number } = {}) =>
  request<EntityGraph>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entity-graph',
    path: { kbId },
    query
  })

/** 实体表格的一页（库里分页 + 类型筛选 + 名字搜索）。 */
export const getEntities = (
  kbId: string,
  query: { page?: number; size?: number; type?: string; keyword?: string } = {}
) =>
  request<PageResult<EntityGraphNode>>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entities',
    path: { kbId },
    query
  })

/** 关系表格的一页。 */
export const getRelations = (kbId: string, query: { page?: number; size?: number } = {}) =>
  request<PageResult<RelationRow>>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/relations',
    path: { kbId },
    query
  })

/** 抽取字典的编辑形状。五组各自一组；关系标记词是「标记词 → 关系类型」。 */
export interface EntityDictionary {
  orgSuffixes: string[]
  orgNames: string[]
  personTitles: string[]
  personNames: string[]
  relationMarks: Record<string, string>
}

/**
 * 取某个知识库的抽取字典。
 *
 * ★ 出厂默认（部/科/室/中心/公司/集团/局/委员会/领导小组）**不在这里回传**：它只影响
 * 「这个库一条都没配」的情形，混进表单值里会让用户以为这些是他自己配的。
 */
export const getEntityDictionary = (kbId: string) =>
  request<EntityDictionary>({
    method: 'GET',
    url: '/knowledge-bases/:kbId/entity-dictionary',
    path: { kbId }
  })

/**
 * 保存抽取字典。**某一组给 undefined 表示这次不动这一组**（页面有五个 tab，用户可能只改一组）；
 * 给空数组才是清空那一组。
 */
export interface ExtractionPreview {
  entities: { type: string; name: string; confidence: number }[]
  relations: { type: string; from: string; to: string }[]
}

/** 试抽：按当前字典跑一遍，**不写库**。 */
export const previewExtraction = (kbId: string, body: { documentId?: string; text?: string }) =>
  request<ExtractionPreview>({
    method: 'POST',
    url: '/graph/knowledge-bases/:kbId/entity-graph/preview',
    path: { kbId },
    body
  })

export const saveEntityDictionary = (kbId: string, body: Partial<EntityDictionary>) =>
  request<EntityDictionary>({
    method: 'PUT',
    url: '/knowledge-bases/:kbId/entity-dictionary',
    path: { kbId },
    body
  })

/** 一条实体质量问题（E1 长短语 / E2 跨句 / E3 后缀误伤 / E4 长短并存 / E5 类型 / E6 关系语义）。 */
export interface EntityIssue {
  code: string
  reason: string
  entityId: string
  type: string
  name: string
}

/** 违规清单：库里实体总数 + 关系总数 + 逐条问题。 */
export interface EntityIssueScan {
  entityCount: number
  relationCount: number
  issues: EntityIssue[]
}

/** 一次抽取运行。ACTIVE = 当前版本，RUNNING = 正在跑，RETIRED = 被新版替代，FAILED = 失败。 */
export interface ExtractionRun {
  id: string
  kbId: string
  status: 'RUNNING' | 'ACTIVE' | 'RETIRED' | 'FAILED'
  trigger: string
  extractorVersion: string | null
  documentCount: number
  segmentCount: number
  entityCount: number
  relationCount: number
  issueCount: number
  startedAt: string
  finishedAt: string | null
  error: string | null
}

/** 扫一遍实体与关系，把「抽错了」变成能数的东西。只读，不改库。 */
export const getEntityIssues = (kbId: string) =>
  request<EntityIssueScan>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entity-graph/issues',
    path: { kbId }
  })

/** 最近的几次抽取运行（新的在前）。 */
export const getExtractionRuns = (kbId: string) =>
  request<ExtractionRun[]>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entity-graph/runs',
    path: { kbId }
  })

/** 触发一次重建。同一库同时只能有一个在跑，撞上会返回 409 并带出正在跑的那个 id。 */
export const startEntityGraphRebuild = (kbId: string) =>
  request<{ runId: string }>({
    method: 'POST',
    url: '/graph/knowledge-bases/:kbId/entity-graph/rebuild',
    path: { kbId }
  })

/** 查一次重建的进度。 */
export const getEntityGraphRebuild = (kbId: string, runId: string) =>
  request<ExtractionRun>({
    method: 'GET',
    url: '/graph/knowledge-bases/:kbId/entity-graph/rebuild/:runId',
    path: { kbId, runId }
  })

/** 人工裁决一条实体：APPROVED 放行、REJECTED 不许当锚点、RENAMED 改名并放行。 */
export const reviewEntity = (
  kbId: string,
  entityId: string,
  verdict: 'APPROVED' | 'REJECTED' | 'RENAMED',
  name?: string
) =>
  request<void>({
    method: 'POST',
    url: '/graph/knowledge-bases/:kbId/entities/:entityId/review',
    path: { kbId, entityId },
    body: { verdict, name }
  })
