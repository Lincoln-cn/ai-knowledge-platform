# Agent 能力 · 半步 1 · 开工交接单

> **给谁看**：接手实现的人（或下一个会话）。
> **怎么用**：读本文 + §10 列的五份文档，即可开工，不必再回溯讨论过程。
> **新会话第一句**：「接手 Agent 半步 1，从 S2 开始。先读 `docs/设计交接包-Agent-半步1-handoff.md` 与 `docs/Agent能力-0.10.x版本开发计划.md`，按 handoff §4 的 S2 开工；不要改 `ROADMAP`、不要写假模型。」
> **状态时间**：2026-11-30。本文的每个"现状"都在当天实测过，不是推断。

---

## 1. 一句话目标

在现有 `conversation` 链路上加一条**最小闭环**：模型能调用**一个**受控工具（沙箱里跑 Python 算个数），事件按 `tool_call* → tool_result*` 表达，产物可下载、调用可审计；同批修掉 `WORKFLOW` 应用被静默拾模型作答的缺陷。

**不做**：多轮工具循环、MCP、子 Agent、产物生命周期管理、公开面产物下载、`workflow` 执行引擎。

---

## 2. 当前真实状态（先看这节，避免基于错误前提开工）

| 项 | 状态 | 证据 |
|---|---|---|
| 代码 | **S1 骨架已落**（7 个新 main 文件 + 2 个测试文件 + `ModuleBoundaryTest` 改 13 模块），闸门全绿 | `git log --oneline -2` |
| `ROADMAP.md` | **未改**（`§11.7.2` 仍写"工具调用 + 审计 = 只记账"） | `git log -1` = `b696300b`；`ROADMAP.md:916`/`:1102` |
| 版本 | Boot **4.1.1** + Spring AI **2.0.1** | `backend/pom.xml` |
| 升级 PR | **尚未做**（Spring AI 2.1.0 + Boot 4.2.0 的独立 PR） | 同上 |
| Docker | 本机 **Docker Desktop 未运行** | `docker version` → `failed to connect to the docker API at npipe:////./pipe/dockerDesktopLinuxEngine` |
| 虚拟线程 | **已开** | `application.yml:30-32` `spring.threads.virtual.enabled: true` |
| 设计文档 | 5 份已落盘（见 §10） | `docs/设计交接包-*.md` |

**两条会改变你判断的事实**：

1. **项目已有工具能力的"半套地基"**，不是从零开始：`platform/model/ToolProvider.java:27`（`List<ToolSpec> toolsFor(UUID modelId)`）、`ToolSpec`（`name`/`description`/`parameters`，javadoc 写明"字段与 OpenAI 协议一一对应"）、`platform/infrastructure/NoopToolProvider.java:24`（今天唯一允许的实现，恒返回空表）、`modelcatalog/domain/ToolsMode.java`（`UNSUPPORTED`/`SUPPORTED`/`PARALLEL` 能力位，已有但无消费点）、`modelcatalog/NoToolCallingTest.java`（断言"真正上网的字节里不含 `tools`"，javadoc 明写"真要工具调用时这条测试应当被**改写**，不是被删掉"）。
2. **`NativeSpringAiChatModel` 不支持工具**，且它在"没有正文"时会抛 `UpstreamUnreachableException`（`NativeSpringAiChatModel.java:148-149`）。模型只返回 `tool_calls` 时没有 `content` ⇒ **会走这条异常**。这是我要改它的第 5 条改动的原因。

---

## 3. 不可推翻的决策

### 3.1 命名与分层（第 4 轮裁定 A + 8 条补充第 1 条）

| 概念 | 位置 | 状态 |
|---|---|---|
| 工具清单（给模型声明） | `platform/model/ToolProvider` + `ToolSpec` | **不动** |
| 工具调用的消息形状 | `platform/model/ToolCall`（新增 record） | 新建 |
| 单个工具的执行 | `toolkit/ToolExecutor` | 新建 |
| 注册与可见性 | `toolkit/ToolRegistry` | 新建 |
| 工具循环 | `toolkit/ToolLoop` | 新建 |
| 执行结果 | `toolkit/InvocationResult` | 新建 |
| `ToolSpec` → Spring AI `ToolCallback` | `modelcatalog/infrastructure/ToolSpecToToolCallbackAdapter` | 新建 |

