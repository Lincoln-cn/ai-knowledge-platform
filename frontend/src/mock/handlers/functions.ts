import { ApiError, ErrorCode } from '@/api/types'
import type { FunctionDefinition, FunctionDraft } from '@/api/functionLibrary'
import { PERM } from '@/constants/permissions'
import type { MockRoute } from '../dispatch'
import { currentSubjects } from '../policy'

/**
 * 函数库（0.19.0 · C3）的 mock。
 *
 * ★ 默认空表，不预置“示例函数”：函数代码是会被平台执行的，预置一条会让人误以为
 *   平台自带某个能力；真实部署的第一条函数必须由管理员自己写。
 */
const rows: FunctionDefinition[] = []

function requireManage(token: string): void {
  if (currentSubjects(token).permissions.has(PERM.systemManage)) return
  throw new ApiError(ErrorCode.FORBIDDEN, '需要「系统管理」权限')
}

function find(id: string): FunctionDefinition {
  const row = rows.find((item) => item.id === id)
  if (!row) throw new ApiError(ErrorCode.NOT_FOUND, '函数不存在')
  return row
}

function validate(body: FunctionDraft): void {
  if (!/^[a-z][a-z0-9_]{1,47}$/.test(body.name)) {
    throw new ApiError(ErrorCode.BAD_REQUEST, '函数标识不合法')
  }
  if (!body.displayName.trim() || !body.description.trim()) {
    throw new ApiError(ErrorCode.BAD_REQUEST, '显示名与说明不能为空')
  }
  if (!body.parameters || body.parameters.type !== 'object') {
    throw new ApiError(ErrorCode.BAD_REQUEST, '参数 Schema 的根类型必须是 object')
  }
  if (body.timeoutMs < 1000 || body.timeoutMs > 30000) {
    throw new ApiError(ErrorCode.BAD_REQUEST, '超时必须在 1–30 秒之间')
  }
  if (!body.code.trim()) throw new ApiError(ErrorCode.BAD_REQUEST, '函数代码不能为空')
}

export const functionLibraryRoutes: MockRoute[] = [
  ['GET', '/function-library', ({ token }) => {
    requireManage(token)
    return [...rows].sort((a, b) => a.name.localeCompare(b.name))
  }],

  ['POST', '/function-library', ({ body, token }) => {
    requireManage(token)
    const input = body as FunctionDraft
    validate(input)
    if (rows.some((row) => row.name === input.name)) {
      throw new ApiError(ErrorCode.CONFLICT, '函数标识已被占用')
    }
    const row: FunctionDefinition = {
      ...input,
      id: crypto.randomUUID(),
      createdAt: new Date().toISOString(),
      updatedAt: new Date().toISOString()
    }
    rows.push(row)
    return row
  }],

  ['PUT', '/function-library/:id', ({ body, path, token }) => {
    requireManage(token)
    const input = body as FunctionDraft
    validate(input)
    const row = find(path.id)
    if (rows.some((other) => other.id !== row.id && other.name === input.name)) {
      throw new ApiError(ErrorCode.CONFLICT, '函数标识已被占用')
    }
    Object.assign(row, input, { updatedAt: new Date().toISOString() })
    return {
      id: row.id,
      name: row.name,
      displayName: row.displayName,
      description: row.description,
      parameters: row.parameters,
      code: row.code,
      timeoutMs: row.timeoutMs,
      enabled: row.enabled,
      createdAt: row.createdAt,
      updatedAt: row.updatedAt
    }
  }],

  ['DELETE', '/function-library/:id', ({ path, token }) => {
    requireManage(token)
    const index = rows.findIndex((row) => row.id === path.id)
    if (index < 0) throw new ApiError(ErrorCode.NOT_FOUND, '函数不存在')
    rows.splice(index, 1)
    return null
  }]
]
