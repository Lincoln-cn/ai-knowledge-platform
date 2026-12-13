# Agent 能力 · 0.11.0 设计（自主 ReAct + 任务 + 工作区）

> **状态（2026-12-13）**：0.11 的工具循环、子代理、任务留痕与恢复已随 1.0.0 交付。
> 本文保留设计理由；当前可运行行为以代码、`ROADMAP.md` 与 `1.0判据逐条表.md` 为准。
> 文中“下一步/未做”若与 1.0 实现冲突，以 1.0 为准。

> 版本定位：`0.10.x` 是"让工具这件事真实发生一次"（单轮往返、可审计、可回滚）；
> `0.11.0` 是"**让 Agent 跑起来**"——一个目标、多步推进、过程中可停可续。
>
> 本文是 **0.11.0 的实施依据**。0.10.x 的计划与决策记录在 `docs/archive/2026-12-13/Agent能力-0.10.x版本开发计划.md`，
> 本文不重复它已经定下的口径（两阶段流式、审计只写终态、容器内执行、工具命名空间）。

## 版本线（2026-12-03 统一口径，与 `docs/ROADMAP.md` §九 一致）

| 版本 | 一句话 | 状态 |
|---|---|---|
| `0.10.x` | 工具调用链路：S1–S8（含提示词挂工具、单应用绑工具、提示词评测选基线） | 已合入 `main` |
| `0.11.0` | Agent 跑起来：`AGENT` 类型 · `tk_task` · 计划循环 · 暂停/续跑（本文 A1–A6） | 已合入 `main` |
| `0.12.x` | 补齐：定向共享、产物落盘与配额/保留期、多步预算读数、跨轮目标（本文 §十） | 已合入 `main` |

★ 旧的「0.11.x = 半步 2（多次工具往返）」已作废 —— 多次往返在 0.10.x 的 `ToolLoop` 里就有（上限 4 轮）。

---

## 一、与 0.10.x 的差别（一句话）

| 维度 | `0.10.x`（SIMPLE + 工具） | `0.11.0`（AGENT） |
|---|---|---|
| 触发 | 用户问一句，模型最多往返 4 次工具 | 用户给一个**目标**，模型自己拆步骤、循环推进直到收敛 |
| 状态 | 一次请求内结束 | 一个**任务**，可暂停、可续跑、可取消 |
| 工作区 | 无（会话附件只读） | 任务级工作区：产物累积、跨步骤可复用 |
| 归属 | 消息（`cv_message`） | 任务（`tk_task`）+ 消息 |
| 类型 | `SIMPLE` | 新增 `AGENT`（`WORKFLOW` 不受影响） |

**不做的**：MCP、多租户、跨应用调度、真文件系统。工作区用"任务产物集合 + 键前缀"实现（见 §四）。

---

## 二、数据模型

### 2.1 应用类型

- `AssistantType` 加 `AGENT`；`as_assistant.type` 的 check 约束从 `('SIMPLE','WORKFLOW')` 扩为三值
  （`backend/src/main/resources/db/migration/assistant/V29__assistant_app.sql:77` 的约束需在新迁移里 drop + add）。
- `Assistant` 的构造校验：`AGENT` **必须**有 `modelId`（与 `SIMPLE` 同一条），`WORKFLOW` 仍必须为空。
- AGENT 应用**必须至少绑一个工具**（应用层 `as_assistant_tool`），不满足时创建/发布报 400
  —— 没有工具的 Agent 等于 SIMPLE，允许它存在只会制造"看起来是 Agent、实际单轮"的误解。

### 2.2 任务表（`db/migration/toolkit/V132__agent_task.sql`）

```sql
tk_task(
  id uuid pk,
  conversation_id uuid not null references cv_conversation(id) on delete cascade,
  assistant_id uuid,
  goal text not null,
  status varchar(16) not null,          -- RUNNING / PAUSED / SUCCEEDED / FAILED / CANCELLED
  step_count int not null default 0,
  result_text text,
  error_code varchar(64),
  subject_id uuid,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  finished_at timestamptz
)
```

- **一个任务 = 一次 AGENT 对话轮**。任务不跨会话；`conversation_id` 是它唯一的归属。
- `step_count` 是已执行的工具步数（含失败步），用于预算与界面进度。
- 任务状态机：`RUNNING → SUCCEEDED/FAILED/CANCELLED`，`RUNNING ⇄ PAUSED`；终态不可再变。
- **不做** `tk_task_step` 表：每一步对应一行 `tk_tool_invocation`（0.10 已有），任务与步骤的关系用
  时间序 + `call_id` 关联即可。多一张步骤表只会让两处状态互相打架。