**依赖方向（定死，`ModuleBoundaryTest` 会拦）**：

```
conversation → toolkit → platform
conversation → platform
modelcatalog → platform          （★ 不需要 → toolkit）
toolkit      ✗→ modelcatalog、✗→ conversation、✗→ assistant
```

`InvocationResult` 在 `toolkit`（**不在 platform**）：`platform` 不该知道"执行结果"长什么样。

### 3.2 消息与端口（第 4 轮裁定 B + 8 条补充第 5 条）

**`ChatMessage` 扩三变体**（不是新增 `LoopMessage`）：

```java
// platform/model/ChatMessage.java —— 现状：record ChatMessage(Role role, String content)
// 目标：能表达 assistant 的 tool_calls 与 tool 的 tool_call_id
```

- 加 `Role.TOOL`，`wireRole()` 加 `tool` 映射
- `Assistant` 变体要能带 `List<ToolCall> toolCalls`
- `ToolResult` 变体要能带 `toolCallId`
- **只在 `tools` 非空时才发这些消息**：不带 tools 时，上游 payload 必须与改动前**逐字节相同**（断言 1）

**`ChatPort` 新增重载，不改现有签名**：

```java
String complete(UUID modelId, List<ChatMessage> messages, List<ToolSpec> tools, Duration timeout);
```

**返回值必须是新类型**（`String` 与 `Completion` 都装不下 `tool_calls`）：

```java
// platform/model/LoopReply.java
record LoopReply(String text, List<ToolCall> toolCalls, String finishReason, ChatPort.Completion usage)
```

**实现落 `ChatModelAdapter`**（`ChatPort` 的唯一实现，`ChatModelAdapter.java:44`），不是 `NativeSpringAiChatModel`、不是 `SpringAiChatAdapter`。

### 3.3 工具循环（第 4 轮裁定 C）

```
ChatService（只管事件编排与 Run 生命周期）
  └── ToolLoop.run(LoopRequest, Callback)
        ├── 第 1 次：chatPort.complete(modelId, messages, tools, timeout) → LoopReply
        │     ├── 有 toolCalls → onToolCall → executor.invoke() → onToolResult
        │     │     └── 第 2 次：chatPort.complete(..., tools=空) → 拿到全文
        │     │           └── 按块切给 delta*（★ 伪流式，见"未决 2"）
        │     └── 纯文本 → 直接切块发 delta*
        └── maxIterations = 1（编译期固定，第 7 条拍板）
```

`ToolLoop.Callback` 是**新接口**（不能复用 `ChatStreamPort.Callback`）：

```java
void onToolCall(ToolCall call);
void onToolProgress(String invocationId, String stage, long elapsedMs);  // 仅 ≥10s
void onToolResult(ToolCall call, InvocationResult result);
```

**为什么不能复用**：`ChatStreamPort` 在 `platform`，`ToolLoop` 在 `toolkit`；给 `platform` 的接口加工具事件 ⇒ `platform ↔ toolkit` 成环，`ModuleBoundaryTest.verify()` 当场红。而且 `ChatStreamPort.Callback` 的 javadoc 写明"允许抛异常来中断这一路调用（本接口唯一的取消机制）"，混进工具事件会破坏这个论据。

### 3.4 兜底路径（第 4 轮裁定 D）

**检查点放 `ChatModelAdapter`，不放 `UpstreamGateway`**（后者签名里根本没有 `tools` 参数，加了是"为检查造参数"）：

```java
if (tools != null && !tools.isEmpty() && !springAi.enabled()) {
  throw new BusinessException(ErrorCode.UNSUPPORTED_FEATURE,
      "兜底路径（advisor 链已关闭）不支持工具调用",
      "请启用 app.chat.advisors.enabled=true 后重试；或关闭应用的 Agent 模式");
}
```

