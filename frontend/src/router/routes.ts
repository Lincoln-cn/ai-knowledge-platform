import type { RouteRecordRaw } from 'vue-router'
import type { DataScope } from '@/api/types'
import type { PermissionCode } from '@/constants/permissions'

/**
 * 路由元信息的类型声明。
 *
 * `permission` 是**路由级门禁**的唯一声明点：守卫拦不拦、侧栏显不显，都只读它。
 * 不给 `NavItem` 另加一个权限字段 —— 那样同一个权限就有两处声明，
 * 迟早会出现「菜单看得见、点进去 403」或反过来的漂移。
 *
 * `scopeForms` 是**数据范围**那一维，与 `permission` 同源同上口径（07 §5/§6）：
 * 声明「本模块在哪些数据范围下**有页面形态**」，未声明 = 任何范围都有。
 * 它过滤的同样是**入口**，不替代后端的数据可见性判定（07 §3.3 第 2 条）。
 */
declare module 'vue-router' {
  interface RouteMeta {
    title?: string
    /** 免登录（登录页、公开问答页、404） */
    public?: boolean
    /** 访问本路由所需的权限点；不声明 = 登录即可访问 */
    permission?: PermissionCode
    /**
     * 本路由在哪些数据范围下**有形态**（07 §五）。不声明 = 任何范围都有。
     *
     * 为什么不是 `minScope: DataScope`：三档是**集合包含**关系（own ⊂ shared ⊂ all），
     * 而这里要回答的是「这个范围的人，这个页面长什么样」——
     * 知识库对 `own` 与 `all` 有形态，对纯消费者 `shared` 的形态是「不出现」，
     * 一句「最低 own」按包含关系读就是「人人都进」，正好读反。
     * 数组把判据写直白：`['own', 'all']` = 有自己资源的角色与全平台角色都进。
     */
    scopeForms?: DataScope[]
  }
}

/**
 * 顶栏导航 —— 全平台唯一一套（`_shell/Index.vue` 把它渲染成「组按钮 + 下拉」）。
 *
 * ## 分组判据（ROADMAP §11.52.3）
 *
 * **判据 A（逻辑聚合）**：同一组的所有项，必须能被**一句不含「以及」的话**概括。
 * 做不到就说明这一组是拿几个不同的话题硬拼的 —— 用户当然分不清。
 * 反例（2026-11-16 之前的「配置与运营」）= 「模型怎么配**以及**运营怎么看」；
 * 旧「管理」= 「账号、字典、各种设置**以及**只读事实表」。这两组都是"以及"拼出来的。
 *
 * **判据 B（一个对象一个组）**：一个对象只允许一个菜单入口，且必须与它的兄弟同组。
 * 旧布局违反两处：提示词（父路径 `/assistants/*` 却在另一组）、长期记忆（与知识库同一件事的两端）。
 *
 * ## 命名规范（ROADMAP §11.52.4，N1–N6）
 *
 * N1 label 2–4 字（对象用固有词 2–3 字，其余一律 4 字，禁 5 字）
 * N2 纯名词短语；禁「配置/设置」后缀；「管理」只在与兄弟对照时才可用
 * N3 **label 必须与页面 `PageHeader` 的 title 一字不差**（`verify_permissions.py` 有断言）
 * N4 页面 desc 一句话 24–36 字，禁「——」、禁括号、禁指代词、管理页不用第二人称
 * N5 同组图标互不重复
 * N6 desc 只写「管什么 + 一条最易错的约束」，不写设计理由
 */
export interface NavItem {
  path: string
  label: string
  icon: string
}

export interface NavGroup {
  title: string
  items: NavItem[]
}

