# Agent 能力 · 0.10.x 版本开发计划

> **本文定位**：版本级开发计划，是 `ROADMAP` 修订的**输入**，不是 `ROADMAP` 的替代品。
> `docs/ROADMAP.md` 的 `§11.7.2` / `§11.8` / 版本归属由架构侧合入（第 4 轮裁定 §三），本文给出的是"要合入什么"。
> **实现入口**：`docs/设计交接包-Agent-半步1-handoff.md`（P0 前置与 S1–S6 的逐步做法、16 条陷阱）。

---

## 1. 版本定位

```
0.9.9  ← 当前主线（b696300b）
  │
  ├── 0.9.10  依赖升级（Spring AI 2.1.0 + Boot 4.2.0）· 独立 PR · 不改任何业务行为
  │
  └── 0.10.x  Agent 能力 · 半步 1（本计划）
        ├── 0.10.0  工具链路打通（S1–S5）
        └── 0.10.1  收口（S6 运行时状态页 + 产物列表 + S7 应用绑定工具 + 闸门）
```

**为什么 0.9.10 在前**：`ChatClient` 的 `entity()` 在 2.1.0 有异常语义变更（`ContentFilteredException` / `GuardrailRefusalException`），而工具链路会让这个分支变得常见（模型只返回 `tool_calls` 时文本为空）。先升版本、再上功能，能把"版本升级引入的红"与"新功能引入的红"分开定位。

**为什么半步 1 不是"完整 Agent"**：`06-版本演进与扩展点.md:460` 的判据是"工具描述与参数 schema 的结构必须由真实需求驱动，提前设计大概率写错"。半步 1 的目的不是把 Agent 做完，而是**让"模型能调一个工具"这件事端到端可运行、可审计、可回滚**，从而让下一步（多轮循环、更多工具）有真实读数可依。

---

## 2. 版本目标（三条，都要可验收）

| # | 目标 | 验收方式 |
|---|---|---|
| G1 | 一条最小工具链路能跑通 | 手动：`SIMPLE` 应用 + 一个 Python 工具，"算一下 17×23" → 执行卡片 → 答案（`AGENT` 应用类型见 0.11.x：`as_assistant.type` 今天只有 SIMPLE/WORKFLOW） |
| G2 | 标准模式**零影响** | 自动：不带 `tools` 时上游 payload 逐字节不变；`ChatStreamHttpTest` 原断言全绿 |
| G3 | `WORKFLOW` 静默降级被修掉 | 自动：`WORKFLOW` 应用发起对话 → 400/明确错误，不再被拾模型作答 |

---

## 3. 阶段划分