`ErrorCode` 新增 `UNSUPPORTED_FEATURE(2003, "当前不支持该能力")`，放 `2001/2002` 那一族。**必须同批改 `frontend/src/api/types.ts`**（`check_error_codes.py` 逐条比对两侧，不同步就红）。

### 3.5 审计（第 2 轮 D17–D19 + 第 3 轮裁定 3）

- `pf_audit_log` **物理上不能 UPDATE**：`V56__platform_audit_log.sql:67` 与 `V58__platform_audit_retention.sql:22` 的 trigger 会 `raise exception`。所以两段式审计的"终态"**不能**靠更新那一行。
- 落地：`tool_invocation` 表当**状态机**（可 UPDATE），`pf_audit_log` 只在终态写一行。
- `AuditLogPort` 加 `result` 重载：`default` 五参委托六参传 `SUCCESS`；`AuditLogAdapter.java:29-30` 的 INSERT 加 `result` 列。
- `argsDigest = sha256("tool-args\0" + toolId + "\0" + canonicalJson(args))`；长度单独存列；`resultDigest` 对产物文件求。
- `V131` 一次做两件约束：`chk_as_type` 加 `AGENT`；`chk_pf_audit_result` 加五值域（`V56:43` 现在是 `result varchar(16) not null default 'SUCCESS'`，**无 check**）。

### 3.6 应用类型（第 2 轮 D4–D6 + 第 3 轮补充 3）

- `AssistantType` 加 `AGENT`（`AssistantType.java:15-17` 现在是 `{SIMPLE, WORKFLOW}`）
- `V29__assistant_app.sql:77 chk_as_type check (type in ('SIMPLE','WORKFLOW'))` 要改
- 前端 `assistants.ts:15 export type AssistantType = 'SIMPLE' | 'WORKFLOW'` 要改
- `AppKind` 放 `platform/assistant`，映射 `SIMPLE→STANDARD` / `AGENT→AGENT` / `WORKFLOW→WORKFLOW`；`toolkit` **不依赖**它
- `AppBinding` 加 `kind`（`AppBindingPort.java:68-76`）
- `ChatTurnWriter.java:766-800 pickModelId` 要拆两种 `null`：无应用的通用问答（合法）vs WORKFLOW 应用（拒绝）。今天是同一分支 ⇒ **WORKFLOW 应用会被拾一个模型正常作答**

### 3.7 事件契约（第 2 轮 D20–D23 + 第 3 轮补充 1）

```
meta → refs → tool_call* → tool_result* → delta* → artifact → done
```

**加事件必须同批改 5 处**：

1. `conversation/domain/stream/EventKind.java`（加两个值 + `wireName()`）
2. `conversation/domain/stream/StreamEvent.java:29`（`sealed interface`，六个嵌套 record；加一个 permits 就自动落空）
3. `conversation/application/ChatStreamWriter.java:102`（`switch` 穷尽匹配，**无 default** ⇒ 加子类型会编译失败，这是好事）
4. `frontend/src/lib/sse.ts:72`（switch，`:117-118 default: break` 会静默丢弃未知事件）
5. `frontend/src/api/stream-types.ts` + `conversation/domain/stream/StreamContractCrossCheckTest`

**`tool_progress` 规则**（第 6 条拍板）：<10s 一帧不发；≥10s 首帧 `started` + 每 20s `running`；**不发 finished**（结果由 `tool_result` 表达）。

**为什么必须有 progress**：`ChatService.java:1251` 的 idle 判据用 `lastBusinessFrameAtNanos`，它**只由真实业务帧刷新**（`pump()` 里，`:2596`），心跳走另一条路**不刷新它**。`V39:31,33` 的默认 idle = 60000ms。工具跑 120s 而中间没有业务帧 ⇒ 60s 就被服务端判超时收尾。progress 帧能让 60s 内必有刷新。

### 3.8 执行层（第 2 轮 D7–D16）