export const navGroups: NavGroup[] = [
  {
    // 主语：用户直接用起来的东西，以及用出来的数据。
    // 一句概括：从这里开始提问、挑一个已发布的应用开始对话、查看对话沉淀的记忆。
    title: '对话',
    items: [
      { path: '/conversation', label: '对话', icon: 'ChatDotRound' },
      // 应用市场归「对话」而不是「应用」：它的职责是「挑一个已发布的应用开始对话」，
      // 用户动作是使用而不是配置（ROADMAP §11.60.3 的页面 desc 也是这么写的）。
      { path: '/market', label: '应用市场', icon: 'Shop' },
      // 记忆管理是「对话产生的数据」（逐条记忆、画像、分层计数）；
      // 它的**规则**在「模型与检索 → 长期记忆」—— 配置与数据各一页，不再塞进同一个页面
      { path: '/memories', label: '记忆管理', icon: 'Memo' }
    ]
  },
  {
    // 主语：可以被提问的内容资产，以及治理这些资产的工具。
    // 一句概括：内容从哪来、切成什么样、检索能不能命中。
    title: '知识',
    items: [
      { path: '/knowledge', label: '知识库', icon: 'Collection' },
      // 命中测试是知识库的**治理工具**，不是第二个知识库页面：能力早就在（`/knowledge/hittest`），
      // 但只挂在详情页 tab 里 ⇒ 顶栏与 ⌘K 都到不了，外部只能手敲 URL。菜单补上它，
      // 菜单高亮走最长匹配（`_shell/Index.vue:159`），所以进这一页不会与「知识库」同时高亮。
      { path: '/knowledge/hittest', label: '命中测试', icon: 'Aim' },
      // 图谱 2026-12-03 独立成应用模块，也独立成页：它有自己的生命周期（抽取/合并/巡检）
      // 与自己的消费方（检索扩召回、Agent 多跳工具），不再是"某个库的一个 tab"。
      { path: '/graph', label: '图谱', icon: 'Share' }
    ]
  },
  {
    // 主语：把零件组装成一个可发布的应用。
    // 一句概括：应用怎么配、模板怎么复用、提示词从哪来。
    title: '应用',
    items: [
      { path: '/assistants', label: '应用管理', icon: 'Grid' },
      // 应用模板紧挨应用管理：模板是「应用的配置快照」，两者是同一件东西的两个状态
      { path: '/templates', label: '应用模板', icon: 'Files' },
      // 提示词跟着「应用管理」办（父路径就在 /assistants 下），是应用的零件，别再拆到别的组
      { path: '/assistants/prompts', label: '提示词', icon: 'EditPen' }
    ]
  },
  {
    // 主语：回答链路上的一段参数或一台机器。
    // 一句概括：一次回答要经过的每个环节，按链路顺序排 ——
    // 数据从哪出去 → 用哪个模型 → 默认链路怎么跑 → 怎么检索 → 记住什么 → 什么不许问。
    title: '模型与检索',
    items: [
      { path: '/settings/providers', label: '服务商', icon: 'Connection' },
      { path: '/models', label: '模型', icon: 'Cpu' },
      { path: '/settings/chat', label: '通用问答', icon: 'ChatLineRound' },
      // 检索引擎是"怎么算"，通用问答是"要不要查"：开关归链路、旋钮归引擎（§11.52.3）
      { path: '/settings/retrieval', label: '检索引擎', icon: 'Search' },
      // 工具与工具包：包是"应用配置时可一次勾选的平台能力"，与检索引擎同属"平台能力配置"，
      // 不放进「知识」（知识组是资料与检索）。
      { path: '/settings/tools', label: '工具与工具包', icon: 'SetUp' },
      { path: '/settings/memory', label: '长期记忆', icon: 'Notebook' },
      // 安全围栏与检索引擎同级：两者的改动都对全平台所有链路的下一次请求生效，
      // 而「通用问答」那条链路可以整条关掉 —— 爆炸半径是组内排序的依据（§11.53.2）。
      { path: '/settings/guard', label: '安全围栏', icon: 'Lock' }
    ]
  },
  {
    // 主语：谁在里面、谁能看到什么。
    // 一句概括：平台里有哪些人、他们怎么组织、他们能碰到的字典值。
    // ★ 基础数据（密级 / 文种 / 提示词类型 / 库分类）不是「人」也不是「权限」，但它是
    //   权限与内容**共用的名词表**，与组织同属「谁 / 什么」的静态清单；单独成 1 项组
    //   会比现在更难找，并进「模型与检索」又和回答链路不搭 ⇒ 留在这里，并把理由写死。
    title: '组织与权限',
    items: [
      // 原名「系统管理」而页面 title 是「账号与权限」—— 菜单名与页面名不一致，
      // 现在统一叫「用户角色」：这页管的就是用户、角色、权限点三件事。
      { path: '/admin', label: '用户角色', icon: 'User' },
      // 组织机构与上面三项不是同类：它是**数据权限的载体**（共享给部门、按部门筛文档）
      { path: '/org', label: '组织机构', icon: 'OfficeBuilding' },
      { path: '/basedata', label: '基础数据', icon: 'Tickets' }
    ]
  },
  {
    // 主语：**业务在跑得怎么样**（`#357`）。按"先看总量、再看质量、再看用户说了什么"排。
    // 一句概括：这一组里的页面都在回答"最近发生了什么、量多少"。
    // ★ 膨胀点：「我的投诉」「投诉待办」现在不进顶栏（挂在「投诉举报」页头，§11.60.3）。
    //   若以后把它们提上来，这一组会到 6 项并混受众 —— 届时应拆成「运营读数」（看板 / 指标）
    //   与「用户声音」（反馈 / 投诉），而不是继续往里塞。
    title: '运营',
    items: [
      { path: '/analytics', label: '运营看板', icon: 'TrendCharts' },
      // 看板是"业务长什么样"，运营指标是"质量与用量"（P50/P95、无引用占比、活跃应用）——
      // 前者面向负责人做判断，后者面向值班的人排查，受众不同所以两页
      { path: '/ops-metrics', label: '运营指标', icon: 'Histogram' },
      // 「工具运行」是"刚才那次工具调用跑成什么样"的只读读数：与运营指标同受众，但回答的是
      // 排查问题而不是质量趋势，所以两页分开
      { path: '/runtime', label: '工具运行', icon: 'Monitor' },
      { path: '/feedback', label: '反馈处理', icon: 'ChatLineSquare' },
      { path: '/complaints', label: '投诉举报', icon: 'Warning' }
    ]
  },
  {
    // 主语：**系统自己留下的痕迹**（`#354`）。按"谁干了什么 → 谁进的门 → 哪里出过事"排。
    // 一句概括：想查"为什么变成这样"时进这一组。
    title: '审计与风险',
    items: [
      // 审计回答"谁动了配置"，拦截回答"谁的问题被挡住了"：前者关心权限，后者关心内容安全，
      // 合规汇报里也是两栏，所以始终是两张表
      { path: '/audit', label: '审计记录', icon: 'Document' },
      // 请求链路是“一次问答内部发生了什么”，与审计“谁改了配置”同属排查材料，
      // 但读的是检索/模型/工具耗时，不是操作留痕 —— 所以单独一页，不塞进审计表。
      { path: '/audit-traces', label: '请求链路', icon: 'Connection' },
      { path: '/guard-hits', label: '拦截记录', icon: 'Filter' },
      // 登录日志是"怎么进的门"，与审计表分开：受众（安全排查）、保留期都不同（V104 注释）
      { path: '/login-logs', label: '登录日志', icon: 'Key' },
      // 错误日志读的是已有的失败事实（回答失败 + 文档解析失败），不新建写入路径
      { path: '/error-logs', label: '错误日志', icon: 'WarningFilled' },
      // 风险提示是"现在有没有毛病"（磁盘/堆/慢回答/失败率）：只读快照，不是告警系统
      { path: '/risk', label: '风险提示', icon: 'Odometer' }
    ]
  },
  {
    // 主语：对外要登记 / 要备查的事。它单独成组而不是并进「审计与风险」：
    // 那些是"系统自己的痕迹"，这一组是"给监管看的东西"，受众完全不同。
    title: '合规',
    items: [
      // ★ 必须满足行首 `{ path: …` 的形状：`verify_permissions.py` 的 nav_group_labels()
      //   按行首匹配抓 label，写成 `items: [{ path: … }]` 会被漏读（本批真踩过）
      { path: '/compliance', label: '合规备案', icon: 'Stamp' }
    ]
  }
]

