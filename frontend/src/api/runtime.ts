/**
 * 运行时状态契约（0.10.x · S6）：工具调用与产物的只读读数。
 *
 * ★ 与业务链路无关：它回答"跑过什么"，不触发任何执行。权限用运营看板（`dashboard:view`），
 *   因为它是运营读数；工具正文与产物内容另受归属校验（产物下载按会话）。
 */
import { request } from '@/lib/http'
import { API_PREFIX, USE_MOCK } from '@/config/env'
import { getToken } from '@/lib/token'

export interface ToolRuntimeSummary {
  total: number
  succeeded: number
  failed: number
  running: number
  artifacts: number
}

export interface ToolInvocationRow {
  id: string
  conversationId: string
  toolName: string
  status: string
  resultText: string | null
  errorCode: string | null
  durationMs: number | null
  startedAt: string
}

export interface ArtifactRow {
  id: string
  conversationId: string
  name: string
  mediaType: string
  sizeBytes: number
  createdAt: string
}

export interface RuntimeTask {
  id: string
  conversationId: string
  goal: string
  status: string
  stepCount: number
  /** 这一任务累计的工具调用条数（一步可调多次；与 stepCount 不是一回事）。 */
  toolCalls: number
  planSteps: number
  createdAt: string
}

export interface RuntimeAudit {
  id: string
  action: string
  resourceType: string
  resourceId: string
  actorName: string | null
  /** 明细原始 JSON（页面只展示，不解析——解析口径变了不该让页面跟着变）。 */
  detail: string | null
  createdAt: string
}

export interface RuntimeView {
  /** 这一页看的天数（0.13.0 · D3：app.runtime.retention-days）。只决定读数窗口，不是数据保留策略 */
  retentionDays: number
  summary: ToolRuntimeSummary
  invocations: ToolInvocationRow[]
  artifacts: ArtifactRow[]
  /** 智能体任务（0.11.0 · A5）：它说"这一轮在完成什么"，工具说"为了它调用了什么" */
  tasks: RuntimeTask[]
  /** 与工具/产物相关的审计（0.13.0 · D2 第四段）：只含 tool.invoke 与 artifact.download */
  audits: RuntimeAudit[]
}

/** 汇总 + 最近调用 + 最近产物 + 最近任务（一次读全，`limit` 由后端夹到 1–200）。 */
export const loadRuntime = (limit = 50) =>
  request<RuntimeView>({ method: 'GET', url: '/ops/runtime', query: { limit } })

/**
 * 下载产物。
 *
 * ★ 与投诉附件同一口径：不能把路径丢给 `<a href>`（不带 Authorization 会 401），
 *   必须 fetch 取字节再交给调用方生成 object URL。
 */
export async function downloadArtifact(
  artifact: ArtifactRow
): Promise<{ blob: Blob; fileName: string }> {
  if (USE_MOCK) {
    return {
      blob: new Blob([`（mock 模式）产物「${artifact.name}」的字节只在真实后端里。`], {
        type: 'text/plain;charset=utf-8'
      }),
      fileName: `${artifact.name}.mock.txt`
    }
  }
  const token = getToken()
  const response = await fetch(
    `${API_PREFIX}/conversations/${artifact.conversationId}/artifacts/${artifact.id}`,
    { headers: token ? { Authorization: `Bearer ${token}` } : undefined }
  )
  if (!response.ok) {
    throw new Error(`下载失败（${response.status}）：${response.statusText || '未知原因'}`)
  }
  return { blob: await response.blob(), fileName: artifact.name }
}