- `docker-java` 走 Remote API + mTLS（2376），禁裸 TCP；**只引 `docker-java-core` + `docker-java-transport-zerodep`**（聚合包会带 Jersey + Netty）
- 平台自建容器（`--network none` + label），把 `containerId` 交给 `DockerCliExecBackend`
- `containerId` 模式下 `managedContainer=false` ⇒ 容器**不会被自动删**，`close()` 只关流；`kill()` 是 `docker exec` 里发 `TERM`/`KILL`（**杀不掉 fork 的后台进程**）
- `ExecSpec` **无 cwd** ⇒ 一次调用一个 backend 实例：`mount(workRoot/<invocationId>, "/work")` + `containerWorkingDirectory("/work")`
- `ExecSpec.MAX_TIMEOUT_MILLIS = 600000l`（10 分钟），本期上限 300s ⇒ **要自己夹**
- 开发期 `mount-mode: bind`（默认，`app.sandbox.work-root` 默认 `${java.io.tmpdir}/aip-tool-work`）；交付期命名卷本期**不做**
- 单实例：`single-instance=true` + `expected-replicas>1` ⇒ **拒绝启动**（新增 `APP_SANDBOX_EXPECTED_REPLICAS`，`deploy/README.md` 环境变量表要同步）

---

## 4. 开工顺序（每步都有可执行的验证）

### P0 · 前置（阻塞项，先确认再动手）

1. **等 `ROADMAP` 修订合并**（架构侧负责，**不要自己改**）。修订版要覆盖 8 处，清单见第 4 轮文档 §三。合了之后拿到 commit hash，PR 描述里引用它。
2. **确认 Docker Desktop 已起来**：`docker version` 能通（当前**不通**）。S5 之前必须通。
3. **确认版本线**：本期在 Spring AI **2.0.1** 上做（升级 PR 未做）。`ToolCall` 四参 record、`ChatGenerationMetadata` 的两参构造都在 2.0.1 里（`javap` 已确认），所以不阻塞。

### S1 · 骨架（已完成，见 §11）

- 建 `toolkit` 模块（`backend/src/main/java/cn/lincoln/aiplatform/toolkit/` + `package-info.java` 的 `@ApplicationModule`）
- 加 `ToolExecutor` / `ToolRegistry` / `InvocationResult` / `ToolCall`（`platform/model`）
- `ModuleBoundaryTest.java:53` 的 `hasSize(12)` → 13，`:55-68` 名单加 `toolkit`
- `backend/src/test/java/canaryfixture/` 加一个 `toolkit` 样本（照 `retrieval/IllegalDependent.java` 的形状），`ModuleBoundaryTest` 的金丝雀要能红
- **验证**：`mvn -q -Dtest=cn.lincoln.aiplatform.ModuleBoundaryTest test` 绿；故意让 `toolkit` 依赖 `conversation` 时红（金丝雀）

### S2 · 消息与端口

- 扩 `ChatMessage`（三变体 + `TOOL` + `toolCalls` + `toolCallId`）
- 加 `ChatPort.complete(UUID, List<ChatMessage>, List<ToolSpec>, Duration)` + `LoopReply`
- `ChatModelAdapter` 实现（双路径模板照 `:181-200`）
- **验证**：`mvn -q -Dtest=cn.lincoln.aiplatform.platform.*Test test`（`ChatMessage` 的现有测试全绿 = 老形状没坏）

### S3 · 上游支持 tools（最硬的一块）

`NativeSpringAiChatModel` 五处改动（第 3 轮裁定 1）：

| # | 位置 | 改什么 |
|---|---|---|
| 1 | `payload()`（`:242-266`） | 加 `tools` / `tool_choice`（仅 `tools` 非空时） |
| 2 | `:146-158` | 解析 `tool_calls`，构造带 `ToolCallPart` 的 `AssistantMessage` |
| 3 | `:345-352` | 解析 `delta.tool_calls` |
| 4 | `:156`/`:349` | 构造带 `ChatGenerationMetadata` 的 `ChatResponse`（`finishReason` 填上游原值） |
| 5 | `:146-149` | `finish_reason` 为 `content_filter`/`refusal`/`tool_calls` 时**不抛** `UpstreamUnreachableException` |

**5 条回归断言**（全部要有）：