### 2.3 工作区

0.11.0 的"工作区"= **任务产物集合**：

- 工具产物仍落 `tk_artifact`（0.10 已有），额外加一列 `task_id`（可空）；
- AGENT 后续步骤要复用的文件，通过 `tk_task_artifact(task_id, artifact_id)` 关联；
- **不建目录表、不引真文件系统**——`ROADMAP.md:863` 的口径是"`FileStorePort` 一个端口 + 键空间前缀"，
  但真正的持久工作区（跨任务、可写目录、配额）属于 `0.12.x`，0.11 只做"这次任务产出的东西后续步骤看得到"。

---

## 三、执行模型：`AgentLoop`

### 3.1 与 `ToolLoop` 的关系

`ToolLoop` 是 0.10 的**单轮工具往返**（一轮问答 + ≤4 次工具，模型每轮要么调工具要么给答案）。
`AgentLoop` 是它外面的一层**目标驱动循环**：

```
AgentLoop.run(goal, budget)
  ├─ 第 1 步：让模型把目标拆成计划（结构化输出：步骤清单，≤8 条）
  ├─ 循环（≤ budget.maxSteps，默认 8）：
  │    ├─ 取当前步骤
  │    ├─ 若该步骤需要工具 → 调 ToolLoop（≤4 次往返）
  │    ├─ 把工具结果 + 已产出文件清单回灌给模型，让其判断"这一步完成了吗"
  │    ├─ 完成 → 进入下一步；未完成 → 重试一次（最多 1 次，防死循环）
  │    └─ 检查停止/暂停信号
  └─ 收尾：汇总结果 + 产物清单 → 一次答案
```

- **复用**：`ToolExecutor`、`ToolRegistry`、`ToolLoop` 的 `execute`、`tk_tool_invocation`、`tk_artifact`、
  `StreamAssembler` 的 `tool_call`/`tool_result` 事件、`ChatService` 的停止信号。
- **新增**：`AgentLoop`（`toolkit/AgentLoop.java`）、`AgentBudget(maxSteps, maxToolCalls, timeoutMs)`、
  `AgentTaskPort`（建/改任务状态）。

### 3.2 预算与停止

- `maxSteps = 8`、`maxToolCalls = 16`、任务总超时 `300s`（三者都可按应用配置覆盖）。
  - **2026-12-07 现状（0.16.0 A3）**：最大步数、工具往返轮数、单轮工具调用数、任务总时长均已可应用级覆盖（`as_assistant.agent_max_steps / agent_max_tool_rounds / agent_max_calls_per_round / agent_max_total_seconds`，V153 + V156）。总时长由 `AgentLoop` 的 deadline 执行：计划与工具循环共用同一个截止时间，到点把停止信号置真并返回「任务已超过总时长」，已完成的步骤保留。总时长范围 30–3600 秒，默认 300。
- 超预算 ⇒ 任务 `FAILED`，`error_code = AGENT_BUDGET_EXCEEDED`，已产出内容与产物保留。
- 停止：沿用 `stopSignal`；停止后任务置 `CANCELLED`，**已完成步骤的产物仍可下载**（0.10 的判据不变）。
- 暂停：`PAUSED` 不主动 kill 容器（暂停发生在"步骤之间"，不打断正在跑的 exec）。

### 3.3 流式与事件

- 任务的"计划"不进流式正文，只在 `done` 事件的 `task` 字段里（避免计划文本污染答案）。
- 每一步的工具调用仍发 `tool_call`/`tool_result` 两帧（0.10 契约不变）；
- 新增 `task` 事件：`{taskId, status, step, totalSteps}`，前端据此刷新任务卡片。

---

## 四、工作区（0.11.0 的边界）

| 能力 | 0.11.0 | 之后 |
|---|---|---|
| 任务内产物可见 | ✅ `tk_task_artifact` | — |
| 产物跨步骤复用（回灌给模型） | ✅ 文件清单 + 大小 | — |
| 任务间共享 | ❌ | `0.12.x`（`FileStorePort` 前缀） |
| 可写目录 / 配额 | ❌ | `0.12.x` |
| 容器挂载真实工作区 | ❌（本期工具只读附件、写产物） | `0.12.x` |

