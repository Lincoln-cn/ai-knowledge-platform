import type { ToolBundle, ToolEntry } from '@/api/tools'

/**
 * 工具域的 mock 数据。
 *
 * ★ 与真栈的种子对齐（`toolkit/V131__tool_binding.sql` / `V151__tool_bundle.sql`）：
 * 四个登记工具 + 三个包，页面初次打开就能演示「选包 → 展开成单个工具名」。
 * ★ 这里**故意**保留一条应用直接绑定（as1 → python）与一条提示词带入（pc1 → echo），
 * 让「运行期 = 直接绑定 ∪ 提示词带入」在 mock 下也看得见，不是只有真栈才有的行为。
 */
export const registeredTools: ToolEntry[] = [
  {
    id: 'tool-echo',
    code: 'echo',
    name: '回显',
    description: '把输入原样返回，用来验证工具链路是否打通',
    enabled: true
  },
  {
    id: 'tool-graph',
    code: 'graph_neighbors',
    name: '图谱邻居查询',
    description: '查实体的邻居与路径（只读）',
    enabled: true
  },
  {
    id: 'tool-python',
    code: 'python',
    name: 'Python 执行',
    description: '在一次性容器里执行一段 Python 脚本并回传输出与产物',
    enabled: true
  },
  {
    id: 'tool-slow',
    code: 'slow',
    name: '慢工具',
    description: '故意睡一会儿再返回，用来验证超时与停止',
    enabled: true
  }
]

/** 引用数（refCount / promptRefCount）由 handler 按当前绑定实时算，fixture 里只放静态形状。 */
export const toolBundles: ToolBundle[] = [
  {
    id: 'tb-graph',
    code: 'graph',
    name: '图谱查询',
    description: '查实体的邻居与路径（只读）',
    toolCodes: ['graph_neighbors'],
    refCount: 0,
    promptRefCount: 0
  },
  {
    id: 'tb-basic-ops',
    code: 'basic-ops',
    name: '基础运维',
    description: '回显、慢工具、Python 执行三件内置开发工具',
    toolCodes: ['echo', 'slow', 'python'],
    refCount: 0,
    promptRefCount: 0
  },
  {
    id: 'tb-ops-basic',
    code: 'ops-basic',
    name: '运维基础',
    description: '',
    toolCodes: ['echo', 'python'],
    refCount: 0,
    promptRefCount: 0
  }
]

/**
 * 应用**直接**绑定层（`as_assistant_tool` 的 mock 投影）。
 *
 * ★ 与 `as_assistant_tool` 同语义：保存时包已展开成单个工具名；`bundleIds` 只用于回显。
 */
export const assistantToolBindings: Record<string, { codes: string[]; bundleIds: string[] }> = {
  as1: { codes: ['python'], bundleIds: [] },
  as2: { codes: ['echo', 'python'], bundleIds: [] },
  as3: { codes: [], bundleIds: [] }
}