1. 不带 `tools` 时，payload 与改动前**逐字段相同**
2. 带 `tools` 时，payload 含 `tools`，且 `tool_choice` 符合预期
3. (3a) `content_filter` + 空文本 ⇒ metadata 的 `finishReason == "content_filter"`；(3b) 经 `ChatClient.entity()` 抛 `ContentFilteredException`
4. 返回 `tool_calls` ⇒ `AssistantMessage` 含 `ToolCallPart`
5. `tool_calls` + 无 `content` ⇒ 不抛"上游没有返回正文"

**改写而非删除 `NoToolCallingTest`**：保留两条 `doesNotContain`，新增两条 `contains`（带 tools 时），`theOnlyProviderTodayOffersNothing` 改为"空配置 ⇒ 空表"。

### S4 · 工具循环 + 假工具全链路（不接容器）

- `ToolLoop` + `ToolLoop.Callback` + `maxIterations=1`
- 一个**假工具**（进程内，返回固定结果）跑通：`tool_call` → `tool_result` → `delta` → `done`
- `EventKind` / `StreamEvent` / `ChatStreamWriter` / `sse.ts` / `stream-types.ts` 五处同批
- 前端对话页三格（执行卡片 + 产物卡片 + 停止语义）
- **验证**：`ChatStreamHttpTest` 加一条"带工具的事件序列"断言（`meta,refs,tool_call,tool_result,delta,done` 的顺序与配对）

### S5 · 真执行

- `DockerClientFactory`（env 读地址/证书；启动检查）
- 容器建/用/删 + label + 定时清理
- 一个 Python 工具（`ToolExecutor` 实现）
- 产物落 `LocalFileStore` + `artifact` 表 + `tool_invocation` 表
- 审计两段式（`tool_invocation` 状态机 + 终态 `pf_audit_log`）

### S6 · 收口

- 管理员"运行时状态"页（系统管理下，只读三块）
- 产物列表页
- 闸门全绿

---

## 5. 硬约束（违反即退回）

1. **契约先行**：任何 HTTP 面变更先改 `frontend/src/api/**`，再改后端
2. **权限只在后端一处**：工具可见性、产物归属、下载密级全在后端
3. **看不见 ⇒ 404**：越权工具 `resolve` 返回 null/抛 `NotFound`；越权产物下载 404
4. **失败路径先于成功路径**：每条失败都有可读错误 + 测试
5. **金丝雀优先**：关键约束先写"破坏它必须红"的测试
6. **不在 Java 进程内执行不可信代码**
7. **网络默认关闭**：容器 `--network none`
8. **迁移号不抢**：`V129` artifact / `V130` tool_invocation / `V131` 两件约束（改号后要删 `target/classes` 里的旧副本）
9. **不写"为未来预留"的空壳**
10. **架构约束靠 ArchUnit 钉死**，不靠文档
11. **标识符英文 + javadoc 中文**；面向用户的字符串可以是中文
12. **不许 `write` 覆盖已有文件**（用 `edit`）；`git commit -m` 不传多行消息（落文件 + `-F`）

## 6. 服务与测试纪律（本项目特有，违反会浪费半天）

- ★★ **必须用 JDK 25 跑 Maven**，否则报 `Fatal error compiling: 错误: 不支持发行版本 25`（本机默认 `java` 是 21，`sdkman/current` 也是 21）：
  ```bash
  export JAVA_HOME='D:\Java\jdk-25'    # 本机路径；换机器时按实际 JDK 25 位置改
  ```
- 服务由**用户点现成启动器**起（`%TEMP%\aip-be-live.cmd` / `aip-fe-live.cmd` / `aip-stub.cmd`）；agent **只做只读 HTTP 探活**
- **不许轮询**；**不许把"构建+重启+探测"挤进一条命令**
- **不许跑整包 `mvn verify`** ⇒ 逐类短命令：`-Dtest=<单个类名>`，**绝不用 `-Dtest=A,B`**
- 架构/口径闸门那一档**两条通配符各跑一次**：`-Dtest=cn.lincoln.aiplatform.*Test` 与 `-Dtest=cn.lincoln.aiplatform.caliber.*Test`（`*` 不跨包）
- 探服务用 HTTP 不用端口（Vite 只绑 `::1`）