**为什么这样切**：真正的持久工作区需要配额、清理、权限三件配套，任何一件缺失都会变成"看不见的磁盘增长"。
0.11 先证明"多步任务能收敛、产物能复用"，工作区的物理形态留到有真实用量读数之后。

---

## 五、审计与安全

- 任务级：新增 `AuditAction.AGENT_TASK("agent.task")`，只在终态写一条（`SUCCEEDED/FAILED/CANCELLED`），
  detail 含 `status`、`stepCount`、`errorCode`、`artifactCount`。
- 工具级：沿用 `tool.invoke`（0.10 已有），不重复。
- 权限：
  - 创建 AGENT 应用 = `app:manage`（与其它类型一致）；
  - 发起任务 = `conversation:chat`（不变）；
  - 任务产物下载 = 会话归属校验（复用 `ArtifactService`，S6 已做）。
- 安全边界不变：工具只在容器内执行、`--network none`、产物大小上限 2MB/10MB。

---

## 六、前端

1. **应用创建/编辑**：类型选 `AGENT` 时多出「任务预算」（最大步数、工具往返轮数、单轮工具调用数；0.14.0 A3 已落，2026-12-05）。
   总超时已落地为应用级第四格（30–3600 秒，默认 300）；工具绑定区与 `SIMPLE` 共用（`AssistantConfigDrawer` 已有）。
2. **对话页**：AGENT 消息在工具卡片上方显示「任务卡片」——
   - 标题：目标（用户那句话）· 状态徽标；
   - 步骤进度：`第 3/8 步`；
   - 暂停/继续/取消按钮（仅 RUNNING/PAUSED 可见）；
   - 完成后折叠，展开显示产物清单。
3. **运行时状态页**（`#/runtime`）：新增「任务」tab（来自 `tk_task`），列：目标、状态、步数、耗时、产物数。
4. **空态**：任务为 0 时说明"AGENT 应用发起对话后，这里会出现任务记录"。

---

## 七、验收判据

沿用 0.10 计划的六个手动场景，新增三条：

1. 建 `AGENT` 应用（绑 python）→ 问"算一下 17×23，再算 17+23" → 任务卡片出现、步数 ≥2、两个结果都对。
2. 任务执行中点「暂停」→ 状态 `PAUSED`、当前步骤完成后停住；点「继续」→ 从下一步继续。
3. 超预算：把 `maxSteps` 调到 1 后问一个需要两步的问题 → 任务 `FAILED`、`AGENT_BUDGET_EXCEEDED`、
   已产出产物可下载。

自动：
- `AgentLoopTest`（计划解析、预算、暂停/停止、收尾汇总）；
- `AgentHttpTest`（建任务 → 轮询到终态 → 产物可下载 → 越权 404）；
- `ModuleBoundaryTest`、`ContractDriftTest` 保持绿。

---

## 八、实施拆解（0.11.0，六步）

| 步 | 内容 | 判据 |
|---|---|---|
| A1 | `AssistantType.AGENT` + check 迁移 + 校验 + 前端类型选项 | 能建出 AGENT 应用 |
| A2 | `tk_task` + `tk_task_artifact` + `AgentTaskPort`/`JdbcAgentTask` | 建任务/改状态有测试 |
| A3 | `AgentLoop`（计划 → 执行 → 观察 → 汇总）+ 预算 | `AgentLoopTest` 绿 |
| A4 | `ChatService` 接入 AGENT 分支 + `task` 事件 + 停止/暂停 | 真栈单步 + 多步 |
| A5 | 前端任务卡片 + 运行时「任务」tab | 手动三场景 |
| A6 | 审计 `agent.task` + 文档回填 + 发布 | `AuditActionSurfaceTest` 绿 |

**顺序不可并**：A1→A2→A3 是数据形状，A4 之后才有真栈读数；A5 依赖 A4 的事件。

---

## 九、风险

| # | 风险 | 影响 | 处置 |
|---|---|---|---|
| 1 | 模型不按结构化输出给计划 | 任务无法拆分 | 计划用 `BeanOutputConverter` + 一次重试；仍失败 ⇒ 降级为单步（SIMPLE 行为） |
| 2 | 多步循环把 token 成本放大 | 单任务成本不可控 | 预算硬上限（步数/工具数/超时）+ 任务表记 `token` 合计 |
| 3 | 暂停语义与容器执行边界 | 暂停时正在跑的工具无法"半途暂停" | 暂停只发生在步骤之间，文档与界面都写清 |
| 4 | `as_assistant.type` check 迁移 | 存量应用不受影响，但回滚需 drop 约束 | 迁移只放宽不收紧 |

