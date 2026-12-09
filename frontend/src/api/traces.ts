import { request } from '@/lib/http'

/**
 * 一次请求的链路账（C6）。
 *
 * ★ 这是**排查材料**，不是产品指标：它回答“这一轮为什么慢 / 为什么没引用”，
 * 所以字段按“出了什么事 + 花了多久”组织，不按业务报表组织。
 */

export interface TraceSummary {
  traceId: string
  conversationId: string | null
  appId: string | null
  messageId: string | null
  question: string
  status: string
  totalMs: number | null
  promptTokens: number | null
  completionTokens: number | null
  startedAt: string
  finishedAt: string | null
  spanCount: number
}

export interface TraceSpan {
  seq: number
  kind: string
  name: string
  status: string
  durationMs: number
  detail: Record<string, unknown>
  startedAt: string
}

export interface TraceDetail {
  summary: TraceSummary
  spans: TraceSpan[]
}

/** 列表按开始时间倒序；traceId / conversationId 都可空。 */
export const listTraces = (params: {
  traceId?: string
  conversationId?: string
  limit?: number
} = {}) =>
  request<TraceSummary[]>({
    method: 'GET',
    url: '/traces',
    query: params,
  })

/** 单条链路 + 全部段。 */
export const getTrace = (traceId: string) =>
  request<TraceDetail>({
    method: 'GET',
    url: `/traces/${encodeURIComponent(traceId)}`,
  })
