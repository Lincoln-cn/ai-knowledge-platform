import { ApiError, ErrorCode } from '@/api/types'
import type { TraceDetail, TraceSpan, TraceSummary } from '@/api/traces'
import { PERM } from '@/constants/permissions'
import type { MockRoute } from '../dispatch'
import { currentSubjects } from '../policy'

/**
 * 请求链路（C6）的 mock。
 *
 * ★ 这里刻意放两条“已经收口”的样例，而不是返回空数组：
 *   页面在 mock 模式下也要能看见时间线长什么样，否则“没有数据”会被误当成页面没做。
 */
const summaries: TraceSummary[] = [
  {
    traceId: 'trace_mock_1',
    conversationId: 'conv_mock_1',
    appId: 'app_mock_1',
    messageId: 'msg_mock_1',
    question: '差旅住宿标准是多少？',
    status: 'COMPLETED',
    totalMs: 1830,
    promptTokens: 812,
    completionTokens: 96,
    startedAt: new Date(Date.now() - 120_000).toISOString(),
    finishedAt: new Date(Date.now() - 118_170).toISOString(),
    spanCount: 4
  },
  {
    traceId: 'trace_mock_2',
    conversationId: 'conv_mock_2',
    appId: 'app_mock_1',
    messageId: 'msg_mock_2',
    question: '帮我总结一下这份合同的风险',
    status: 'FAILED',
    totalMs: 6120,
    promptTokens: 4021,
    completionTokens: 0,
    startedAt: new Date(Date.now() - 3600_000).toISOString(),
    finishedAt: new Date(Date.now() - 3593_880).toISOString(),
    spanCount: 2
  }
]

const spans: Record<string, TraceSpan[]> = {
  trace_mock_1: [
    {
      seq: 1,
      kind: 'RETRIEVAL',
      name: 'total',
      status: 'OK',
      durationMs: 420,
      detail: { hits: 2, stages: 2 },
      startedAt: new Date(Date.now() - 120_000).toISOString()
    },
    {
      seq: 2,
      kind: 'RETRIEVAL',
      name: 'vector',
      status: 'OK',
      durationMs: 260,
      detail: { count: 2 },
      startedAt: new Date(Date.now() - 119_800).toISOString()
    },
    {
      seq: 3,
      kind: 'LLM',
      name: 'round-1',
      status: 'OK',
      durationMs: 1350,
      detail: { promptTokens: 812, completionTokens: 96 },
      startedAt: new Date(Date.now() - 119_500).toISOString()
    },
    {
      seq: 4,
      kind: 'TOOL',
      name: 'echo',
      status: 'OK',
      durationMs: 12,
      detail: { callId: 'call_mock_1' },
      startedAt: new Date(Date.now() - 118_200).toISOString()
    }
  ],
  trace_mock_2: [
    {
      seq: 1,
      kind: 'RETRIEVAL',
      name: 'total',
      status: 'OK',
      durationMs: 510,
      detail: { hits: 0 },
      startedAt: new Date(Date.now() - 3600_000).toISOString()
    },
    {
      seq: 2,
      kind: 'LLM',
      name: 'round-1',
      status: 'TIMEOUT',
      durationMs: 5600,
      detail: { error: '上游在 60s 内没有返回首字' },
      startedAt: new Date(Date.now() - 3599_400).toISOString()
    }
  ]
}

function requireView(token: string): void {
  if (currentSubjects(token).permissions.has(PERM.auditView)) return
  throw new ApiError(ErrorCode.FORBIDDEN, '没有查看请求链路的权限（需要审计查看）')
}

export default [
  [
    'GET',
    '/traces',
    ({ query, token }) => {
      requireView(token)
      const traceId = typeof query.traceId === 'string' ? query.traceId : ''
      const conversationId =
        typeof query.conversationId === 'string' ? query.conversationId : ''
      const limitRaw = Number(query.limit ?? 50)
      const limit = Number.isFinite(limitRaw) ? Math.min(Math.max(limitRaw, 1), 50) : 50
      return summaries
        .filter((row) => (traceId ? row.traceId === traceId : true))
        .filter((row) => (conversationId ? row.conversationId === conversationId : true))
        .slice(0, limit)
    }
  ],
  [
    'GET',
    '/traces/:traceId',
    ({ path, token }) => {
      requireView(token)
      const summary = summaries.find((row) => row.traceId === path.traceId)
      if (!summary) throw new ApiError(404, '没有这条请求链路（可能已过 30 天保留期）')
      const detail: TraceDetail = { summary, spans: spans[summary.traceId] ?? [] }
      return detail
    }
  ]
] satisfies MockRoute[]
