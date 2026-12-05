import { ApiError, ErrorCode } from '@/api/types'
import type { CreateKnowledgeBaseBody, KnowledgeBase } from '@/api/knowledge'
import type { Grant } from '@/api/types'
import { PERM } from '@/constants/permissions'
import type { MockRoute } from '../dispatch'
import { paginate } from '../dispatch'
import { knowledgeBases, knowledgeCategories } from '../fixtures/knowledge'
import { roles, users } from '../fixtures/identity'
import { models } from '../fixtures/models'
import { findShareableOrg } from './orgs'
import { currentSubjects, requireVisible, selfId, visiblePredicate } from '../policy'

/**
 * 单条取数与**写操作前置**共用同一个判定（07 §3.3 硬规矩 1：写操作也要走，
 * 否则「看不见但能改」这种越权最难发现）。
 * 看不见一律 404（硬规矩 3）—— 所以这里不区分"不存在"与"看不见"。
 */
const personalKbs = new Map<string, KnowledgeBase>()

const findKb = (id: string, token: string, action: string = PERM.knowledgeView) => {
  const subjects = currentSubjects(token)
  const personal = personalKbs.get(id)
  // 个人库不在共享数组里：只有本人能按 id 取到，其他人仍走 404
  if (personal && personal.ownerId === selfId(subjects)) return personal
  return requireVisible(knowledgeBases.find((k) => k.id === id), subjects, action, '知识库', id)
}

const refreshCategoryCounts = () => {
  for (const cat of knowledgeCategories) {
    cat.baseCount = knowledgeBases.filter((k) => k.category === cat.name).length
  }
}

/**
 * #12 幂等建库：同一 `clientRequestId` 重复创建返回**既有库**。
 * 没有这张表，「建库成功但上传失败后重试」会被「名称已存在」卡死，并留下孤儿库。
 */
const createRequestIdToKbId = new Map<string, string>()

/**
 * 实体与关系的 mock 样例（0.9.8 ④⑤⑥）。
 *
 * ★ 刻意让「被多少段提到」与「关系数」不一致：`财务资产部` 被 6 段提到但只有 2 条边。
 * 界面把这两个数分开显示才有意义 —— 合成一个数时，「关系 0 条」会被读成「这个实体不重要」。
 *
 * ★ 每条边都带 `documentId` / `segmentId`：图谱上点一条边要能回到原文那一段。
 * mock 里给的是 fixtures 里真实存在的文档/分段 id 形状，点「看原文」能跳到分段视图。
 */
const entityGraphSample = (kbId: string) => {
  const nodes = [
    { id: 'eg-1', name: '财务资产部', type: 'ORG', source: 'RULE', confidence: 1, mentions: 6, documents: 3 },
    { id: 'eg-2', name: '综合部', type: 'ORG', source: 'RULE', confidence: 1, mentions: 4, documents: 2 },
    { id: 'eg-3', name: '预算科', type: 'ORG', source: 'RULE', confidence: 1, mentions: 3, documents: 2 },
    { id: 'eg-4', name: '张伟', type: 'PERSON', source: 'MODEL', confidence: 0.98, mentions: 2, documents: 1 },
    { id: 'eg-5', name: '采购中心', type: 'ORG', source: 'RULE', confidence: 1, mentions: 1, documents: 1 }
  ]
  const edges = [
    {
      id: 'egr-1',
      type: 'BELONGS_TO',
      from: 'eg-2',
      to: 'eg-1',
      documentId: 'doc-1',
      segmentId: 'seg-1',
      confidence: 0.8
    },
    {
      id: 'egr-2',
      type: 'CONTAINS',
      from: 'eg-1',
      to: 'eg-3',
      documentId: 'doc-1',
      segmentId: 'seg-2',
      confidence: 0.8
    },
    {
      id: 'egr-3',
      type: 'RESPONSIBLE_FOR',
      from: 'eg-4',
      to: 'eg-3',
      documentId: 'doc-2',
      segmentId: 'seg-3',
      confidence: 0.8
    },
    {
      id: 'egr-4',
      type: 'DEFINES',
      from: 'eg-1',
      to: 'eg-5',
      documentId: 'doc-2',
      segmentId: null,
      confidence: 0.8
    }
  ]
  return {
    nodes,
    edges,
    truncated: false,
    // mock 里"有关系的实体"就是全部节点（样例本来就只给了有边的那几个）
    totalEntities: nodes.length + 3,
    totalRelations: edges.length,
    involvedEntities: nodes.length,
    relationLimit: 2000,
    kbId
  }
}