---

## 7. 已知陷阱（每条都会让人白干一天）

| # | 陷阱 | 为什么 | 怎么绕 |
|---|---|---|---|
| 0 | **`mvn` 默认不是 JDK 25** | 本机 `java -version` = 21，`sdkman/current` = 21 | `export JAVA_HOME='D:\Java\jdk-25'`（否则 `不支持发行版本 25`） |
| 1 | **工具跑超 60s 被服务端掐断** | `ChatService.java:1251` 的 idle 判据用 `lastBusinessFrameAtNanos`，只由业务帧刷新 | 发 `tool_progress`（§3.7）；没有它，120s 的 `ExecSpec` 永远跑不满 |
| 2 | **`pf_audit_log` 不能 UPDATE** | `V56:67` + `V58:22` 的 trigger | `tool_invocation` 当状态机，`pf_audit_log` 只写终态 |
| 3 | **`ChatMessage` 是 record，扩形状会碰所有构造点** | 现有 5+ 处构造 | 只加可选字段（`null` 默认），**只在 tools 非空时才发**；不带 tools 时 payload 逐字节不变 |
| 4 | **复用 `ChatStreamPort.Callback` 会成环** | `platform` 不能依赖 `toolkit` | 新建 `ToolLoop.Callback` |
| 5 | **Windows Docker 要显式 pipe** | 默认 `unix:///var/run/docker.sock` | `npipe:////./pipe/dockerDesktopLinuxEngine`（别写成 `./pipe`） |
| 6 | **容器内必须有 `sh`** | `DockerCliExecBackend` 的 `PID_WRAPPER = echo $$ >"$1"; shift; exec "$@"` | 不用 distroless / scratch 镜像 |
| 7 | **`kill()` 杀不掉 fork 的后台子进程** | 它是 `docker exec` 里对 PID 发 `TERM`/`KILL` | 工具产物"只认挂载目录里的文件"（D15）；需要硬杀时 `docker kill` 整个容器 |
| 8 | **产物路径空间可能不共享** | app 在容器、工具容器 bind 的是宿主目录 | 开发期 bind 同一宿主目录；交付期用命名卷（本期不做） |
| 9 | **`--network none` 后工具不能联网** | 这是默认策略 | 需要联网的工具本期不做；`#72` 管"发不发/发给谁" |
| 10 | **`ExecSpec.MAX_TIMEOUT_MILLIS = 600000l`** | 库的上限是 10 分钟 | 自己夹到 300s（D13 上限） |
| 11 | **`NoToolCallingTest` 是字节级金丝雀** | 它断"真正上网的字节不含 `tools`" | 改它之前先看 javadoc；它是"改写"不是"删除" |
| 12 | **`ContractDriftTest` 只比 method+path** | 不比对字段/枚举 | 新端点必须先进 `frontend/src/api/**`；加 DB 列不会告警 |
| 13 | **`ModuleBoundaryTest` 的 `hasSize(12)`** | 加模块要改这个数字 | 加 `toolkit` → 13 |
| 14 | **`verify_permissions.py` 期望表是手写的** | 新增菜单/权限点两处都要改 | 改 `routes.ts` 的 `navGroups` 与脚本里的 `NAV` |
| 15 | **`check_error_codes.py` 双侧比对** | 新增错误码只改后端会红 | `UNSUPPORTED_FEATURE` 两侧同批 |
| 16 | **`check_env_parity.py` 读 README 不读 compose** | 新增环境变量要进 `deploy/README.md` | `APP_SANDBOX_*` 全套 |

---

## 8. 验收判据（可执行）

