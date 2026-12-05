import { ApiError, ErrorCode } from '@/api/types'
import type { Assistant, AssistantPromptTool, AssistantToolsView } from '@/api/assistants'
import type { ToolBundle } from '@/api/tools'
import { PERM } from '@/constants/permissions'
import type { MockRoute } from '../dispatch'
import { assistants } from '../fixtures/assistants'
import { promptConfigs } from '../fixtures/prompts'
import { assistantToolBindings, registeredTools, toolBundles } from '../fixtures/tools'
import { currentSubjects } from '../policy'

/**
 * 工具域的 mock。
 *
 * 与后端三处保持同一套口径：
 *  - 读工具/包 = `system:manage` **或** `assistant:view`（应用配置与角色提示词的编辑者要能挑）；
 *    写（启停、建改删包）= 仍要 `system:manage`。
 *  - 应用工具视图分两层：`bound` 是直接绑定，`promptTools` 是选用的角色提示词带入；
 *    运行期 `effective = bound ∪ promptTools`。
 *  - 保存时包展开成单个工具名；包本身只用于回显与引用计数，不是权限来源。
 */
const can = (token: string, action: string) => currentSubjects(token).permissions.has(action)

const requireRead = (token: string) => {
  if (!can(token, PERM.systemManage) && !can(token, PERM.assistantView)) {
    throw new ApiError(
      ErrorCode.FORBIDDEN,
      '没有查看工具的权限（需要 assistant:view 或 system:manage）',
      '请联系管理员为你的角色勾选该权限点'
    )
  }
}

const requireSystem = (token: string) => {
  if (!can(token, PERM.systemManage)) {
    throw new ApiError(
      ErrorCode.FORBIDDEN,
      '没有维护工具的权限（需要 system:manage）',
      '请联系管理员为你的角色勾选该权限点'
    )
  }
}

const requireAssistantEdit = (token: string) => {
  if (!can(token, PERM.assistantEdit)) {
    throw new ApiError(
      ErrorCode.FORBIDDEN,
      '没有配置应用的权限（需要 assistant:edit）',
      '请联系管理员为你的角色勾选该权限点'
    )
  }
}

const unique = (values: string[]) => [...new Set(values)]

const expandBundles = (ids: string[]): string[] => {
  const wanted = new Set(ids)
  return unique(toolBundles.filter((b) => wanted.has(b.id)).flatMap((b) => b.toolCodes))
}

const assertToolsUsable = (codes: string[]) => {
  const known = new Map(registeredTools.map((t) => [t.code, t]))
  const bad = unique(codes).filter((code) => !known.get(code)?.enabled)
  if (bad.length) {
    throw new ApiError(
      ErrorCode.BAD_REQUEST,
      `这些工具不存在或已停用：${bad.join('、')}`,
      '刷新工具列表后重试'
    )
  }
}

const assertBundlesExist = (ids: string[]) => {
  const known = new Set(toolBundles.map((b) => b.id))
  const bad = unique(ids).filter((id) => !known.has(id))
  if (bad.length) {
    throw new ApiError(ErrorCode.BAD_REQUEST, `这些工具包不存在：${bad.join('、')}`, '刷新工具列表后重试')
  }
}

const bindingOf = (assistantId: string) =>
  (assistantToolBindings[assistantId] ??= { codes: [], bundleIds: [] })

const bundleView = (bundle: ToolBundle): ToolBundle => ({
  ...bundle,
  refCount: Object.values(assistantToolBindings).filter((b) => b.bundleIds.includes(bundle.id)).length,
  promptRefCount: promptConfigs.filter((p) => (p.bundleIds ?? []).includes(bundle.id)).length
})

const directCodes = (assistantId: string): string[] => {
  const binding = bindingOf(assistantId)
  return unique([...binding.codes, ...expandBundles(binding.bundleIds)])
}

/** 选用的 ROLE 提示词带入的工具（与后端 `AssistantToolService#promptTools` 同口径）。 */
const promptToolsOf = (assistant: Assistant): AssistantPromptTool[] => {
  const rows: AssistantPromptTool[] = []
  for (const promptId of assistant.promptIds ?? []) {
    const prompt = promptConfigs.find((p) => p.id === promptId && p.kind === 'ROLE')
    if (!prompt) continue
    const codes = unique([...(prompt.toolCodes ?? []), ...expandBundles(prompt.bundleIds ?? [])])
    for (const code of codes) {
      const tool = registeredTools.find((t) => t.code === code && t.enabled)
      if (tool) {
        rows.push({ code: tool.code, name: tool.name, promptId: prompt.id, promptName: prompt.roleName })
      }
    }
  }
  return rows
}

const toolsViewOf = (assistant: Assistant): AssistantToolsView => {
  const bound = directCodes(assistant.id)
  const promptTools = promptToolsOf(assistant)
  return {
    available: registeredTools.map((t) => ({ ...t, bound: bound.includes(t.code) })),
    bound,
    bundles: toolBundles.map(bundleView),
    boundBundleIds: [...bindingOf(assistant.id).bundleIds],
    promptTools,
    effective: unique([...bound, ...promptTools.map((t) => t.code)])
  }
}

const findAssistant = (id: string): Assistant => {
  const assistant = assistants.find((a) => a.id === id)
  if (!assistant) throw new ApiError(ErrorCode.NOT_FOUND, '应用不存在')
  return assistant
}