/** 关系表格的一行：把边的 id 换成两端名字与类型（与后端 RelationRowView 同形状）。 */
type EntityDictionary = {
  orgSuffixes: string[]
  orgNames: string[]
  personTitles: string[]
  personNames: string[]
  relationMarks: Record<string, string>
}

const dictionaryByKb = new Map<string, EntityDictionary>()

/**
 * ★ 默认给的是「这个库一条都没配」的空表单，不是出厂默认 —— 页面本来就写着
 * 「未配置时使用出厂默认」，混进值里会让人以为这些是他自己配的。
 */
function dictionaryOf(kbId: string): EntityDictionary {
  return (
    dictionaryByKb.get(kbId) ?? {
      orgSuffixes: [],
      orgNames: [],
      personTitles: [],
      personNames: [],
      relationMarks: {}
    }
  )
}

const relationRowsOf = (kbId: string) => {
  const sample = entityGraphSample(kbId)
  const byId = new Map(sample.nodes.map((n) => [n.id, n]))
  return sample.edges.map((e) => {
    const from = byId.get(e.from)
    const to = byId.get(e.to)
    return {
      id: e.id,
      type: e.type,
      fromId: e.from,
      fromName: from?.name ?? '（已合并的实体）',
      fromType: from?.type ?? 'OTHER',
      toId: e.to,
      toName: to?.name ?? '（已合并的实体）',
      toType: to?.type ?? 'OTHER',
      documentId: e.documentId,
      segmentId: e.segmentId,
      confidence: e.confidence
    }
  })
}

let rebuildStartedAt = Date.now()