```bash
# 后端（逐类，不要整包）
cd backend
mvn -q -Dtest=cn.lincoln.aiplatform.ModuleBoundaryTest test
mvn -q -Dtest=cn.lincoln.aiplatform.PlatformPurityTest test
mvn -q -Dtest=cn.lincoln.aiplatform.ContractDriftTest test
mvn -q -Dtest=cn.lincoln.aiplatform.conversation.domain.stream.StreamContractCrossCheckTest test
mvn -q -Dtest=cn.lincoln.aiplatform.modelcatalog.NoToolCallingTest test
mvn -q -Dtest=cn.lincoln.aiplatform.caliber.*Test test          # 口径一族

# 前端
cd frontend
npm run typecheck && npm run build && npm run build:mock
python check_error_codes.py         # 需要后端跑着
python verify_permissions.py        # 需要后端跑着

# 部署静态检查
cd deploy && python check_env_parity.py && python check_image_manifest.py
```

**功能验收**（手动，走真栈 `VITE_USE_MOCK=false`）：

1. 建一个 `AGENT` 应用，选一个工具，发起对话 ⇒ 看到执行卡片（执行中展开、完成后折叠）
2. 问一个需要工具的题（"算一下 17×23"）⇒ 卡片显示工具名 + 状态 + 耗时，随后流式出答案
3. 点停止（工具执行中）⇒ 卡片显示"已取消"，`done` 恰好一次
4. 产物出现在消息末尾，点下载能拿到文件
5. 换一个无权限的账号 ⇒ 该应用/工具不可见（不是灰色）
6. `WORKFLOW` 应用发起对话 ⇒ **明确报错**（不是静默拾模型作答）

---

## 9. 仍未决（需要架构侧点头，不阻塞 S2–S3）

1. **ROADMAP 修订何时合**（阻塞 PR 4a 的合并，不阻塞开工）
2. **第 2 次调用用"complete + 切块"（伪流式）还是给 `ChatStreamPort` 加带 tools 的流式重载** —— 当前按前者写
3. **`InvocationResult` 的字段集**（`status`/`resultDigest`/`artifacts`/`errorCode`/`durationMs` 之外还要不要）

---

## 10. 文档索引（按阅读顺序）

1. `docs/设计交接包-Agent能力-回复与待决点.md` —— 第一轮 14 问，**为什么这么设计**
2. `docs/设计交接包-Agent能力-可行性评估.md` —— D1–D28 的可行性，**哪里有坑**
3. `docs/设计交接包-第2轮-决策复核.md` —— 8 个决策的判定与连锁改动，**改哪些文件**
4. `docs/设计交接包-第3轮-裁定复核与冲突清单.md` —— 3 条裁定 + 8 约束 + 6 补充，**项目已有的地基**
5. `docs/设计交接包-第4轮-裁定复核与新冲突.md` —— 4 条裁定 + 9 条冲突，**落地形状**

配套权威：

- `docs/ROADMAP.md` §11.7（MVP 准入判据）、§11.8（三格台账）
- `docs/系统设计方案/06-版本演进与扩展点.md`（工具调用的原始设计意图，`:555`/`:439`/`:460`）
- `docs/系统设计方案/13-密级隔离与安全边界.md` §十二（安全闸门）、§七（审计）
- `AGENTS.md`（项目级硬约束，尤其是语言与命令粒度）

---

## 11. 第一个 commit

```
feat(toolkit): 工具执行的骨架（端口 + 注册表 + 结果类型）

- 新增 toolkit 模块：ToolExecutor / ToolRegistry / InvocationResult / InvocationRequest
- platform/model 新增 ToolCall（工具调用的消息形状）
- ModuleBoundaryTest 模块数 12 → 13；新增"toolkit 不得依赖 conversation/assistant/modelcatalog"
  闸门 + canaryfixture 故意越界样本；ToolRegistryContractTest 钉住"今天没有工具"
- 不改任何现有行为：NoopToolRegistry 恒返回空表，无调用者
```

**实测验收**（2026-11-30）：

```
ModuleBoundaryTest           Tests run: 6, Failures: 0  （原 4 + 新 2）
ToolRegistryContractTest     Tests run: 2, Failures: 0
PlatformPurityTest           Tests run: 2, Failures: 0
mvn compile                  通过
```

理由：形状先落、行为后接。这一步的验收是"闸门全绿 + 零行为变化"，不是"能用"。