| 阶段 | 内容 | 产出 | 验收 | 依赖 | 人日 |
|---|---|---|---|---|---|
| **S1** | 骨架：`toolkit` 模块 + 端口 + 注册表 | 7 类 + 3 测试 | `ModuleBoundaryTest` 6 绿、`ToolRegistryContractTest` 2 绿 | 无 | **已完成** |
| **S2** | 消息与端口：`ChatMessage` 三变体 + `ChatPort` 重载 + `LoopReply` | `ChatMessage` 扩、`ChatPort.complete(...)`、`ChatModelAdapter` 实现 | 现有 `ChatMessage` 相关测试全绿 + 新重载的契约测试 | S1 | 1.5 |
| **S3** | 上游：`NativeSpringAiChatModel` 支持 tools | 五处改动 + 5 条回归断言 + `NoToolCallingTest` 改写 | 5 条断言全绿；不带 tools 时 payload 逐字段相同 | S2 | 2 |
| **S4** | 循环 + 假工具：`ToolLoop` + 事件三格 + 前端渲染 | `ToolLoop`、`ToolLoop.Callback`、两事件、三格组件 | 事件序列断言 + 前端三格五态可读 | S2 | 2 |
| **S5** | 真执行：Docker API + 容器 + Python 工具 + 产物 + 审计 | `DockerClientFactory`、容器生命周期、`ToolExecutor` 实现、`artifact`/`tool_invocation` 表、两段审计 | 手动 G1 通过（python 工具返回 391，`tk_tool_invocation`/`pf_audit_log` 各一条）；越权 404（`ArtifactHttpTest` 1 绿）；停止后产物可下载（下载端点 + 停止即取消） | S3/S4 + Docker 环境 | 3 |
| **S6** | ✅ **已完成（2026-12-02）**：运行时状态页（`#/runtime`，运营组「工具运行」，`dashboard:view`）+ 产物列表与下载（`GET /ops/runtime`、`GET /conversations/{id}/artifacts/{aid}`，下载走 fetch 带 token，二进制不入 `request()` 字面量 ⇒ 按先例登记 `ContractDriftTest.KNOWN_EXCEPTIONS`）+ 文档更新 | 两个页面、迁移取全库最大 +1（实际用了 **V130**）、文档更新 | 全部闸门 + 六个手动验收 | S5 | 1.5 |
| **S7** | ✅ **已完成（2026-12-02）**：应用绑定工具（`tk_tool` 登记 + `as_assistant_tool` 绑定；`GET/PUT /assistants/{id}/tools`；`ChatService` 在调用方线程按绑定收窄：**有行只给这些、无行不挂工具、不回落全放行**；应用配置抽屉加「工具」勾选，勾选变化才写） | 迁移 **V131**、`ToolCatalogPort`/`JdbcToolCatalog`、`AssistantToolPort`/`JdbcAssistantToolLookup`、`AssistantToolService`/`Controller`、前端两个文件 | 绑定空 ⇒ 无工具；勾 python ⇒ 对话出现执行卡片（真栈：研发知识库问答 → python 返回 42，951ms） | S4 | 1 |

**合计 ≈ 11 人日**（不含 0.9.10 升级与 ROADMAP 修订）。

**为什么 S3 在 S4 之前**：`ToolLoop` 的循环需要"模型真的会返回 `tool_calls`"。如果先写循环、后补上游，S4 只能对着假返回值测试，那么"模型返回了什么形状"这个最关键的事实会被推迟到 S5 才第一次被看到。先做 S3 让假返回值来自真实解析路径。

**为什么 S5 之前必须有假工具**：容器是最容易出问题的一环（网络、镜像、路径、权限）。先让"事件契约 + 循环"在一个**进程内**的假工具上跑通，S5 出问题时才能确定"是容器的问题，不是契约的问题"。

---

### 3.1 建议节奏（单人全职口径）

| 周 | 做什么 | 检查点 |
|---|---|---|
| 第 1 周前半 | **0.9.10 依赖升级**（Boot 4.2.0 + Spring AI 2.1.0，独立 PR） | 全量测试绿 + 无新增弃用警告 |
| 第 1 周后半 | S2 + S3 | "不带 tools 时 payload 逐字节不变"的断言绿 |
| 第 2 周前半 | S4（循环 + 假工具 + 事件三格 + 前端渲染） | 事件序列断言 + 三格五态走查 |
| 第 2 周后半 | S5 前半（Docker 连通性 + 容器 + Python 工具） | 手动 G1 通过 |
| 第 3 周前半 | S5 后半（产物 + 审计 + 停止语义） | 停止后产物仍可下载 |
| 第 3 周后半 | S6（两个页面 + 闸门 + 文档） | §6 全部自动判据 + 六个手动场景 |

**0.9.10 的升级清单（2026-12-01 对 Maven Central 核对）**：① Boot parent `4.1.1 → 4.2.0`（`latest/release` = 4.2.0）② `spring-ai.version 2.0.1 → 2.1.0`（`latest/release` = 2.1.0）③ `spring-modulith` 当前 2.1.1，线上最新 **2.2.0**——Boot 4.2.0 的配套线，计划里原先没写；**先只升 ①② 跑一轮，Modulith 报红再升 2.2.0**（本项目只用到 `@Modulith` 与事件，面窄）④ 升级前先存一份弃用警告基线（`mvn -o test` 的 deprecation 输出），否则"无新增弃用警告"无法判定 ⑤ Spring AI 2.1.0 的 `entity()` 异常语义变化（`ContentFilteredException` / `GuardrailRefusalException`）只落在 `ChatPort.completeAs` 这条尚未落地的支路，当前生产对话路径不经过它。