---

## 十、0.12.x 落地记录（2026-12-03）

按用户列出的四项推进，逐项写"现在是什么形状、判据是什么"。

| # | 项 | 做法 | 判据 |
|---|---|---|---|
| A | 产物门控 | 下载只认会话本人；公开分享（`cv_share`）**不开放产物** —— 分享链接是"会话文本的受限只读凭证"，产物是文件，内容更容易被整段搬走 | `ArtifactHttpTest#sharingTheConversationStillDoesNotOpenItsArtifacts`：建分享后陌生人仍 404、所有者仍 200 |
| B | 多步预算读数 | `tk_task.tool_calls`（V135，累计、含失败）；运行时「任务」tab 加一列；首页加「工具调用」统计（与提问数同窗口、同 source 口径） | 迁移号唯一；`TaskRow.toolCalls` 有读数；首页 `Overview.toolCallCount` |
| C | 跨轮目标 | 新消息进来时，若本会话有 `PAUSED` 任务就自动续跑（显式 `resumeTaskId` 优先）；会话本身就是话题边界 | `AgentTaskPort.latestPaused` + 日志「自动续跑上一轮未完成的任务」 |
| D | 真文件系统 | `tk_artifact.storage_key`（V136），字节走 `FileStorePort`（`LocalFileStore` 落盘到 `app.files.root`）；会话级配额 `app.toolkit.artifact-quota-bytes`（默认 100MB），超限整批不落；读侧"有键读键、无键回退 `content`" | 存量行（只有 `content`）仍可下载；新产物表里只有键 |

**2026-12-03 补做（0.12 收尾批）**：

- **定向共享**：`V137` 给 `cv_share` 加 `shared_with`（非空 = 只给这个登录用户）。定向之后该 token **不再走公开面**
  （`resolvePublic` 直接 404）——一条"只给某人"的链接如果能被任何人打开，就是最危险的错配。产物门控据此接上另一半：
  `ArtifactService.requireVisible` = 本人 **或** 该会话上一条未撤销、未过期的定向分享；公开链接（`shared_with` 为空）仍不开放产物。
- **配额回收**：`ArtifactRetentionJob` 每天 03:30（`app.toolkit.artifact-retention-cron`）按保留期
  （`app.toolkit.artifact-retention-days`，默认 30 天）分批删：**先删文件、再删行**；删文件失败跳过该行（避免"行没了、文件还在"）。
- **产物跨任务复用**：新任务开始时读本会话上一轮 `SUCCEEDED` 任务的产物文件名（最多 10 个），拼在计划目标前
  （"能复用就直接读，不要重写"）。`tk_task.goal` 仍存用户原话 —— 那是审计与回看要看的东西。
- **任务 token 合计**：`V138` 给 `tk_task` 加 `prompt_tokens`/`completion_tokens`，`ChatService` 用装配后的用量落库。
- **预算可配**：`app.toolkit.agent.max-steps`（默认 8）取代常量 `AGENT_MAX_STEPS`。
- **产物下载审计**：`artifact.download` 进 `AuditAction` 闭集（明细只带 name/mediaType/sizeBytes，不带内容）。
- **对话页产物入口**：`GET /conversations/{id}/artifacts`（列表，元信息）+ 下载仍走原端点；任务卡「产物」按钮打开列表。

**2026-12-03 补做（定向共享读取）**：

- **读取端点**：`GET /api/v1/conversations/shares/{token}`（登录面，`conversation:view`）。公开面对定向链接仍然 404
  （那一半是对的），这条补的是"被点名的账号能打开"：只认三种人 —— 链接未定向（公开链接）、被点名的人、会话主人；
  其余账号的答案与「链接不存在」完全一样，不通过错误码暴露"这条链接确实存在"。
- **内容裁剪**：引用快照里的 `full`（分段原文）在这条路上被裁掉 —— 定向查看者不保证与分享者同一密级，
  元信息（文档名 / 知识库 / 相似度）保留、正文不展开。