export const knowledgeRoutes: MockRoute[] = [
  [
    'GET',
    '/knowledge-bases',
    ({ query, token }) => {
      const subjects = currentSubjects(token)
      const keyword = String(query.keyword ?? '')
      const category = query.category ? String(query.category) : ''
      const hasEnabledFilter = query.enabled !== undefined && query.enabled !== ''
      const enabled = query.enabled === true || query.enabled === 'true'
      // mine=true 只看自己名下的（07 §六 阶段 1 的唯一新增查询参数）
      const mine = query.mine === true || query.mine === 'true'

      const list = knowledgeBases
        // 先在数据层过滤再分页：`total` 必须是"我看得见的条数"，否则分页会翻出空页
        .filter(visiblePredicate(subjects, PERM.knowledgeView, { mine }))
        .filter((k) => !keyword || k.name.includes(keyword) || k.description.includes(keyword))
        .filter((k) => !category || k.category === category)
        .filter((k) => !hasEnabledFilter || k.enabled === enabled)

      return paginate(list, query)
    }
  ],

  // 分类必须挂在 /knowledge-bases/:id 之前，否则会被 :id 吃掉
  [
    'GET',
    '/knowledge-bases/categories',
    ({ token }) => {
      const subjects = currentSubjects(token)
      const visible = knowledgeBases.filter(visiblePredicate(subjects, PERM.knowledgeView))
      // 计数只统计"我看得见的库"：否则计数本身就会泄漏"存在一个我看不见的库"
      return knowledgeCategories.map((cat) => ({
        ...cat,
        baseCount: visible.filter((k) => k.category === cat.name).length
      }))
    }
  ],

  // 个人库：独立入口，必须挂在 /:id 之前
  [
    'GET',
    '/knowledge-bases/personal',
    ({ token }) => {
      const personal = personalKbs.get(selfId(currentSubjects(token)))
      if (!personal) return null
      return {
        id: personal.id,
        name: personal.name,
        category: personal.category,
        description: personal.description,
        icon: personal.icon,
        importType: personal.importType,
        embeddingModelId: personal.embeddingModelId,
        embeddingModelName: personal.embeddingModelName,
        embeddingLocked: personal.embeddingLocked,
        enabled: personal.enabled,
        documentCount: personal.documentCount,
        segmentCount: personal.segmentCount,
        charCount: personal.charCount,
        createdAt: personal.createdAt,
        kind: 'PERSONAL',
        ownerId: personal.ownerId,
        visibility: 'PRIVATE',
        grants: []
      }
    }
  ],

  [
    'POST',
    '/knowledge-bases/personal',
    ({ body, token }) => {
      const subjects = currentSubjects(token)
      const me = selfId(subjects)
      const existing = personalKbs.get(me)
      if (existing) {
        return {
          id: existing.id,
          name: existing.name,
          category: existing.category,
          description: existing.description,
          icon: existing.icon,
          importType: existing.importType,
          embeddingModelId: existing.embeddingModelId,
          embeddingModelName: existing.embeddingModelName,
          embeddingLocked: existing.embeddingLocked,
          enabled: existing.enabled,
          documentCount: existing.documentCount,
          segmentCount: existing.segmentCount,
          charCount: existing.charCount,
          createdAt: existing.createdAt,
          kind: 'PERSONAL',
          ownerId: existing.ownerId,
          visibility: 'PRIVATE',
          grants: []
        }
      }
      const input = body as { name?: string }
      if (!input.name?.trim() || input.name.trim().length > 30) {
        throw new ApiError(ErrorCode.BAD_REQUEST, '个人知识库名称必须是 1–30 字')
      }
      const created: KnowledgeBase = {
        id: `kb-personal-${me}`,
        name: input.name.trim(),
        category: '其他',
        description: '仅自己可见',
        icon: '🔒',
        importType: 'LOCAL',
        embeddingModelId: models.find((m) => m.kind === 'EMBEDDING')?.id ?? 'm5',
        embeddingModelName: '',
        embeddingLocked: false,
        enabled: true,
        documentCount: 0,
        segmentCount: 0,
        charCount: 0,
        createdAt: new Date().toISOString(),
        kind: 'PERSONAL',
        ownerId: me,
        visibility: 'PRIVATE',
        grants: []
      }
      personalKbs.set(me, created)
      return {
        id: created.id,
        name: created.name,
        category: created.category,
        description: created.description,
        icon: created.icon,
        importType: created.importType,
        embeddingModelId: created.embeddingModelId,
        embeddingModelName: created.embeddingModelName,
        embeddingLocked: created.embeddingLocked,
        enabled: created.enabled,
        documentCount: created.documentCount,
        segmentCount: created.segmentCount,
        charCount: created.charCount,
        createdAt: created.createdAt,
        kind: 'PERSONAL',
        ownerId: created.ownerId,
        visibility: 'PRIVATE',
        grants: []
      }
    }
  ],

  ['GET', '/knowledge-bases/:id', ({ path, token }) => findKb(path.id, token)],

  [
    'POST',
    '/knowledge-bases',
    ({ body, token }) => {
      const subjects = currentSubjects(token)
      const input = body as CreateKnowledgeBaseBody

      // #12 幂等：同一 clientRequestId 重试直接回既有库，不再撞「名称已存在」
      const requestId = input.clientRequestId?.trim()
      if (requestId) {
        const existingId = createRequestIdToKbId.get(requestId)
        if (existingId) {
          const existing = knowledgeBases.find((k) => k.id === existingId)
          if (existing) return existing
        }
      }

      if (!input.name?.trim()) throw new ApiError(3001, '知识库名称不能为空')
      if (knowledgeBases.some((k) => k.name === input.name.trim())) {
        throw new ApiError(3002, `知识库名称「${input.name}」已存在`)
      }
      // ★ ceiling 必填（13 §6）：缺了它「文档密级 ≤ ceiling」就没有依据 —— 与后端同文案
      if (!input.maxClassification) {
        throw new ApiError(
          400,
          '库的密级上限必填',
          '为这个知识库选择允许装入的最高密级（公开/内部/秘密/机密）—— 它是入库校验的依据（13 §6）'
        )
      }
      if (!input.embeddingModelId) {
        throw new ApiError(ErrorCode.BAD_REQUEST, '必须指定向量模型 —— 维度与向量表绑定，创建后不可随意更换')
      }
      const embeddingModel = models.find((m) => m.id === input.embeddingModelId && m.kind === 'EMBEDDING')
      if (!embeddingModel) {
        throw new ApiError(ErrorCode.BAD_REQUEST, `向量模型「${input.embeddingModelId}」不存在或不是向量模型`)
      }

      const created: KnowledgeBase = {
        id: `kb${Date.now()}`,
        name: input.name.trim(),
        category: input.category || '其他',
        description: input.description ?? '',
        icon: input.icon || '📘',
        importType: input.importType,
        embeddingModelId: embeddingModel.id,
        embeddingModelName: embeddingModel.name,
        embeddingLocked: false,
        enabled: true,
        documentCount: 0,
        segmentCount: 0,
        charCount: 0,
        createdAt: new Date().toISOString(),
        // ceiling（13 §6）：创建时必填，存下来供建档校验用
        maxClassification: input.maxClassification,
        // 归属由"后端"写：ownerId 从主体集合取（**绝不从请求体取**，否则就是客户端自封归属），
        // 默认可见性 private（07 §7 第 4 问的建议 4(a)：安全默认，要共享得显式动作）
        ownerId: selfId(subjects),
        visibility: 'PRIVATE'
      }
      knowledgeBases.unshift(created)
      if (requestId) createRequestIdToKbId.set(requestId, created.id)
      refreshCategoryCounts()
      return created
    }
  ],

  [
    'PUT',
    '/knowledge-bases/:id',
    ({ path, body, token }) => {
      const kb = findKb(path.id, token, PERM.knowledgeManage)
      const input = body as Partial<CreateKnowledgeBaseBody>

      if (input.name && input.name !== kb.name && knowledgeBases.some((k) => k.name === input.name)) {
        throw new ApiError(3002, `知识库名称「${input.name}」已存在`)
      }
      // KB-I4：已有向量化内容时拒绝换向量模型
      if (input.embeddingModelId && input.embeddingModelId !== kb.embeddingModelId && kb.embeddingLocked) {
        throw new ApiError(
          ErrorCode.EMBEDDING_LOCKED,
          '该知识库已有向量化内容，向量模型已锁定',
          '如需更换向量模型，请新建知识库并重新导入文档'
        )
      }

      if (input.name) kb.name = input.name
      if (input.description !== undefined) kb.description = input.description
      if (input.icon) kb.icon = input.icon
      if (input.category) kb.category = input.category
      if (input.embeddingModelId && !kb.embeddingLocked) {
        const embeddingModel = models.find((m) => m.id === input.embeddingModelId)
        kb.embeddingModelId = input.embeddingModelId
        kb.embeddingModelName = embeddingModel?.name ?? input.embeddingModelId
      }
      refreshCategoryCounts()
      // 归属不可变（07 §3.1）：请求体里根本没有 ownerId / visibility，这里也不写这两个字段
      return kb
    }
  ],

  [
    'PATCH',
    '/knowledge-bases/:id/enabled',
    ({ path, body, token }) => {
      const kb = findKb(path.id, token, PERM.knowledgeManage)
      const { enabled } = body as { enabled: boolean }
      kb.enabled = Boolean(enabled)
      return kb
    }
  ],

  [
    'PUT',
    '/knowledge-bases/:id/grants',
    ({ path, body, token }) => {
      const kb = findKb(path.id, token, PERM.knowledgeManage)
      const { grants } = body as { grants: Grant[] }
      if (!Array.isArray(grants)) {
        throw new ApiError(ErrorCode.BAD_REQUEST, 'grants 必须是数组')
      }
      // 主体必须真实存在：写错 id 的授权等于静默没共享出去（对方看不到，自己以为共享了）
      for (const g of grants) {
        const kind = g.subject?.kind
        const id = g.subject?.id
        if (!id || (kind !== 'USER' && kind !== 'ROLE' && kind !== 'ORG')) {
          throw new ApiError(ErrorCode.BAD_REQUEST, '共享主体只支持账号（USER）/ 角色（ROLE）/ 部门（ORG）')
        }
        // ★ 三种 kind 的取值口径**不一致**（与后端 GrantSubjectPort 同）：USER/ORG 是 uuid、ROLE 是 code
        const exists =
          kind === 'USER'
            ? users.some((u) => u.id === id)
            : kind === 'ROLE'
              ? roles.some((r) => r.code === id)
              : findShareableOrg(id) !== undefined
        if (!exists) {
          const label = kind === 'USER' ? '账号' : kind === 'ROLE' ? '角色' : '部门'
          throw new ApiError(
            ErrorCode.BAD_REQUEST,
            `共享主体不存在：${label} ${id}`,
            '重新选择一个主体再保存。★ 写错 id 的授权不会报错，但对方永远看不到这个库；已停用的部门也不能接受新的共享'
          )
        }
        if (!Array.isArray(g.actions) || g.actions.length === 0) {
          throw new ApiError(ErrorCode.BAD_REQUEST, '每条共享授权至少要有一个动作')
        }
      }
      // ★ 覆盖式（不是增量），且可见性跟着授权走：空清单 = 收回全部共享 ⇒ 回到 private
      //   （★ 机器码是 SCREAMING_SNAKE —— 这里写小写会被 `ResourceVisibility` 的类型拦下，实测过一次）
      kb.grants = grants.map((g) => ({
        subject: { ...g.subject },
        actions: [...g.actions],
        expiresAt: g.expiresAt ?? null,
        canDelegate: g.canDelegate ?? false
      }))
      kb.visibility = kb.grants.length ? 'SHARED' : 'PRIVATE'
      return kb
    }
  ],

  [
    'DELETE',
    '/knowledge-bases/:id',
    ({ path, token }) => {
      const kb = findKb(path.id, token, PERM.knowledgeManage)
      knowledgeBases.splice(knowledgeBases.indexOf(kb), 1)
      // 幂等键一并清掉：库没了，旧 clientRequestId 不该再解析到幽灵 id
      for (const [rid, kid] of createRequestIdToKbId) {
        if (kid === kb.id) createRequestIdToKbId.delete(rid)
      }
      refreshCategoryCounts()
      return undefined
    }
  ],

  [
    'GET',
    '/graph/knowledge-bases/:kbId/entity-graph',
    ({ path, token }) => {
      // 可见性走与其它读端点同一个判定：看不见的库一律 404（不是"返回空"）
      findKb(path.kbId, token)
      return entityGraphSample(path.kbId)
    }
  ],
  [
    'GET',
    '/graph/knowledge-bases/:kbId/entities',
    ({ path, query, token }) => {
      findKb(path.kbId, token)
      const type = String(query.type ?? '')
      const keyword = String(query.keyword ?? '')
      const page = Math.max(Number(query.page ?? 1) || 1, 1)
      const size = Math.min(Math.max(Number(query.size ?? 50) || 50, 1), 500)
      // 过滤在"数据层"做，再切页 —— 与真后端一致：total 是满足条件的总数
      const all = entityGraphSample(path.kbId).nodes.filter(
        (n) =>
          (!type || n.type === type) && (!keyword || n.name.includes(keyword))
      )
      // 「出处」：真实后端给的是最早那次提及落在哪一篇。mock 里给一份固定的对照，
      // 每 3 个留一个「—」（演示"只来自规则层、没落进任何分段"的那种）
      const withSource = all.map((n, i) => ({
        ...n,
        firstDocumentId: i % 3 === 2 ? null : `mock-doc-${i}`,
        firstDocumentName: i % 3 === 2 ? null : `法规材料-${i + 1}.md`
      }))
      return {
        list: withSource.slice((page - 1) * size, page * size),
        total: withSource.length,
        page,
        size
      }
    }
  ],
  [
    'POST',
    '/graph/knowledge-bases/:kbId/entities/:entityId/review',
    ({ path, body, token }) => {
      findKb(path.kbId, token, PERM.knowledgeManage)
      const verdict = (body as { verdict?: string })?.verdict
      if (!['APPROVED', 'REJECTED', 'RENAMED'].includes(verdict ?? '')) {
        throw new ApiError(ErrorCode.BAD_REQUEST, 'review 要给出 APPROVED / REJECTED / RENAMED')
      }
      // mock 不做真事：裁决的结果不落库，刷新页面还是原来那几条
      return null
    }
  ],
  [
    'GET',
    '/graph/knowledge-bases/:kbId/entity-graph/issues',
    ({ path, token }) => {
      findKb(path.kbId, token)
      const issues = [
        {
          code: 'E4',
          reason: '短名是长名的一部分，且多出来的那截以动词开头',
          entityId: 'mock-issue-1',
          type: 'ORG',
          name: '地卫生行政部'
        },
        {
          code: 'E4',
          reason: '短名是长名的一部分，且多出来的那截以动词开头',
          entityId: 'mock-issue-2',
          type: 'ORG',
          name: '者合计持有公司'
        },
        {
          code: 'E1',
          reason: '名字里含动词或功能词，几乎一定是被正则整段圈进来的',
          entityId: 'mock-issue-3',
          type: 'ORG',
          name: '履行完企业内部'
        },
        {
          code: 'E3',
          reason: '剥掉机构后缀后剩下的是一个动词',
          entityId: 'mock-issue-4',
          type: 'ORG',
          name: '明确公司'
        },
        {
          code: 'E4',
          reason: '短名是长名的一部分，且多出来的那截以动词开头',
          entityId: 'mock-issue-5',
          type: 'ORG',
          name: '时修改国有全资公司'
        }
      ]
      return { entityCount: 913, relationCount: 24, issues }
    }
  ],
  [
    'GET',
    '/graph/knowledge-bases/:kbId/entity-graph/runs',
    ({ path, token }) => {
      findKb(path.kbId, token)
      return [
        {
          id: 'mock-run-1',
          kbId: path.kbId,
          status: 'ACTIVE',
          trigger: 'REBUILD',
          extractorVersion: '0.9.9',
          documentCount: 21,
          segmentCount: 457,
          entityCount: 913,
          relationCount: 24,
          issueCount: 13,
          startedAt: '2026-11-29T05:10:00Z',
          finishedAt: '2026-11-29T05:16:00Z',
          error: null
        },
        {
          id: 'mock-run-0',
          kbId: path.kbId,
          status: 'RETIRED',
          trigger: 'LEGACY',
          extractorVersion: null,
          documentCount: 21,
          segmentCount: 457,
          entityCount: 765,
          relationCount: 18,
          issueCount: 0,
          startedAt: '2026-11-28T20:00:00Z',
          finishedAt: null,
          error: null
        }
      ]
    }
  ],
  [
    'POST',
    '/graph/knowledge-bases/:kbId/entity-graph/rebuild',
    ({ path, token }) => {
      findKb(path.kbId, token, PERM.knowledgeManage)
      rebuildStartedAt = Date.now()
      return { runId: 'mock-rebuild-1' }
    }
  ],
  [
    'GET',
    '/graph/knowledge-bases/:kbId/entity-graph/rebuild/:runId',
    ({ path, token }) => {
      findKb(path.kbId, token)
      // 3 秒跑完：够页面走一轮轮询，又不至于让人干等
      const done = Date.now() - rebuildStartedAt > 3000
      return {
        id: path.runId,
        kbId: path.kbId,
        status: done ? 'ACTIVE' : 'RUNNING',
        trigger: 'REBUILD',
        extractorVersion: '0.9.9',
        documentCount: done ? 21 : 12,
        segmentCount: done ? 457 : 260,
        entityCount: done ? 913 : 520,
        relationCount: done ? 24 : 11,
        issueCount: done ? 13 : 0,
        startedAt: new Date(rebuildStartedAt).toISOString(),
        finishedAt: done ? new Date().toISOString() : null,
        error: null
      }
    }
  ],
  [
    'GET',
    '/graph/knowledge-bases/:kbId/relations',
    ({ path, query, token }) => {
      findKb(path.kbId, token)
      const page = Math.max(Number(query.page ?? 1) || 1, 1)
      const size = Math.min(Math.max(Number(query.size ?? 50) || 50, 1), 500)
      const all = relationRowsOf(path.kbId)
      return {
        list: all.slice((page - 1) * size, page * size),
        total: all.length,
        page,
        size
      }
    }
  ],
  [
    'GET',
    '/knowledge-bases/:kbId/entity-dictionary',
    ({ path, token }) => {
      findKb(path.kbId, token)
      // 直接写字面量而不是 return dictionaryOf(...)：check_mock_endpoints 靠解析返回表达式
      // 判断"这个端点有没有造数据"，转一手函数它认不出，会把这里记成"跳过"。
      const dict = dictionaryOf(path.kbId)
      return {
        orgSuffixes: dict.orgSuffixes,
        orgNames: dict.orgNames,
        personTitles: dict.personTitles,
        personNames: dict.personNames,
        relationMarks: dict.relationMarks
      }
    }
  ],
  [
    'PUT',
    '/knowledge-bases/:kbId/entity-dictionary',
    ({ path, body, token }) => {
      findKb(path.kbId, token)
      const input = (body ?? {}) as Partial<EntityDictionary>
      const current = dictionaryOf(path.kbId)
      const next: EntityDictionary = {
        orgSuffixes: input.orgSuffixes ?? current.orgSuffixes,
        orgNames: input.orgNames ?? current.orgNames,
        personTitles: input.personTitles ?? current.personTitles,
        personNames: input.personNames ?? current.personNames,
        relationMarks: input.relationMarks ?? current.relationMarks
      }
      dictionaryByKb.set(path.kbId, next)
      return next
    }
  ]
]
