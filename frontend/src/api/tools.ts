/**
 * 工具登记表的管理面契约（0.13.0 · D4）。
 *
 * ★ 开关就是 `tk_tool.enabled`：停用后 `DevToolRegistry` 下一轮不再放出它，
 *   没有第二张"工具开关表"——两个答案比没有开关更糟。
 */
import { request } from '@/lib/http'

export interface ToolEntry {
  id: string
  /** 稳定标识，与执行器 name 对齐（python / echo / graph_neighbors）。 */
  code: string
  name: string
  description: string
  enabled: boolean
}

/** 全部登记项（含已停用的——管理端要能看到并重新打开）。 */
export const listRegisteredTools = () =>
  request<ToolEntry[]>({ method: 'GET', url: '/tool-registry/tools' })

/** 开 / 关一项工具。停用不重启：注册表每次读登记表。 */
export const setRegisteredToolEnabled = (code: string, enabled: boolean) =>
  request<ToolEntry>({
    method: 'PUT',
    url: '/tool-registry/tools/:code/enabled',
    path: { code },
    body: { enabled },
  })

/**
 * 工具包（0.13.x · 1.1）。
 *
 * ★ 包只是编辑期的便利：应用选包后，包内工具在落库时展开成单个工具名，
 *   运行时仍按 `tk_tool` ∩ 工具名判定；删包不影响已引用它的应用。
 */
export interface ToolBundle {
  id: string
  code: string
  name: string
  description: string
  toolCodes: string[]
  /** 被多少个应用引用（只作提示，不是权限来源）。 */
  refCount: number
  /** 被多少个角色提示词引用（0.13.2 加；老后端没有时按 0）。 */
  promptRefCount?: number
}

export const listToolBundles = () =>
  request<ToolBundle[]>({ method: 'GET', url: '/tool-registry/bundles' })

export const createToolBundle = (body: {
  code: string
  name: string
  description: string
  toolCodes: string[]
}) => request<ToolBundle>({ method: 'POST', url: '/tool-registry/bundles', body })

export const updateToolBundle = (
  id: string,
  body: { name: string; description: string; toolCodes: string[] },
) =>
  request<ToolBundle>({
    method: 'PUT',
    url: '/tool-registry/bundles/:id',
    path: { id },
    body,
  })

export const deleteToolBundle = (id: string) =>
  request<void>({ method: 'DELETE', url: '/tool-registry/bundles/:id', path: { id } })