**两个前提**：① Docker 环境在第 2 周中是通的（R3），否则 S5 顺延 ② `ROADMAP` 修订已合入（第 4 轮裁定 §三），否则 S6 的文档判据过不了。

**并行建议**：`0.9.10` 升级与已完成的 S1 无冲突，可与 S2 并行开（不同人）；S3 与 S4 有接口依赖（`LoopReply`），不宜并行。

---

## 4. 与 `ROADMAP` 的对齐（架构侧合入用）

| # | ROADMAP 位置 | 现状 | 要改成 |
|---|---|---|---|
| 1 | `:916`（§11.7.2 A 类） | "工具调用 + 审计 = 只记账（不留缝）" | 从 A 类移除"工具调用 + 审计" |
| 2 | `:987`（不做清单） | 含"工具调用与工具级权限" | 移除（同行 MCP 保留） |
| 3 | `:1102`（能力表格） | "工具调用协议"归 V1.0 | 改 0.10.x，与 MCP 行拆开 |
| 4 | `:566`（V1.0 范围） | 含"工具调用" | 移出，`workflow` 执行引擎仍在 V1.0 |
| 5 | `:840`（工具级权限 + 审计 + 出网白名单） | V1.0 | 0.10.x（出网白名单与 `#72` 共用一套，一起说） |
| 6 | `:1117`（`#294` 关闭理由） | "违反 A 类" | 补评论："因 WORKFLOW 静默降级修复提前，重新排入 0.10.x" |
| 7 | `:81`（"三张清单是 MVP 唯一定义"） | 无脚注 | 加脚注：0.10.x 不属 MVP，本次不是范围加码 |
| 8 | `§11.8`（三格台账） | 无此行 | 加一行"工具调用 + 审计"：后端"新增" / 契约"新增" / 前端"接线" |

**第 7 条是必须的**：`ROADMAP.md:81` 那句是"范围不加码"的硬口径来源。不加脚注，将来会有人拿它质疑"为什么在做 MVP 之外的东西"。

---

## 5. 风险与缓解

| # | 风险 | 概率 | 影响 | 缓解 |
|---|---|---|---|---|
| R1 | **工具执行被 60s idle 掐断**（`ChatService.java:1251` 只认业务帧） | 高 | 120s 工具跑不满，S5 全部验收卡住 | `tool_progress` 在 S4 就接入（不等 S5） |
| R2 | **`ChatMessage` 扩形状波及现有构造点** | 中 | S2 的回归面比预期大 | 只加可空字段；不带 tools 时 payload 逐字节不变（断言 1） |
| R3 | **Docker 环境不通**（当前未运行） | 中 | S5 无法开始 | S1–S4 不依赖 Docker；S5 前留半天专门调通（TLS 2376 + 证书） |
| R4 | **审计两段式与 `pf_audit_log` 只追加冲突** | 已识别 | 若按原设计写会撞 trigger | 已裁定：`tool_invocation` 当状态机，`pf_audit_log` 只写终态 |
| R5 | **`ChatClient` 内置工具循环不暴露中间事件** | 中 | 若走内置循环，前端看不到执行中状态 | 已裁定：工具阶段非流式、答案阶段流式（两阶段分开） |
| R6 | **第 2 次调用退化为伪流式** | 已接受 | 工具后的答案首字延迟变差 | 本期接受；留 Issue 记录"真流式工具后答案" |

---

## 6. 版本出口判据

**自动**（全绿才算）：