- **页面**：分享页在公开面 404 且已登录时自动再按登录面查一次；未登录仍是「打不开这条分享」，不诱导登录。
- **分享对话框**：「共享给」选人控件在 0.12 收尾批已经加上（`ShareDialog.vue`），本次补的是"选了人之后对方真能打开"这一环。

## 十一、0.14.0 落地记录（2026-12-05）

| # | 项 | 做法 | 判据 |
|---|---|---|---|
| B1 | 产物按任务的保留策略 | **明确不按任务回收**：`tk_artifact.task_id` 是 `on delete set null`，删任务只解开归属，不删产物行/文件；`tk_task_artifact` 的 `on delete cascade` 只清"任务内跨步骤可见"这张关系表。保留期继续由 `ArtifactRetentionJob` 按时间（默认 30 天）负责，会话配额仍按会话计。 | 理由写下（见下）；删任务不会让用户已能下载的文件消失 |
| B2 | 跨任务显式挂载 | 请求体新增 `mountedArtifactIds`：`null` = 旧客户端（服务端保留"自动带上一轮文件名"）；空数组 = 明确不带；非空 = 只带这些。服务端 `AgentTaskPort.resolveArtifactNames` 只认本会话产物、保持勾选顺序，写进计划目标的仍是**文件名**，不复制内容。前端在 AGENT 会话输入区提供「带上一任务的产物」清单（按任务分组），发送后清空。 | `ArtifactHttpTest#artifactsCarryTheirTaskAndMountedIdsResolveInOrder`：列表带 `taskId/taskGoal`；跨会话 id 被丢弃；顺序保持 |

**B1 为什么"不回收"而不是"级联删"**：产物是用户已经能看到、能下载的会话级资产，任务只是它的一次生产过程。
把"清理任务记录"变成"用户的文件跟着消失"，代价远大于收益；真要控体积，有保留期和会话配额两条按量规则。
因此这里刻意**不**加 `tk_artifact.task_id` 的级联删除 —— 迁移里它是 `on delete set null`，这条口径就是代码。

**B2 与旧行为的关系**：旧客户端不传字段 ⇒ 服务端仍自动带上一轮 `SUCCEEDED` 任务的最多 10 个文件名（兼容，不打断既有会话）；
新前端每轮都传数组（可能为空）⇒ "带不带、带哪些"由用户显式决定，界面清单与计划里看到的名字一致。

## 十二、0.18.0 落地记录（2026-12-10）

| # | 项 | 做法 | 判据 |
|---|---|---|---|
| A5 | Task 子代理多轮 | `PromptSubagent` 从 `ToolCallContext.Run` 取当前应用的模型/注册表/工具/范围/超时，建嵌套 `ToolLoop`（3 轮、单轮 5 次）；过滤 `Task` 与 `AskUserQuestionTool`，其余工具同受 `ScopeFilter` 约束。 | `PromptSubagentTest#runsToolsForMultipleRoundsAndFiltersRecursiveTools`：模型声明里只有 `echo`，第二轮能看到 `TOOL` 消息 |
| A5 | 检查点/恢复 | 每次结果附「续跑标识」；`TaskCall.resume` 命中时把上一次最终回答作为上下文继续；检查点只存回答，不重放工具。 | `PromptSubagentTest#resumesFromCheckpointAndReusesThePriorResult`：第二次 prompt 含上一次回答 |
| A5 | 失败重试 | 嵌套循环首轮抛 `RuntimeException` 时按同一会话重试一次；第二次失败原样抛出。 | 代码路径 + 日志；不吞异常 |
| C5 | 出站守卫 | `OutboundGuard` 统一 WebFetch/WebSearch/Bash 的显式 URL；空白名单 fail-closed；只允许 80/443；拒绝私网/回环/链路本地/元数据地址；拒绝写 `tool.invoke` 审计。 | `OutboundGuardTest` 5 条 + `OutboundToolGuardTest` 4 条 |
| C5 | Bash 边界 | Bash 仍默认不装配；开启后扫描命令里的 http(s) URL 与网络客户端；未写 URL 的客户端属残余风险，文档写明。 | `OutboundToolGuardTest#deniesBashWithExplicitPrivateUrl` |

**为什么检查点只存回答**：社区 `TaskTool` 的 executor 只拿到 `TaskCall`，不暴露 task/call 主键；完整工具序列要另建持久化表并改 Task 协议。本版先把“能续、能带上下文”做成可验证的一步，副作用不重放；完整检查点属后续扩展，不写进 0.18.0 的判据。