const findBundle = (id: string): ToolBundle => {
  const bundle = toolBundles.find((b) => b.id === id)
  if (!bundle) throw new ApiError(ErrorCode.NOT_FOUND, '工具包不存在')
  return bundle
}

/** 建包/改包的工具清单：只允许启用中的工具（与后端 `requireTools` 同口径）。 */
const toolCodesOfBody = (body: { toolCodes?: unknown }): string[] => {
  const codes = Array.isArray(body.toolCodes) ? body.toolCodes.map(String) : []
  assertToolsUsable(codes)
  return unique(codes)
}

export const toolRoutes: MockRoute[] = [
  [
    'GET',
    '/tool-registry/tools',
    ({ token }) => {
      requireRead(token)
      return registeredTools
    }
  ],
  [
    'PUT',
    '/tool-registry/tools/:code/enabled',
    ({ path, body, token }) => {
      requireSystem(token)
      const enabled = (body as { enabled?: unknown } | null)?.enabled
      if (typeof enabled !== 'boolean') {
        throw new ApiError(ErrorCode.BAD_REQUEST, '缺少 enabled', 'body 形如 {enabled: true}')
      }
      const tool = registeredTools.find((t) => t.code === path.code)
      if (!tool) throw new ApiError(ErrorCode.NOT_FOUND, '没有这项工具')
      tool.enabled = enabled
      return tool
    }
  ],
  [
    'GET',
    '/tool-registry/bundles',
    ({ token }) => {
      requireRead(token)
      return toolBundles.map(bundleView)
    }
  ],
  [
    'POST',
    '/tool-registry/bundles',
    ({ body, token }) => {
      requireSystem(token)
      const input = body as { code?: string; name?: string; description?: string; toolCodes?: unknown }
      const code = input.code?.trim()
      const name = input.name?.trim()
      if (!code || !name) throw new ApiError(ErrorCode.BAD_REQUEST, '包标识与包名都不能为空')
      if (toolBundles.some((b) => b.code === code)) {
        throw new ApiError(ErrorCode.BAD_REQUEST, `包标识「${code}」已存在`)
      }
      const created: ToolBundle = {
        id: `tb-${Date.now()}`,
        code,
        name,
        description: input.description?.trim() ?? '',
        toolCodes: toolCodesOfBody(input),
        refCount: 0,
        promptRefCount: 0
      }
      toolBundles.push(created)
      const view = bundleView(created)
      // ★ 显式字面量而非 `bundleView(created)`：`check_mock_endpoints.py` 要能从
      //   return 表达式里读出键集合，函数调用会被记成「判不了」而进跳过基线。
      return {
        id: view.id,
        code: view.code,
        name: view.name,
        description: view.description,
        toolCodes: view.toolCodes,
        refCount: view.refCount,
        promptRefCount: view.promptRefCount
      }
    }
  ],
  [
    'PUT',
    '/tool-registry/bundles/:id',
    ({ path, body, token }) => {
      requireSystem(token)
      const bundle = findBundle(path.id)
      const input = body as { name?: string; description?: string; toolCodes?: unknown }
      if (!input.name?.trim()) throw new ApiError(ErrorCode.BAD_REQUEST, '包名不能为空')
      bundle.name = input.name.trim()
      bundle.description = input.description?.trim() ?? ''
      bundle.toolCodes = toolCodesOfBody(input)
      const view = bundleView(bundle)
      return {
        id: view.id,
        code: view.code,
        name: view.name,
        description: view.description,
        toolCodes: view.toolCodes,
        refCount: view.refCount,
        promptRefCount: view.promptRefCount
      }
    }
  ],
  [
    'DELETE',
    '/tool-registry/bundles/:id',
    ({ path, token }) => {
      requireSystem(token)
      findBundle(path.id)
      const index = toolBundles.findIndex((b) => b.id === path.id)
      toolBundles.splice(index, 1)
      // ★ 与后端同语义：删包不删已展开的工具名，只把"选过这个包"的回显去掉。
      for (const binding of Object.values(assistantToolBindings)) {
        binding.bundleIds = binding.bundleIds.filter((id) => id !== path.id)
      }
      for (const prompt of promptConfigs) {
        prompt.bundleIds = (prompt.bundleIds ?? []).filter((id) => id !== path.id)
      }
      return null
    }
  ],
  [
    'GET',
    '/assistants/:id/tools',
    ({ path, token }) => {
      requireRead(token)
      return toolsViewOf(findAssistant(path.id))
    }
  ],
  [
    'PUT',
    '/assistants/:id/tools',
    ({ path, body, token }) => {
      requireAssistantEdit(token)
      const assistant = findAssistant(path.id)
      const input = body as { codes?: unknown; bundleIds?: unknown }
      const rawCodes = Array.isArray(input.codes) ? input.codes.map(String) : []
      const bundleIds = unique(Array.isArray(input.bundleIds) ? input.bundleIds.map(String) : [])
      assertBundlesExist(bundleIds)
      const codes = unique([...rawCodes, ...expandBundles(bundleIds)])
      assertToolsUsable(codes)
      assistantToolBindings[assistant.id] = { codes, bundleIds }
      return toolsViewOf(assistant)
    }
  ]
]