```bash
# 先设 JDK（本机默认 java 是 21，直接跑会报"不支持发行版本 25"）
export JAVA_HOME='D:\\Java\\jdk-25'

# 后端（逐类，不跑整包）
mvn -q -Dtest=cn.lincoln.aiplatform.ModuleBoundaryTest test
mvn -q -Dtest=cn.lincoln.aiplatform.PlatformPurityTest test
mvn -q -Dtest=cn.lincoln.aiplatform.ContractDriftTest test
mvn -q -Dtest=cn.lincoln.aiplatform.conversation.domain.stream.StreamContractCrossCheckTest test
mvn -q -Dtest=cn.lincoln.aiplatform.conversation.MessageContractCrossCheckTest test
mvn -q -Dtest=cn.lincoln.aiplatform.modelcatalog.NoToolCallingTest test
mvn -q -Dtest=cn.lincoln.aiplatform.caliber.*Test test

# 前端
npm run typecheck && npm run build && npm run build:mock
python check_error_codes.py && python verify_permissions.py

# 部署
cd deploy && python check_env_parity.py && python check_image_manifest.py
```

**手动**（六个场景，`VITE_USE_MOCK=false`）：

1. 创建 `AGENT` 应用（选工具）→ 发起对话 → 执行卡片出现（执行中展开、完成后折叠）
2. 需要工具的题 → 卡片显示工具名 + 状态 + 耗时 → 流式出答案
3. 工具执行中点停止 → 卡片"已取消" → `done` 恰好一次 → 已产出产物仍可下载
4. 产物出现在消息末尾 → 点击下载能拿到文件
5. 无权限账号 → 该应用/工具不可见（不是灰色）
6. `WORKFLOW` 应用发起对话 → 明确报错

**文档**：`ROADMAP` 修订已合；`系统设计方案/06` 的"一种 tool 事件"表述已订正为两种；`设计交接包-*` 五份保留作为决策记录。

---

## 7. 新会话冷启动（给下一个接手的人）

### 7.1 读什么（按顺序，共约 2400 行，1.5 小时）

1. `docs/设计交接包-Agent-半步1-handoff.md` —— **先读这个**，11 节，含当前状态、决策表、陷阱
2. `docs/设计交接包-第4轮-裁定复核与新冲突.md` —— 落地形状与 9 条冲突
3. `docs/设计交接包-第3轮-裁定复核与冲突清单.md` —— 项目已有的地基（`ToolProvider`/`NoopToolProvider`/`NoToolCallingTest`）
4. `docs/设计交接包-Agent能力-可行性评估.md` —— 哪里有坑（60s idle、`pf_audit_log`、`ChatClient` 循环）
5. `docs/ROADMAP.md` §11.7（MVP 准入判据）、§11.8（三格台账）

**不用读**：`设计交接包-Agent能力-回复与待决点.md`（第一轮的 14 问，结论已被第 2–4 轮覆盖）、`第2轮-决策复核.md`（同上）。

### 7.2 从哪开始

**S2**（`ChatMessage` 三变体 + `ChatPort` 重载）。S1 已完成，代码在 `backend/src/main/java/cn/lincoln/aiplatform/toolkit/`。

开工前先做两件事：

```bash
export JAVA_HOME='D:\Java\jdk-25'      # 否则报"不支持发行版本 25"
cd backend && mvn -q -o -Dtest=cn.lincoln.aiplatform.ModuleBoundaryTest test   # 确认基线绿
```

### 7.3 四条不许

1. **不改 `docs/ROADMAP.md`** —— 架构侧负责（第 4 轮裁定 §三）
2. **不写假模型** —— 用户已拒（第 3 轮裁定 1）：`NativeSpringAiChatModel` 支持 tools 属于半步 1 范围
3. **不在 Java 进程内执行不可信代码** —— 模型生成的代码只能进容器
4. **不写"为未来预留"的空壳** —— 接口形状留对，实现不留空

### 7.4 怎么避免白干