/**
 * 页面路由自动发现。
 *
 * 每个 `src/pages/<模块>/route.ts` 默认导出一组子路由，这里是唯一的汇总点 ——
 * 新增模块只加文件，不改本文件。这样多个模块可以并行开发而不互相踩同一个注册表。
 */
const discovered = import.meta.glob<{ default: RouteRecordRaw[] }>('../pages/*/route.ts', {
  eager: true
})

const pageRoutes: RouteRecordRaw[] = Object.entries(discovered).flatMap(
  ([, mod]) => mod.default ?? []
)

/**
 * 沉浸布局路由：不挂在 shell 下（无侧栏）。
 *
 * 自动发现只能拿到各模块 route.ts 的 **default** 导出，也就是 shell 子路由；
 * 沉浸页必须在这里显式合并 —— 模块自己挂不上顶层，只能导出、由本文件接纳。
 */
import { immersiveRoutes } from '@/pages/conversation/route'

export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/pages/login/Index.vue'),
    meta: { public: true, title: '登录' }
  },
  ...immersiveRoutes,
  {
    path: '/',
    component: () => import('@/pages/_shell/Index.vue'),
    children: [
      {
        path: '',
        name: 'overview',
        component: () => import('@/pages/overview/Index.vue'),
        meta: { title: '工作台' }
      },
      ...pageRoutes,
      {
        // 404 挂在 shell 内 —— 登录用户敲错 URL 时保留顶栏与一切入口（与 403 同理）
        path: ':pathMatch(.*)*',
        name: 'not-found',
        component: () => import('@/pages/not-found/Index.vue'),
        meta: { title: '页面不存在' }
      }
    ]
  },
  {
    // 未登录时的裸 404（无壳）。守卫在未登录命中 not-found 时重定向到这里
    path: '/404',
    name: 'not-found-public',
    component: () => import('@/pages/not-found/Index.vue'),
    meta: { public: true, title: '页面不存在' }
  }
]
