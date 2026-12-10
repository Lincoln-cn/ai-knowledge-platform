/**
 * 函数库（0.19.0 · C3）。
 *
 * ★ 函数是“用户脚本作为工具”：模型看到 `fn_<name>`，执行在无网络、只读、无会话工作区挂载的容器里。
 *   管理面只给 `system:manage`；应用绑定函数仍走普通工具绑定。
 */
import { request } from '@/lib/http'

export interface FunctionDefinition {
  id: string
  name: string
  displayName: string
  description: string
  parameters: Record<string, unknown>
  code: string
  timeoutMs: number
  enabled: boolean
  createdAt: string
  updatedAt: string
}

export interface FunctionDraft {
  name: string
  displayName: string
  description: string
  parameters: Record<string, unknown>
  code: string
  timeoutMs: number
  enabled: boolean
}

export const listFunctions = () =>
  request<FunctionDefinition[]>({ method: 'GET', url: '/function-library' })

export const createFunction = (body: FunctionDraft) =>
  request<FunctionDefinition>({ method: 'POST', url: '/function-library', body })

export const updateFunction = (id: string, body: FunctionDraft) =>
  request<FunctionDefinition>({ method: 'PUT', url: '/function-library/:id', path: { id }, body })

export const deleteFunction = (id: string) =>
  request<void>({ method: 'DELETE', url: '/function-library/:id', path: { id } })