- 先跑基线测试，再动手（旧绿一律不能继承）
- 每阶段结束跑一次 §6 里对应的闸门，不攒到最后
- 遇到"测试红了但不知道哪一行" → 先看 `git status` 确认自己没误改别的文件
- 工具链路的所有超时/取消语义，先读 `InvocationResult` 的 javadoc（五态的含义写在那里）

---

### 7.5 开工状态（2026-11-30 实测，照这个清单核）

| # | 项 | 状态 | 读数 / 落点 |
|---|---|---|---|
| 1 | 分支基线 | ✅ | `feat/agent-halfstep1` 已 rebase 到 `4a04d35a`（`0.9.9` 七条收口，含 `V129`）；其上 = 291e294f / ccbfd982 / 891a8202 |
| 2 | 迁移取号 | ✅ | 全库最大 = **129** ⇒ S5/S6 从 **130** 起；每次建迁移前重取（Flyway 跨子目录共享版本号） |
| 3 | `ROADMAP` 8 处对齐 | ✅ 已合（2026-11-30） | `§二` 脚注（0.10.x 不属 MVP）· §九版本表新增 `0.10.x` 行 · `:566` V1.0 移出工具调用 · A 类表 `:840` 工具调用改 0.10.x（出网白名单并入 `#72`）· `§11.7.2` A 类移出工具调用 · `§11.7.5` 不做清单移出 · `§11.10` 能力表拆成"工具调用协议 / MCP 客户端"两行 · `§11.8.4` 三格台账加 `0.10` 行 · `:1117` `#294` 补重排说明 |
| 4 | `06` 表述订正 | ✅ | §三 加版本订正块；"一种 `tool` 事件"→ `tool_call` / `tool_result` 两种（`06` §3.0.2 与 §五预留表第 13 项）；`:541` "1.0.0 仍做工具调用"已订正 |
| 5 | 基线闸门 | ✅ | `ModuleBoundaryTest` **6 绿**（`JAVA_HOME=D:\Java\jdk-25`；默认 java 是 21，直接跑报"不支持发行版本 25"） |
| 6 | `0.9.10` 依赖可取性 | ✅ 可达（未升级） | 中央仓库 `spring-ai-bom:2.1.0` 与 `spring-boot-starter-parent:4.2.0` 均 HTTP 200；本地 `~/.m2` 尚无 ⇒ **升级 PR 必须联网**（不要带 `-o`） |
| 7 | Docker（S5 前提） | 🟡 部分 | Desktop 29.7.2 已起，Testcontainers 可用；**TLS 2376 + 证书未验**（S5 前留半天） |
| 8 | 下一步 | ▶ | **S2**：`ChatMessage` 三变体 + `ChatPort` 重载 + `ChatModelAdapter` 实现，做法见 `docs/设计交接包-Agent-半步1-handoff.md` §4 |

**开工顺序不变**：`0.9.10`（独立 PR，全量测试绿）→ S2 → S3 → S4 → S5 → S6；S1 已完成。
`0.9.10` 与 S2 可并行（不同人的话），S3 与 S4 不宜并行（`LoopReply` 接口依赖）。

---

## 8. 与后续版本的关系

| 版本 | 内容 | 依赖本版本什么 |
|---|---|---|
| 0.11.x | **已被 `0.11.0` 取代**：Agent 类型 + 任务表 + 计划循环 + 暂停/续跑（见 `docs/AGENT-0.11.0设计.md`）。本行旧的"半步 2：多次工具往返"已并入 0.10.x 的 `ToolLoop`（往返上限 4） | — |
| 0.12.x | **已被 `0.12.x` 取代**：定向共享、产物落盘与配额/保留期、多步预算读数、跨轮目标（见 `docs/AGENT-0.11.0设计.md` §十） | — |
| V1.0 | `workflow` 执行引擎 | 工具执行层（本版本）作为引擎的执行后端 |
| V1.2 | MCP 接入 | `ToolProvider` 契约（本版本未动） |

**一句话**：0.10.x 是"让工具这件事真实发生一次"，0.11.x 才是"让 Agent 跑起来"。
