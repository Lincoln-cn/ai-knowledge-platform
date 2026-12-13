# Agent 能力 · 可行性评估

> **回答对象**：`D1–D28 已拍板决策 + 请 Code Agent 做可行性评估`（讨论基线，2026-11-30）
> **回答方式**：按 A–E 五组逐条，每条先给**判定**（可行 / 可行但需调整 / 不可行+替代 / 不确定），再给证据。
> **证据等级**：`【实测】` 本机跑出来的读数 · `【读码】` 读了具体文件行 · `【外部】` 官方文档 · `【推断】` 由前两者推的 · `【不确定】` 缺输入
> **没有做的动作**：本机 Docker Desktop 当前**未运行**（`npipe:////./pipe/dockerDesktopLinuxEngine` 连不上），所以一切需要真容器的读数都是 `【推断】` + 待跑命令，不是实测。这在这份文档里逐条标出。

---

## 零、三条必须在写代码前处理的结论

### ① D18 审计两段式在 `pf_audit_log` 上**不可行**（但不是无解）

【读码】`backend/src/main/resources/db/migration/platform/V56__platform_audit_log.sql:67` 与 `V58__platform_audit_retention.sql:22` 两处触发器：

```sql
raise exception 'pf_audit_log 只允许插入：审计记录不可修改、不可删除（13 §7.2 第 3 条）';
```

⇒ 这张表**物理上不能 UPDATE**。D18 的"调用前 `STARTED`（同事务）、调用后终态（独立事务）"如果两次都写 `pf_audit_log`，第二次一定抛异常。

**替代（不改既有纪律）**：两表按**语义**分工，而不是都写终态。

| 表 | 语义 | 可更新 | 写几次 |
|---|---|---|---|
| `tool_invocation` | 运行时状态机（`STARTED` → 终态 / `UNKNOWN`） | 可以 | 2 次（同一行） |
| `pf_audit_log` | 合规留痕（"这次调用发生过"） | 不可以 | **1 次，在终态** |

于是 D18 的意图（"先留痕再执行"）要用另一个位表达：`tool_invocation` 的 STARTED 行就是那个"先"。而 `pf_audit_log` 的 `TOOL_INVOKE` 一行写在终态——它描述的是"一次已经结束的调用"，这在审计语义上更正确（审计不该有一条永远不结束的记录）。

**代价**：崩溃后 `pf_audit_log` 里没有那次调用的记录。这**正是对的**——运维在 `tool_invocation` 里看到 `UNKNOWN`，比在审计里看到一条假 `STARTED` 更诚实。

### ② D13（120s）与现有 60s 闲置超时**直接冲突**，工具跑不满 120s

【读码】`backend/src/main/java/cn/lincoln/aiplatform/conversation/application/ChatService.java:1251-1256`（心跳线程）：

```java
if ((now - run.lastBusinessFrameAtNanos) / 1_000_000 >= properties.idleTimeoutMs()) {
  run.timedOut = true;
  run.upstreamStopped.set(true);
  return;
}
```

而 `lastBusinessFrameAtNanos` **只由业务帧刷新**（`:2589` 注释明写"心跳走另一条路，不刷新它"；`:2596` 是唯一的刷新点）。默认值：`idle_timeout_ms = 60000`、`heartbeat_interval_ms = 20000`（`conversation/V39__conversation_chat_settings.sql:31,33`）。

⇒ **工具执行 60 秒后，服务端自己判 `timedOut` 收尾并关流**，而工具还在容器里跑。用户看到的是"超时"，工具进程随后才被清理任务杀掉。

这条不是"要不要放宽 120s"的问题——**120s 永远跑不满**。必须二选一：
- **（推荐）工具期间发业务帧**：`tool_call` / `tool_result` 计入业务帧，且工具执行超过 `idleTimeoutMs` 时发一个 `tool_progress`（新事件）刷新时钟。这样 idle 语义不用动（"流确实在推进"），代价是多一种事件。
- （备选）把 `idleTimeoutMs` 在 Agent 应用上放大到 `max(120s, 工具上限)`——但这会连带放大**模型生成**的闲置容忍度，用户端"卡住不动"的时间从 60s 变成 120s，是产品退化。

### ③ 本期最大的不确定性不是 Docker，是"流式 + 工具循环"的形状

【实测】`grep -rn "ToolCallback\|ToolCallingManager\|toolCalling" backend/src/main/java` **零命中**。项目当前**没有任何工具调用基础设施**。

【读码】生产链路是 `SpringAiChatAdapter.java:150` `clientOf(model).prompt().messages(...).stream()`。Spring AI 的 `ChatClient` 内置工具循环是**阻塞执行**的：它自己调工具、自己回填，**不向调用方暴露中间事件**。而契约要求 `tool_call` / `tool_result` 两种帧。

⇒ 要么放弃 `ChatClient` 的自动循环、自己写（用 `ToolCallingManager` + 底层 `ChatModel`），要么**把工具阶段做成非流式**（正好与契约 `tool_call* → tool_result* → delta*` 的顺序一致）。第二条的改造面小得多，且不违反"本期不做多轮规划"。详见 A3。

---

## 一、组 A · 可行性

### A1. `docker-java` + mTLS 在现有部署形态下可行吗？

**判定：可行，但"部署形态"要先定死一个增量——三种形态的答案完全不同。**

【读码】仓库里**有两种**运行形态，不是一种：

| 形态 | 出处 | 后端跑在哪 | Docker 可达性 |
|---|---|---|---|
| **开发期** | 根 `docker-compose.yml:1-9` | 宿主机（IDE / `spring-boot:run`） | 本机 Docker Desktop，`npipe` 直连 |
| **交付期** | `deploy/docker-compose.yml` | **`app` 容器里** | **不可达**——容器内没有 docker 客户端、没有 socket、没有任何挂载 |

【读码】`deploy/docker-compose.yml` 的 `app` service 只有 `ports` / `environment` / `depends_on`，**没有 `volumes: - /var/run/docker.sock`**，也**没有 `2376` 相关环境变量**。而它自己的头注释承诺"一条命令起"：

```
JWT_SECRET="$(openssl rand -base64 48)" docker compose -f deploy/docker-compose.yml up -d
```

⇒ D12（Docker 地址/证书走环境变量）在**交付期**不是"配两个变量"，而是**三件事**，每一件都会让上面那条"一条命令"的承诺失效：

1. 宿主 Docker daemon 要开 TLS 并监听 `2376`（改 `/etc/docker/daemon.json` 或 systemd 参数，**要重启 daemon**）；
2. 签客户端证书 + 三段（ca/cert/key）落到宿主某目录，**再挂进 app 容器**；
3. app 容器到宿主 `2376` 的网络可达（`host.docker.internal` 在 Linux 上是 `extra_hosts` 才行）。

**这是本期第一个会让"内网离线交付"变复杂的决策点**，而且它落在运维手里，不在代码里的。

**A1-1：容器里连远端 daemon，出网和证书怎么解决？**
- 出网：不需要"访问互联网"，只需要 `app 容器 → 宿主 2376`。【推断】`deploy/docker-compose.yml` 里已有 `host.docker.internal` 的先例（`deploy/README.md:98` 用它连宿主 PG 与桩），所以这一跳在本项目是**已成立**的。
- 证书路径：`DOCKER_CERT_PATH` 指向挂载点，三个文件必须是**只读**（`ro`）。【推断】容器内 `appuser` 非 root（`deploy/Dockerfile`），所以证书的权限要让 `appuser` 可读——挂载进来的文件默认是 root 600，**这一格会失败**，且报错会是"证书读不了"。

**A1-2：daemon 在另一台机器时的延迟/抖动**
- 【推断】探测 30s 一次（D27）+ 建容器一次握手，单次 RTT < 5ms 时可忽略；跨机房（>20ms）会让"建容器"从 ~200ms 变成 ~1s，而**清理任务**（每 N 分钟扫全部容器）在大规模下会变成主要负载。本期只有一个工具、并发极低，**不构成问题**。真正的风险是**探测超时要设小**（建议 3s），否则"daemon 挂了"要等 30s 才在运维页变红。

**A1-3：`docker-java 3.3.4` 与目标 Engine 的 API 兼容性怎么验？**

【外部】`docker-java` 3.3.4 发布于 2023 年（对应 Docker Engine 24 时代）。当前 Docker Desktop / Engine 27–28 默认 API 1.46+，daemon 仍保留向下兼容（min API 1.24），所以**大概率能用**。

**但必须实测，命令如下**（本机 Docker 未起，所以这是待跑命令，不是结论）：

```bash
# ① daemon 的 API 版本与最小版本
docker version --format '{{.Server.APIVersion}}'
docker info --format '{{.ServerVersion}}'

# ② 用 docker-java 3.3.4 打一个最小请求（起一个 alpine，跑 echo）
#    工程化落地：一个 @Tag("docker") 的集成测试，daemon 不在时 skip 而不是红
mvn -B test -Dtest=DockerJavaSmokeTest      # 判据：ping + version + create+start+remove 全绿
```

**判定标准**：`ping` 里返回的 `ApiVersion` 若高于 `3.3.4` 已知的最大版本，`create` 可能收到 400 `client version too new`——这时只有两条路：升 `docker-java`（3.4.x/3.5.x 支持新 API），或降 daemon。**这是 D7 里唯一有"可能被迫改版本"风险的一格**，建议在 PR 0（探路）就验掉，不要留到实现期。

---

### A2. `DockerCliExecBackend` 用 `containerId` 模式时，实际行为是什么？

**判定：可行。之前"不会自动删除"的判断成立，但有三个隐藏坑，其中一个会让产物目录取不到。

【实测】javap 反编译 `spring-ai-agent-utils-docker-cli:0.14.0` 的结果：

```
DockerCliExecBackend implements ExecBackend, AutoCloseable
  run/start/workspace/containerId/close/builder()
  private boolean managedContainer; private Thread shutdownHook;
  private Path mountHostDirectory; private String mountContainerDirectory;
```

- **容器会被自动删除吗？不会。** `close()` 与 shutdown hook 只在 `managedContainer == true` 时 `docker rm`；传 `containerId(...)` ⇒ `managedContainer = false` ⇒ **两个清理点都跳过**。容器删除的责任完全在 D9 那个新模块。
- **`close()` 做什么？** 关掉 exec 会话相关的流/线程（`shutdownHook` 也在此时移除）。**不删容器、不删挂载目录**。
- **`ExecHandle.kill()` 是哪一个？** `【实测】`字节码里它走 `killInContainer(String, Process)` → `signalPid(...)`，即 **`docker exec` 进容器、对 PID 发 `TERM`/`KILL`**（字节码里两个信号串都在）。**不是 `docker kill`**——所以它只杀**那一次 exec 启动的进程树**，如果工具自己 fork 了后台进程（`&`/`nohup`），**杀不掉**。

**三个隐藏坑：**

1. **`containerId` 模式仍然必须 `mount(...)`**。`【实测】`字节码里有错误串 `No workspace mount configured - use image(...) with mount(hostDir, containerDir)`——它在 `run()` 里就抛，与 `managedContainer` 无关。⇒ **我们必须调 `mount()` 才能拿到 `workspace()`**，而这个 mount 就是产物目录。
2. **`PID_WRAPPER = echo $$ >"$1"; shift; exec "$@"`**（`【实测】`字节码常量）。它要求容器里**有 `sh`**。`python:3.12-slim` 有；**distroless / scratch 镜像没有** ⇒ D9 的容器镜像不能选极简 distroless，否则所有 exec 都 `LAUNCH_FAILED`。
3. **exec 会话残留**：`start()` 返回的 `ExecHandle` 持有输出流，**不读就会阻塞在管道缓冲区**（`isAlive()` 会一直 true）。适配器必须要么 `run()`（它内部 drain），要么在 `start()` 后持续读。`【推断】`——这个推断的依据是 `ExecHandle.newOutput(String marker)` 这个方法的存在，它说明设计上要求调用方主动拉取增量。

**判据（能红的断言）**：
```java
// 单元级，不需要 Docker：断言"没调 mount 就 run"抛出的消息里含 "No workspace mount configured"
// 集成级（需要 Docker）：containerId 模式跑一次 echo，断言
//   ① 结束后容器仍在（docker inspect 成功）
//   ② backend.close() 后容器仍在
```

---

### A3. 最小工具 `PythonCalcTool` 端到端能否在 PR 4 内跑通？

**判定：能跑通，但"PR 4"这个粒度装不下——因为它横跨 5 层，其中两层是全新代码。最可能卡住的是"流式 + 工具循环"（见零③），不是 Docker。**

【实测】项目当前**零**工具调用基础设施：`ToolCallback` / `ToolCallingManager` / `toolCalling` 全库零命中。

端到端链路的 5 段与各自的成熟度：

| 段 | 现状 | 工作量 |
|---|---|---|
| ① 模型生成 Python 代码（tool call） | **零**：要定义 `ToolCallback` 形状 + 给 `ChatClient` 传 `.tools(...)` | 中 |
| ② 拿到 tool call 参数（JSON） | **零**：要自己解析 `ToolCall` 的 arguments | 小 |
| ③ 容器内执行 | 有现成 `ExecBackend`（`run()` + `ExecHandle`） | 小 |
| ④ 产物从挂载目录取走 | **零**：要定目录布局 + 拷贝 + 登记 | 中 |
| ⑤ SSE 发 `tool_call`/`tool_result`/`artifact` | **零**：`EventKind` 要加两个值；`StreamAssembler` 要加两个 synchronized 方法 | 中 |

**最可能卡住的一步是 ①**，而且是**结构性的**，不是"实现难"：

【读码】`SpringAiChatAdapter.java:150` 的流式入口是 `ChatClient...stream()`。Spring AI 的 `ChatClient` 在**流式**下遇到 tool call 时，会自己执行工具（`ToolCallingManager`）并在同一个流里继续——但**它不给你"工具开始/工具结束"的事件**。而契约要的是 `tool_call* → tool_result* → delta*`。

⇒ 三条路径，**推荐第 3 条**：

| 方案 | 做法 | 代价 |
|---|---|---|
| a | 用 `ChatClient` 自动循环，**不发** tool 事件 | 违反 D20，前端看不到执行卡片 |
| b | 自己实现循环（底层 `ChatModel.stream` + `ToolCallingManager.executeToolCalls`） | 能拿到事件，但要重写 `SpringAiChatAdapter` 的流式那一半，且要处理 2.1.0 的一个行为变更：`MessageAggregator` 不再把流式 partial `ToolCallPart` 的参数拼进 call ⇒ 自研 `ChatModel` 必须自己发完整的 `ToolCallPart` |
| **c（推荐）** | **工具阶段非流式，最终答案才流式** | 首轮"决定调工具"要等完整响应（几百 ms～2s）；换来实现面小、与契约顺序天然一致 |

方案 c 的形状：

```
第 1 次 call（非流式，带 tools）→ 得到 ToolCall
  → 发 tool_call 事件 → 执行 → 发 tool_result 事件
  → 第 2 次 call（流式，带 tool 结果）→ 发 delta*
```

这也正好满足"本期不做多工具、多轮规划"（只有一次工具往返）。

**`python:3.12-slim` 的拉取会不会让第一次调用超时？**

【推断】镜像 ~50MB，冷拉取在慢网下可能 30–90s。而**第一次调用**正好叠加在 120s 预算里，加上容器创建（~1s）+ 执行（~1s），有真实概率超 120s。

**处置（不是"把超时调大"）**：
- 部署期**预拉**镜像（`docker pull python:3.12-slim` 写进 `deploy/README.md` 的交付清单，像现在 `ollama pull` 的写法）；
- 启动时**校验镜像存在**（`inspectImage`），不存在就记一条可读的启动日志 + 运维页红灯——而不是等第一次调用超时；
- 第一次调用仍超时的话，`InvocationResult` 返回 `TIMEOUT`，错误文案要能区分"镜像没拉"和"代码跑太久"（两者 README 里的处置完全不同）。

---

### A4. `AssistantType` 加 `AGENT` 后，`pickModelId` 的修改范围有多大？

**判定：改动小（一个方法 + 一个 SPI 字段），但**那个 SPI 字段会撞两条既有闸门**——这是 A4 真正的成本。

【读码】`conversation/application/ChatTurnWriter.java:774-800`：

```java
private UUID pickModelId(AppBindingPort.AppBinding app) {
  if (app != null && app.modelId() != null) return app.modelId();
  UUID configured = policyResolver == null ? null : policyResolver.defaultModelId();
  if (configured != null) { if (chatModels.isChatModelUsable(configured)) return configured; ... }
  return chatModels.pickChatModel().orElseThrow(...400 "当前没有可用的对话模型"...);
}
```

`【读码】`javadoc 明写："应用的 `modelId` 可以是 `null`（`WORKFLOW` 类型没有应用级模型）—— 那不是'出错'，而是'另挑一个可用的'这条正常降级输入"。⇒ **现状：一个 `WORKFLOW` 应用发起对话，会被拾一个模型、正常检索、正常作答**。这就是 D6 要修的 silent failure。

**加 `AGENT` 后的分支**（建议形状）：

```java
private UUID pickModelId(AppBindingPort.AppBinding app) {
  if (app != null) {
    if (app.kind() == AppKind.WORKFLOW) {          // 新增：显式拒绝，不再降级
      throw new BusinessException(BAD_REQUEST, "该应用是工作流类型，执行引擎尚未落地", ...);
    }
    if (app.modelId() != null) return app.modelId();
    // AGENT 没有应用级模型是合法的：它要跑工具循环，也要一个模型
    // ↓ 与"通用问答没有应用"共用降级，但**入口不同**，日志要说清是哪种
  }
  ... 现有降级
}
```

**★ 会撞的两条闸门（这是 A4 的隐藏成本）：**

1. **`AppBinding` 现在没有类型字段。** `【读码】` `platform/assistant/AppBindingPort.java:68-76` 的 record 是 `(appId, name, modelId, kbIds, multiTurn, thinkingEnabled, rolePrompt, promptTexts, retrieval)`（**六个字段**，没有 type）。要判 `WORKFLOW` 就必须加字段。
2. **加字段时不能直接 import `AssistantType`。** `AppBinding` 在 `platform` 包，`AssistantType` 在 `assistant` 模块。`PlatformPurityTest` 不管这条，但 **`ModuleBoundaryTest.java:44` 的 `MODULES.verify()` 管**——`platform → assistant` 是反向依赖，模块验证会红。⇒ 在 `platform` 侧定义纯枚举 `AppKind { STANDARD, AGENT, WORKFLOW }`，由 `assistant` 的适配器映射。

**新的 silent failure 风险**：如果 `AppKind` 里 `WORKFLOW` 分支只在"发起对话"拦、而"停止/重生成/分享"等路径没拦，就又是一条"某条路上静默降级"。**判据**：`pickModelId` 是唯一取模型的地方（`【读码】` 全文只有它调 `pickChatModel`），所以拦这里覆盖所有路径——但要写一条断言钉住"只有这一个调用点"。

---

## 二、组 B · 可靠性

### B1. 审计两段式在崩溃场景下的表现

**判定：见零①——两段式在 `pf_audit_log` 上不可行；改用状态机后，崩溃恢复有现成先例可抄。**

**B1-1：① 之后 ② 之前崩溃 ⇒ `STARTED` 行永远不更新，怎么收尾？**

【读码】项目里**已经有这个模式的实现**，而且写明了坑：`knowledge/application/StuckPendingParseReaper.java:104-140`。

它的三条关键设计，逐条对应到工具调用场景：

| Reaper 的做法 | 工具调用场景的对应 | 为什么必须这么做 |
|---|---|---|
| `fixedDelay` 而不是 `fixedRate`（`:107`） | 同样用 `fixedDelay` | 扫一轮超过间隔时，`fixedRate` 会堆积 |
| **先判 `runner.isInFlight(id)`**（`:115`）——"卡住"和"慢"是两件事，在跑的不判死 | 用进程内 `Map<InvocationId, Instant>` 判在途 | **这是防误伤的唯一手段**，不能只看时间 |
| 判定前**再读一次新鲜状态**（`:136`），不用过期结论覆盖现状 | 标 `UNKNOWN` 前重读 `status == STARTED` | 读后判、判后写之间可能刚好结束 |

**阈值**：不能小于 `单次超时上限 + 缓冲`，否则会把**正在跑**（还没到超时）的误判。D13 上限 300s ⇒ 判死阈值 **≥ 300s + 60s 缓冲 = 6 分钟**。

**★ 但这里有一个本期必须回答的问题（D 组之外，见 §六 F-2）**：`isInFlight` 是**进程内**状态。多实例部署时，A 实例的回收线程会把 B 实例正在跑的标成 `UNKNOWN`。本期 `deploy/docker-compose.yml` 是**单实例**（`app` 服务只有一个副本、没有 `scale`），所以**当前不炸**；但这条要写成显式假设（配置项 + 启动日志），否则第一次上 K8s 就是"工具全被判死"。

**B1-2：终态写入独立事务失败 ⇒ SSE 发 `error` 但库里是 `STARTED`，这个不一致可接受吗？**

**可接受，但必须让它可见，不能静默。**

- 【读码】现有先例 `AuditWriteFailedException` 的开发口径就是"**不提供尽力而为重载**"——写失败就抛，不吞。
- 工具调用的终态写失败时：**SSE 照发 `error`（用户已经看到失败），同时库里留 `STARTED`**。这两个读数不一致，但**方向是对的**：库里那条会在一轮回收后变 `UNKNOWN`，"未知"比"成功"诚实。
- **判据**：终态写失败时**必须**打一条 ERROR 级日志，含 `invocationId`，并且运维页的"执行记录"里 `UNKNOWN` 要能查到——否则运维只能靠"用户说没成功"来发现。

**★ 不要做的一件事**：不要在终态写失败时**回滚工具副作用**（产物已落盘、容器已跑完）。回滚不了，假装能回滚就是 `#` 本项目最怕的 silent failure。

---

### B2. 容器清理（D9）的可靠性

**判定：可行，但 D9 的"超龄 1 小时"依据不成立，而且清理任务自身的可靠性要按现有 Reaper 的口径重写。**

**B2-1：清理任务挂了怎么办？**

【读码】现有四个 `@Scheduled` 的先例，其中三个做对了一件关键的事：

- `AuditRetentionSchedule.java:20,32`：`@EnableScheduling` **只在配置开启时才生效**（`ConditionalOnProperty`），默认无调度线程；
- `StuckPendingParseReaper.java:126-130`：`catch (RuntimeException)` 记 ERROR 后**下一轮重试**，并注释"扫描是幂等的"；
- `DeletedDocumentCleanupSchedule` / `StuckSegmentingReaper`：同族。

⇒ D9 的清理任务要照抄这三条：**幂等（按 label 扫，删不存在的容器不报错）+ 单轮 catch + 只记日志不退出**。

**但"线程死了"这一层，本项目没有防线**（Spring 的 `@Scheduled` 线程池默认单线程，一个任务卡死会拖住其他任务）。【推断】本期只有一个清理任务，风险低；**建议**给清理用一个独立的 `TaskScheduler`（`spring.task.scheduling.pool.size=2`），并把这句写进配置注释——否则将来"留存清理卡住"会让"容器清理"一起停。

**B2-2：超龄阈值 1 小时，合法任务跑 50 分钟会不会被误杀？依据是什么？**

**会被误杀，而且 1 小时这个数的依据不存在。**

- D13 的**单次超时上限是 300s**。一个工具调用最长 300s ⇒ 容器最长存活 ≈ 300s + 创建 + 产物拷贝 ≈ **6 分钟**。
- ⇒ "1 小时"比实际需要**宽 10 倍**，它对"误杀"是安全的，但它让**泄漏的容器占着资源 1 小时**。而真正的判据不该是时间。

**建议改成两段判据（时间只是第二道）**：

```
① 主要判据：label 里的 invocationId 在 tool_invocation 里是终态（或不存在） ⇒ 可删
② 兜底判据：created > 25 分钟（超过"最长存活 × 3"） ⇒ 无论状态都删（防状态表本身坏了）
```

理由：只按时间删，"合法但慢"和"泄漏"无法区分；只按状态删，状态表坏了就删不掉。两条一起才是 fail-safe。

---

### B3. 停止语义（D13 + D14 + 虚拟线程）

**判定：D14 已经是现状（不是新工作），停止链路能通，但有两处要补。**

**B3-1：虚拟线程已开**

【实测】`backend/src/main/resources/application.yml:30-32`：

```yaml
threads:
  virtual:
    enabled: true # ADR-01：IO 密集用虚拟线程，不用响应式（09 §4.5）
```

⇒ D14 不用做任何事。**但要写明**：`ExecHandle.kill()` 是阻塞 IO（`docker exec` 一次往返），在虚拟线程上没问题——**不要**把它放进 `synchronized` 块里（会钉住载体线程）。

**B3-2：虚拟线程 + `ExecHandle.kill()` 的时序，"信号发出去了但 kill 没执行"可能吗？**

**可能，而且是一个真实的竞态。** 三处：

1. `kill()` 内部要 `docker exec` 进容器跑 `kill`，**这是一次网络往返**。如果 daemon 抖动/容器已被删，它会抛异常 ⇒ 必须 `catch` 并**仍然**写 `CANCELLED` 终态（否则库里留 `STARTED`）。
2. 停止信号到达时，工具可能**刚刚返回**。此时的正确行为是"照常收尾为 SUCCEEDED"，而不是"标 CANCELLED"——否则用户会看到"已取消"但产物是完整的。**判据**：`cancel` 与 `run` 的返回要有一个共享状态判断（`tool_invocation.status` 的 CAS），先到者赢。
3. `ExecHandle.kill()` 只杀 exec 启动的进程树（见 A2）。**如果 Python 脚本 fork 了子进程，杀不掉**。⇒ 本期 PythonCalcTool 必须**禁用 fork**（`subprocess`/`multiprocessing` 都不让用），或者接受"有残留进程，靠容器删除兜底"。

**B3-3：停止时工具正在写产物，产物会不完整吗？半截文件算不算产物？**

**会不完整，而且"半截文件算产物"是必须显式回答的问题。**

D15 说"产物只认挂载目录文件"——但**文件存在 ≠ 文件完整**。三条处置，建议第 1 条：

1. **只在工具返回 `SUCCEEDED` 后才登记 `artifact` 行**。`CANCELLED` / `TIMEOUT` / `FAILED` 时已落盘的文件**不登记**（留在挂载目录里，由清理任务连同容器一起删）。这最干净：产物列表里不会出现半个文件。
2. 登记但标 `incomplete`（加一列）——多一列、多一个状态，前端要多一个渲染分支，本期不值得。
3. 校验大小/digest 后登记——对"写了一半但大小对"的情况仍然会漏判。

**判据（能红的断言）**：mock 一个"写 100 字节后抛异常"的工具，断言 `artifact` 仓储里**没有**这一行，且 `tool_invocation` 是 `FAILED`。

---

### B4. 超时边界（D13）

**判定：见零②——不是"交互没实测过"，而是**服务端会先掐断**，D13 的 120s 目前跑不满。**

D13 的两个数（120s 默认 / 300s 上限）与 SSE 的 60s 闲置超时的关系：

| 层 | 值 | 谁在计时 | 工具 90s 时会发生什么 |
|---|---|---|---|
| 服务端 idle（`idleTimeoutMs`） | **60s** | 心跳线程（`ChatService.java:1251`） | **60s 时判 `timedOut`，发 error + done** |
| 服务端心跳 | 20s | 心跳线程（`:1258`） | 心跳照发，但**不刷新** `lastBusinessFrameAtNanos` |
| 上游 HTTP 超时 | `idleTimeoutMs` | `Duration.ofMillis(...)`（`:692`/`:1153`） | 工具不走上游 HTTP，不受影响 |
| 浏览器/反代 | 无固定值 | — | Nginx `proxy_read_timeout` 默认 60s，但心跳 20s 会重置 |

⇒ **前端不会先断，是服务端先收尾**。所以 B4 的答案不是"调大 idle"，而是**工具期间必须有业务帧**（零②）。

**可执行断言（本期必须有一条）**：

```java
// 用一个 sleep 75s 的假工具（可用 --fast 开关缩短到 7.5s 跑 CI）
// 断言：done 事件的 status 不是 TIMEOUT；且 tool_result 先于 done 出现
```

---

## 三、组 C · 架构与现有代码的冲突

### C1. `ToolPort` 形状与 `conversation` 域的耦合

**判定：`conversationId` 本身不引入反向依赖（已有先例），但**"ArchUnit 钉死"目前并不存在这条规则**，要新写；而工具事件的写入顺序**有现成机制**可用。

**C1-1：`InvocationRequest` 里的 `conversationId` 怎么传而不引入反向依赖？**

**照抄一个已存在的同族端口即可。**

【读码】`platform/knowledge/ConversationAttachmentPort.java`：接口在 `platform`、实现在 `knowledge`，参数里带 `conversationId` / `ownerId` / `attachmentId` / `displayName` / `content` / `classification`。它的 javadoc 把这件事写得很清楚："`conversation` 的模块声明里没有 `knowledge` 这一项 —— 那是刻意的"。

⇒ `conversationId` 是一个 **`UUID` 值对象**，不是对 `conversation` 包的依赖。适配器层拿到它只是当作字符串/不透明 id 用（写进 `tool_invocation` 列），**不需要 import 任何 `conversation` 类**。

**★ 但"ArchUnit 钉死"要新写。** 【读码】`ModuleBoundaryTest.java:92-99` 只有一条方向规则：

```java
noClasses().that().resideInAPackage("...retrieval..")
    .should().dependOnClassesThat().resideInAPackage("...conversation..")
```

**没有**"toolkit 不得依赖 conversation"这条。交接包 §2.1 说"依赖方向靠 ArchUnit 钉死 + 金丝雀"——**这条规则今天不存在**，本期要新增，并按 `ModuleBoundaryTest` 的金丝雀写法（同一规则跑 `canaryfixture` 必须失败）。

**另一条硬约束**：`PlatformPurityTest.java:32-53` 规定 `platform` 包**不得依赖 `org.springframework.ai..`**、也不得依赖 `reactor..`。⇒ `ToolPort` 的 schema 类型**必须是自己的 record**，不能直接用 Spring AI 的 `ToolCallback`/`ToolDefinition`；后者只能出现在 toolkit 模块内部。

**C1-2：工具执行（虚拟线程）往单线程 `ChatStreamWriter` 写 `tool_call`/`tool_result`，怎么保证顺序？**

**用 `StreamAssembler`，不要碰 `ChatStreamWriter`。**

【读码】`conversation/domain/stream/StreamAssembler.java:49-50` 的类注释写得明明白白：

> 传输层有**两个写者**：模型线程与心跳线程会并发调用同一个实例（GitHub issue #146）。本类用**监视器（`synchronized`）串行化所有状态读写**。

⇒ 所有公开方法都是 `synchronized`（`:149/170/235/295/378/431`），`finish()` 还有 `settled` 守卫（`:409`）。**这就是现成的串行化机制**，工具线程只要调 `assembler.toolCall(...)` / `assembler.toolResult(...)` 两个新方法即可，顺序天然被监视器串行化。

**★ 一个必须注意的点**：`tool_call`/`tool_result` 的写入**必须发生在 `delta` 之前**（契约顺序），而工具阶段本身是阻塞的（方案 c）。⇒ 顺序天然成立，但要**断言**：`assembler.events()` 里第一个 `TOOL_CALL` 的下标 < 第一个 `DELTA` 的下标。

---

### C2. `artifact` 表与现有 `ScopeFilter` 的集成

**判定：可行，且**不需要改 `ScopeFilter` 实现**、也不影响现有查询性能——但 `artifact` 必须实现 `OwnedResource`，不能绕过它。

**C2-1：需要改 `ScopeFilter` 吗？还是仓储自己拼条件？**

【读码】`platform/access/ScopeFilter.java` 的形状是 `record(me, scope, myRoles, maxClassification, clLabels, myOrgIds)` + `canSee(OwnedResource, Instant)`。而 `OwnedResource`（`platform/access/OwnedResource.java`）要求三件：`ownerId()` / `visibility()` / `grants()`。

三条路：

| 路 | 做法 | 判定 |
|---|---|---|
| a | 改 `ScopeFilter` 加一个"产物专用"方法 | **不要**。`ScopeFilter` 的 javadoc 明写"可见性判定只有一处实现"，加第二个方法就是第二个真相源 |
| b | 仓储自己拼谓词（`owner_id = me OR scope=ALL` + 密级） | 可行但**绕过唯一实现**，同一段逻辑会在产物和知识库之间分叉 |
| **c（推荐）** | `artifact` 实现 `OwnedResource`：`visibility()` 恒 `PRIVATE`、`grants()` 恒空 | **可行且语义正确**：产物就是"只有我能看"的资源，共享走会话而不是产物级 grants |

D24 说"产物可见性只看自身（owner + 密级 + ScopeFilter）"——这与 c **完全一致**：`canSee` 里 `scope == ALL` 时直接 `true`（管理员），`me.equals(ownerId)` 时 `true`，否则看 `visibility`（恒 PRIVATE ⇒ 只有 owner 能看）。**没有 grants 分支**。

**C2-2：改了会不会影响现有知识库/文档查询性能？**

**不会——因为不用改。** `canSee` 是**纯内存判定**（`myOrgIds` 在构造范围时已一次查询展开，`ScopeFilter.java:26` 注释明写"在那里查库就是 N+1"，展开在构造范围时一次完成）。产物的仓储要做的只是"把 `canSee` 的结果拼进 SQL 谓词"，与知识库同构。**真正的风险**是产物的列表要 JOIN 会话（取"来源会话名"），那要看 D24 是否要列表接口返回会话标题——如果只返回 `conversationId` + `visible` 布尔，就没有 JOIN。

---

### C3. 管理员"运行时状态"页的权限

**判定：加新权限点**不会**让 ArchUnit 红，但会让**前端门禁脚本红**（因为新增菜单），而且**只读页的权限不会被任何闸门强制**——这是本期最容易被漏的一格。

**C3-1：新权限点还是复用 `system:view`？**

【读码】`identity/infrastructure/PermissionCatalog.java:72-98` 的权限点里**没有 `system:view`**，只有 `SYSTEM_MANAGE`（"账号与权限"）、`AUDIT_VIEW`（"审计记录查看"）。⇒ 复用 `system:manage` 是最省事的，但语义上"运维看沙箱状态"与"账号与权限"不是一件事。

**建议新增一个**：`RUNTIME_VIEW("runtime:view", "运行时状态", "系统")`。成本极低——`PermissionCatalog` 启动时**幂等同步**（`:18/:48` 注释、`:111` 方法注释、`:34` 写"代码权威"），加一行就进库，且会顺带清理已删除的点（`:143-154`）。

**C3-2：加新权限点，前端 11 个脚本里的 `verify_permissions` 会不会红？**

**会红，但不是因为权限点——是因为新增菜单。**

【读码】`frontend/verify_permissions.py:39-43` 读 `src/router/routes.ts` 的 `navGroups` 与一份**手写的顶栏期望表**比对，注释写着"过去的做法是人眼对齐，结果漏了两次（`#346`）"。⇒ 新增"系统管理 → 运行时状态"必须在 `routes.ts` 的 `navGroups` 与脚本的期望表**两处同步**，否则红。

**★ 更要紧的一条**：`AuthorizationDeclarationTest` **只管写端点**（`ModuleBoundaryTest` 同族的 `isWriteEndpoint` 判 `POST/PUT/PATCH/DELETE`）。运行时状态页是 **GET** ⇒ **不会被这条闸门强制声明权限**。而 `235 个 @PreAuthorize` vs `99 个 @GetMapping`（【实测】）说明团队习惯是逐个加的——但"习惯"不是闸门。本期新增的 2 个 GET（运行时状态、产物下载）**必须人工确认带 `@PreAuthorize`**，否则就是"所有登录用户都能看沙箱状态 / 下载别人产物"。

---

### C4. `docker-java` 与现有依赖树的冲突

**判定：会冲突，但**选对 artifact 就没有**——绝不能用聚合包 `docker-java`。**

【实测】`com.github.docker-java:docker-java:3.3.4` 的 pom（阿里云仓库拉取）依赖**四个 compile 模块**：

```
docker-java-core / docker-java-transport-jersey / docker-java-transport-netty / jcl-over-slf4j
```

⇒ 聚合包会带进 **Jersey（JAX-RS 实现）+ Netty**。Netty 与现有 `spring-boot-starter-webmvc`（Servlet，Tomcat）无关但会进类路径；Jersey 会带 `jakarta.ws.rs.*`。这两个都是纯负载。

【实测】`docker-java-core:3.3.4` 的真实依赖：

```
docker-java-api / docker-java-transport / slf4j-api / commons-io / commons-compress
/ commons-lang3 / jackson-databind / guava / bcpkix-jdk18on
```

【实测】`docker-java-transport-zerodep:3.3.4`：`docker-java-transport` + `slf4j-api` + **`jna 5.13.0`**。

与项目现状对照（`【实测】mvn -o dependency:tree -Dincludes=...`）：

| 依赖 | 项目现状 | 结论 |
|---|---|---|
| `com.fasterxml.jackson.core:jackson-databind` | **已在**，`2.21.5`（由 `spring-ai-starter-model-openai:2.0.1` 带进来） | **不新增**（版本由 BOM 统一） |
| `com.google.guava:guava` | **不在**树里 | **新引入**（~3MB） |
| `org.bouncycastle:bcpkix-jdk18on` | 不在树里 | **新引入**（mTLS 要用，绕不开） |
| `net.java.dev.jna:jna` | 不在树里 | **新引入**（zerodep 传输层用，绕不开） |
| `commons-compress` / `commons-lang3` / `commons-io` | 大概率已在（Tika/DJL 链路） | 版本由 BOM 管 |

⇒ **建议引三件**：`docker-java-core` + `docker-java-transport-zerodep`（**不要** `docker-java` 聚合包、不要 jersey/netty 传输）。

**怎么验（可执行）**：

```bash
cd backend
# ① 断言"只多出预期的三件"，并确认没有 jersey/netty 混进来
./mvn-jdk25.cmd -o dependency:tree -Dincludes=com.github.docker-java:*,org.glassfish.jersey.*:*,io.netty:*,org.bouncycastle:*,com.google.guava:*
# 判据：jersey.* 与 io.netty 必须 0 命中；docker-java-core 与 transport-zerodep 各一行

# ② 启动测试：一个 @SpringBootTest 只加载上下文不建容器
./mvn-jdk25.cmd -o test -Dtest=AiPlatformApplicationTests
# 判据：上下文起得来（JNA/bcpkix 在类路径上时最容易在静态初始化阶段炸）
```

**★ 还有一个版本线的坑**：`docker-java 3.3.4` 的 `jackson-databind` 声明版本是 2.15.x 左右，会被 BOM 的 2.21.5 覆盖——这**通常**没问题，但 `docker-java` 用的是 Jackson 2 的 `ObjectMapper` 做 API 序列化，**跨大版本**（2.15 → 2.21）有已知的 `@JsonCreator` 严格性变化。⇒ 第 ② 条启动测试**不足以**证明 API 序列化正常，必须加一条**真 daemon 的 ping 测试**（A1-3 的那条）。

---

### C5. `AssistantType` 加 `AGENT` 对导入导出、种子数据的影响

**判定：改 4 处字符串 + 2 处分支 + 1 个迁移；种子数据**不受影响**（已实测只有 SIMPLE）。

**C5-1：`AssistantService.java:819-825` 的导入导出逻辑要改吗？**

**要改（文案 + 分支），位置有 3 处：**

| 位置 | 现状 | 要改什么 |
|---|---|---|
| `AssistantService.java:819` | `"应用类型必填（SIMPLE / WORKFLOW）"` | 文案加 `AGENT` |
| `AssistantService.java:825` | `"应用类型只支持 SIMPLE / WORKFLOW"` | 同上（这是**用户可见的错误文案**，不改就是一句假话） |
| `AssistantService.java:775` | `if (type == AssistantType.WORKFLOW)` → 加"流程定义未落地"依赖提示 | `AGENT` 也要加一条依赖提示（"工具集在执行引擎配套后端落地前为只读"），否则导入一个 AGENT 应用时**没有任何提示**告诉用户"工具配置可能不完整" |
| `AssistantService.java:1071` | 同上，导出侧 | 同上 |

**注意**：`parseBundleType` 用的是 `AssistantType.valueOf(value.toUpperCase())`（`:822`）——加枚举值后它**自动**能解析 `AGENT`，**不需要**改解析逻辑，只需要改那两句文案和两条分支提示。

**C5-2：`db/seed` 里的示例数据有没有 `type=WORKFLOW` 的应用？加 `AGENT` 后会不会变非法值？**

【实测】`backend/src/main/resources/db/seed/V900__sample_business_data.sql:167-186`：两个应用**都是 `'SIMPLE'`**（`:176`、`:184`）。

⇒ **种子数据不受影响**。但 **check 约束要改**：`assistant/V29__assistant_app.sql:77`：

```sql
constraint chk_as_type check (type in ('SIMPLE', 'WORKFLOW'))
```

⇒ 必须新加一个迁移 `alter table as_assistant drop constraint chk_as_type; ... check (type in ('SIMPLE','AGENT','WORKFLOW'))`。**这条迁移不能漏**——漏了的话，插入 `AGENT` 会抛约束违反，而**创建接口返回的是 500**（不是 400），用户看到的是"服务器错误"。

**★ 还有一处容易漏**：`assistant/infrastructure/AssistantRepositoryAdapter.java:207` 有按 `type` 的过滤谓词（`cb.equal(root.get("type"), filter.type())`）。前端如果有"按类型筛选"的 Tab（`SIMPLE`/`WORKFLOW`），加 `AGENT` 后要么加一个 Tab、要么它会成为"筛不到"的一类。**这属于 §3.4 的界面口径**，交接包没提，但用户能看见。

---

## 四、组 D · 重新评估

### D1. `--network none` 的实际效果

**判定：`DockerCliExecBackend` 侧不会覆盖网络策略（确定）；`docker exec` 进 network-none 容器是否可用**未实测**（本机 Docker 未起）——但风险低，且有明确判据。**

**D1-1：`containerId` 模式时它怎么知道容器已有网络策略？会不会内部又尝试配置网络？**

**它不知道，也不尝试。**

【实测】`DockerCliExecBackend$Builder` 的方法只有七个：`dockerCommand / containerId / image / mount / containerWorkingDirectory / environment / shellCommand`——**没有任何 network 相关参数**（这正是我上一轮指出的缺口）。

【实测】字节码里的 docker 子命令只有 **`exec`** 与 **`rm`** 两种。⇒ `containerId` 模式下它只会 `docker exec`，**不碰容器配置**。网络策略 100% 由 D8（平台自己 `docker run --network none`）决定。

**D1-2：`docker exec` 到 `--network none` 容器里，会不会因为网络不通而失败？**

**不会因为"没有网"而失败**——`exec` 走 daemon 的 control plane，与被 exec 的容器的网络栈无关。真正会失败的是**容器内进程自己要访问网络**（`pip install`、`curl`、DNS 解析）。

⇒ 本期 `PythonCalcTool` 只要**不 import 任何需要下载的东西**、只用标准库，`--network none` 完全够用。**但要写清楚**：这是"本期工具恰好不需要网"，不是"工具永远不需要网"——将来接需要网的工具（爬网页、调 API）时，`--network none` 会变成硬阻塞，而 `#72` 的外发口径就是为那一天准备的。

**判据（等 Docker 起来后跑，3 行）**：

```bash
docker run -d --network none --name aip-none-probe python:3.12-slim sleep 300
docker exec aip-none-probe python -c "print(1+1)"      # 判据：打印 2
docker exec aip-none-probe python -c "import urllib.request;urllib.request.urlopen('http://x',timeout=2)"
                                                       # 判据：抛 DNS/连接错误（证明无网）
docker rm -f aip-none-probe
```

**注意第二条的价值**：它同时证明了"容器确实无网"——只跑第一条会让人误以为"有网时也是这个结果"。

---

### D2. `ContentFilteredException` 的映射（PR 1）

**判定：补映射是必须的；"自定义 `finish_reason` 误触发"的风险**低**，但缺一条断言，而且本项目的上游是**自研网关**，不是官方 OpenAI 客户端——这一层要单独确认。

【外部】官方 2.1.0 升级指南的口径是：`entity()` 在**generation 的 finish reason 类别为 `FILTERED`** 且**文本为空或无法转换**时抛 `ContentFilteredException`。

- `FILTERED` 的**类别判定**由 `ChatGenerationMetadata.getFinishReasonCategory()` 做，新增的枚举是 `COMPLETED / TRUNCATED / TOOL_CALL / FILTERED / OTHER / UNSPECIFIED`（同上）。
- 【不确定】"自定义字符串（如 `insufficient_system_resource`）如何归类"——指南只列了 `content_filter` / `refusal` / `guardrail_intervened` / `SAFETY` 这几个值。非标准值**大概率**归 `OTHER`，⇒ 不会误触发 `ContentFilteredException`，会走"转换失败"那条路（被 `SpringAiChatAdapter:192-205` 现有的 `catch (RuntimeException)` 包成 `BusinessException(UPSTREAM_UNAVAILABLE)`）。

**⇒ 误触发的条件是"两个条件同时成立"，只满足一个不会抛。** 真正的风险方向相反：**该抛的没抛**——上游返回 `content_filter` 但带了一小段文本，`getText()` 非空 ⇒ 不抛 ⇒ 继续走 BeanOutputConverter ⇒ 抛一个难读的解析错误。这不是"误触发"，是"错误文案不友好"。

**判据（一条单测，不需要上游）**：

```java
// 构造一个 ChatResponse，metadata 里 finishReason="insufficient_system_resource"，text="{}"
// 断言：抛的是 BusinessException(UPSTREAM_UNAVAILABLE)，**不是** ContentFilteredException
```

**★ 要确认的一件事**：`SpringAiChatAdapter` 用 `NativeSpringAiChatModel`（自研）包上游，**`getFinishReasonCategory()` 是否被这个自研模型正确填充**。如果自研模型只填 `getFinishReason()`（字符串）而不填 category，那 `ContentFilteredException` 分支**永远不会触发**——这个"补映射"就变成死代码。这是 D2 里唯一有"做了等于没做"风险的一格，**必须先读 `NativeSpringAiChatModel` 的 `ChatResponseMetadata` 构造点**。

---

### D3. `agent-utils` 的 `provided` 依赖

**判定：升到 2.1.0 后风险**基本消除**，但 `provided` 还有两个与版本无关的坑要登记。**

【实测】`spring-ai-agent-utils-common:0.14.0` 的 pom：`spring-ai-client-chat:2.1.0` 与 `spring-ai-session:2.1.0` 都是 **`<scope>provided</scope>`**；`spring-web:7.1.0` 也是 provided。

**D3-1：升到 2.1.0 后，风险消除吗？**

**是的，主风险（跨版本 NoSuchMethodError）消除**：编译期按 2.1.0 编、运行期也是 2.1.0 ⇒ 一致。

**但 `provided` 的语义本身有两个坑**：

1. **`provided` 不传递**。如果将来某个模块只引 `docker-cli`（不引 `spring-ai-client-chat`）而用了它的 `ExecBackend` 接口，**编译期直接红**——这是好事（早发现），但要在 pom 注释里写清"引用者必须自己保证 Spring AI 在类路径上"。
2. **`spring-web:7.1.0` provided**：项目用 Boot 4.2.0 ⇒ `spring-web` 是 7.1.x，**恰好一致**。但 Boot 4.2.0 若带 `spring-web 7.1.1`，就是"编译期 7.1.0 / 运行期 7.1.1"——**patch 级差异，风险极低**，但值得在升级时看一眼 `mvn dependency:tree -Dincludes=org.springframework:spring-web`。

**★ `provided` 的第三个坑（最容易忘）**：`provided` 的依赖**不会出现在 `docker build` 的 jar 里**（本来就在项目自己的依赖里，没问题），但它**会让"直接跑某个 agent-utils 的 main/测试"失败**——本期不跑它的 main，无影响。

**建议的版本纪律**（写进 pom 注释，可执行）：

```xml
<!-- 升级顺序硬约束：Boot → Spring AI → agent-utils，前一步全绿才动下一步 -->
<!-- 断言：mvn -o dependency:tree -Dincludes=org.springframework.ai:* 只出现 2.1.0，且无 2.0.x 残留 -->
```

---

### D4. 事件命名 `tool_call` / `tool_result`

**判定：D20 的"两种事件"是对的（一种事件做不了"配对"）；但订正 `06:439` **不够**——全仓有 **4 处**引用"新增一种 `tool` 事件"，要一起改。**

【实测】`grep -rn "tool.*事件" docs/` 的命中（共 4 处正文 + 我自己的交接包）：

| 文件:行 | 原文 | 要改成 |
|---|---|---|
| `docs/系统设计方案/03-关键机制设计.md:60` | "只需**新增一种 `tool` 事件**（用于告知前端'模型正在调用某工具''工具返回了什么'）" | 指出"一种事件"承载不了"配对与乱序检测"，改为 `tool_call`/`tool_result` 两种，按 `invocationId` 配对 |
| `docs/系统设计方案/03-关键机制设计.md:775` | 风险表："新增一种 `tool` 事件即可，既有语义不变" | 同上口径 |
| `docs/系统设计方案/06-版本演进与扩展点.md:140` | §3.0.2 表："**新增 `tool` 事件**" | 同上 |
| `docs/系统设计方案/08-后端模块与通用能力支撑.md:611` | 帧编码表："可扩展（V1.0 加 `tool` 事件即可）" | 同上 |

**为什么要改 4 处而不是 1 处**：这 4 处在**同一批设计册**里，读的人可能是任意一册的任意一节。只改 `06` 会留下三处"一种事件"的旧口径，而那三处读起来都像是"已经想清楚了"——正是本项目 `#40`（同一状态四处各写一份）那类病的形状。

**另外两处要同步（不是设计册，是代码与契约）**：

- `conversation/domain/stream/EventKind.java` 的 javadoc（加两个枚举值 + 一句"按 invocationId 配对、串行严格交替"）；
- `frontend/src/lib/sse.ts` 的 `switch`（事件名分支）与 `frontend/src/api/stream-types.ts`（类型定义）；
- `conversation/domain/stream/StreamContractCrossCheckTest`（它会逐字比 `stream-types.ts` 与 `sse.ts` 的字段名，**改漏一处就红**——这是好事，是免费的闸门）。

---

## 五、组 E · 你没提到但会影响本期的问题

### E1. 实现前最担心的 3 个技术风险

#### 风险 1：工具阶段与现有 60s 闲置超时打架（**最高**）

- **为什么会发生**：`ChatService.java:1251` 的 idle 判据只看 `lastBusinessFrameAtNanos`，而心跳**故意不刷新**它（`:2589` 注释）。D13 的 120s 工具执行在 60s 时被服务端判超时，工具进程成了"孤儿"（用户看到失败、容器还在跑）。
- **怎么发现**：用一个 `sleep 75s` 的假工具跑一轮。症状是 `done` 的 `status=TIMEOUT` 而 `tool_result` 从未出现。**这个 bug 不会在单测里出现**（单测不走真流），只在集成测试或手测时出现。
- **怎么缓解**：`tool_call`/`tool_result` 计入业务帧 + 工具执行期间每 20s 发 `tool_progress`（零②）。并加一条集成断言（B4）。

#### 风险 2：产物路径空间在"app 在容器里"的形态下不共享（**高**）

- **为什么会发生**：D8 让平台自己 `docker run -v <hostPath>:<containerDir>`。当平台**自己也在容器里**（`deploy/docker-compose.yml` 的 `app`）时，`<hostPath>` 必须是**宿主的**绝对路径，而平台进程看到的是**容器内**的路径。两者不是同一个文件系统。
- **怎么发现**：交付态起 compose，跑一次工具，`artifact` 登记成功但 `FileStorePort.read(key)` 抛"文件不存在"。开发期（IDE）**不会复现**——这是最坏的一种"只在交付形态出现"。
- **怎么缓解**：**不要用宿主 bind mount，用命名卷**。`docker run -v aip-tool-artifacts:/work`（卷名），`app` 容器也挂 `aip-tool-artifacts:/var/lib/aip/artifacts` ⇒ 两个容器看到同一个卷，路径空间一致。**代价**：卷里的文件在宿主上不在一个直观路径（这是好事，减轻"产物散落在宿主"的隐患）。**判据**：一条在 compose 形态下跑的通路测试（不是 IDE 里跑）。

#### 风险 3：`pf_audit_log` 的只追加触发器在实现到一半时才发现（**中，但代价高**）

- **为什么会发生**：D17/D18 写的是"两表一个写入口、两段式"。`pf_audit_log` 的不可更新是**数据库触发器**，不是注释——它不会在"编译/单测"阶段暴露，只会在**第一次跑真事务**时抛 `raise exception`。
- **怎么发现**：任何一条 `update pf_audit_log ...` 的集成测试都会红。但如果没有这条测试，就是"上线后审计写不进去"。
- **怎么缓解**：见零①的替代（`tool_invocation` 状态机 + `pf_audit_log` 仅终态一行）。**并加一条金丝雀**：`update pf_audit_log set result='X'` 必须抛异常——证明触发器真的在（否则将来有人为了"方便"把触发器删了也没人知道）。

### E2. 最可能"做不完"的 2 个任务

#### ① 最小工具的端到端链路（PR 4）

**原因**：它横跨 5 层，其中 3 层是全新代码（工具循环、tool 事件、产物登记），而**工具循环这一层与现有流式结构有结构性冲突**（零③）。这不像"写一个类"，更像"改一条主干道"。如果方案 c（工具阶段非流式）被接受，工作量可控；如果要求"工具阶段也流式"，那是重写 `SpringAiChatAdapter` 的流式半边，本期做不完。

**建议**：把它拆成两个可验收的半步——
- 半步 1：**假工具**（固定返回 `{"result": 42}`）跑通 `tool_call → tool_result → delta → done` 全链路（含前端卡片渲染）——这一步证明"形状对了"；
- 半步 2：把假工具换成"容器里跑 Python"——这一步只换执行器，形状不变。

#### ② 容器清理 + 崩溃恢复

**原因**：**多实例语义没定**（B1 的 `isInFlight` 是进程内状态）。本期单实例，做出来是"能跑但有一个未写明的假设"；而一旦写上"单实例假设"，将来上多实例就是返工。这个坑现在不做也躲不掉，但"做到多实例正确"要引入分布式租约（新表/新列/新任务），远超本期。

**建议**：本期**显式写死单实例假设**（配置项 + 启动日志 + 一处断言"多副本时拒绝启动或告警"），把它登记成一条 Issue，而不是假装做完了。

### E3. 如果只能保一个，哪个环节绝对不能砍？

**保"事件契约 + 假工具跑通全链路"，砍"容器里真跑 Python"。**

理由不是"先易后难"，而是**风险的位置**：

- 本期唯一不可逆的东西是**契约**（`tool_call`/`tool_result`/`artifact` 的字段、配对规则、与 `delta` 的顺序、`AssistantType` 加 `AGENT`）。契约一旦发布，前端、文档、闸门全部跟着走，改起来要动 4 处设计册 + 2 个契约文件 + 3 个测试（D4 的表就是证据）。
- 而"容器里跑 Python"是**实现**，它的接口（`ExecBackend.run`）是现成的、稳定的、有官方签名可依的。换实现不动契约。

⇒ **先钉契约（用假工具），再把实现填进去。** 这样即使实现延期，交付的也是一个"已发布、已测、可被下一个工具复用"的骨架；反过来（先做容器、契约后补）则会得到一个"能跑但没人能接"的东西——而 `#78`（留了数据层却被读成已接入）就是这个形状。

---

## 六、D1–D28 逐条判定表

| # | 决策 | 判定 | 依据 / 要改什么 |
|---|---|---|---|
| D1 | 改 ROADMAP，工具调用+审计挪进版本计划 | **可行** | 要同时订正 `ROADMAP:916/:1102` 的 A 类裁定、`:840` 的 V1.0 排期，并说明 `#294` 的关闭需要重开或补评论 |
| D2 | 本期做通一条最小链路 + 一个最小工具 | **可行，但建议拆半步**（E2①） | 假工具先通契约，再换真执行器 |
| D3 | 用户侧零新增页面，管理员一个只读页 | **可行** | `PermissionCatalog` 加 `runtime:view`；`routes.ts` + `verify_permissions.py` 期望表同步（C3-2） |
| D4 | 复用 `AssistantType` 加 `AGENT`，不加 `mode` | **可行** | 与 `02:230`、`AssistantType.java:15-17`、`assistants.ts:15` 三处一致 |
| D5 | 三处同步改 | **不够，要 6 处** | 枚举 / `chk_as_type` 迁移 / 前端类型 / **`AssistantService:819,825` 文案** / **`02:230`** / **`06` 与 `ROADMAP` 的类型表述** |
| D6 | WORKFLOW 创建+对话双拒，修 `pickModelId` | **可行** | 要新增 `AppKind`（platform 侧，不能 import `AssistantType`，C5/A4）；拦点在 `ChatTurnWriter:774`，是唯一取模型处 |
| D7 | `docker-java` Remote API + mTLS | **可行，但要具体到 artifact** | **只引 `docker-java-core` + `docker-java-transport-zerodep`**；聚合包带 jersey+netty（C4） |
| D8 | 平台自建容器，`containerId` 交给适配器 | **可行** | `containerId` ⇒ `managedContainer=false` ⇒ 不自动删；**仍需 `mount()`**（A2） |
| D9 | 容器生命周期管理是新模块 | **可行，但会撞闸门** | `ModuleBoundaryTest.java:53` 断言**恰好 12 个模块**（`hasSize(12)`，名单在 `:55-68`） ⇒ 加模块必须同步改 `hasSize` + 名单 |
| D10 | 只引 `docker-cli` + `common` | **可行** | 主 jar 44 个类是编码 agent 工具箱，与本项目无关 |
| D11 | 登记 `THIRD-PARTY-NOTICES.md`；升级前确认版本 | **可行** | 社区项目 `org.springaicommunity`；已实测 0.14.0 与 2.1.0 GA 同日发布 |
| D12 | Docker 地址/证书走环境变量 + 启动连通性检查 | **需调整** | 交付形态下要额外三件事（改 daemon / 挂证书 / 容器到宿主可达），D12 不能只是"两个环境变量"（A1） |
| D13 | 单次超时 120s，上限 300s | **不可行于现状** | 与 60s idle 冲突，工具跑 60s 就被掐（零②/B4） |
| D14 | 开虚拟线程 | **已经是现状** | `application.yml:30-32` 已 `enabled: true` |
| D15 | 产物只认挂载目录文件；stdout/stderr 只进审计摘要 | **可行** | 但要补"只有成功才登记产物"（B3-3）；容器形态下要用**命名卷**（E1②） |
| D16 | 补 `LAUNCH_FAILED` 状态 | **可行且必要** | 库的 `Status` 枚举已有四态，D16 与库对齐 |
| D17 | 两表一个写入口 | **需调整** | `pf_audit_log` 只追加 ⇒ 不能当状态机（零①） |
| D18 | 审计两段式（前同事务 / 后独立事务） | **不可行** | 见零① |
| D19 | digest 算法与长度列 | **可行** | 与 `CryptoPort.digestHex`（SHA-256 小写 hex）一致；域分隔与规范化序列化要写进实现 |
| D20 | `tool_call` + `tool_result`，串行严格交替 | **可行** | 同时订正**4 处**设计册（D4） |
| D21 | 同步三处（`EventKind` javadoc / `sse.ts` / `StreamContractCrossCheckTest`） | **不够，要 4 处** | 还要 `frontend/src/api/stream-types.ts`（`StreamContractCrossCheckTest` 会对读它） |
| D22 | 迁移号 `V129` / `V130` | **可行** | 当前最大 `V128`；`README.md` 的取号规则要求全库唯一 |
| D23 | 公开页 `type` 加在公开会话详情接口，不进 SSE | **可行** | 与"公开面独立链路"的既有口径一致；`public/Share.vue` 要加渲染分支 |
| D24 | 产物可见性只看自身；会话不可见 ⇒ `visible:false` | **可行** | `artifact` 实现 `OwnedResource`（`visibility=PRIVATE`、`grants=[]`），不改 `ScopeFilter`（C2） |
| D25 | 登录面下载本期做；公开面留缝 | **可行** | 参照 `ComplaintController.java:184` 的 `Content-Disposition` 写法 |
| D26 | 管理员只读页三块 | **可行** | 权限点 + 菜单 + `verify_permissions` 期望表（C3） |
| D27 | 探测 30s 一次 + Caffeine 缓存 | **可行** | Caffeine 已在依赖（`pom.xml:184`）；**探测超时要设小**（3s），否则 daemon 挂了要等 30s 才变红 |
| D28 | 轮询 10s | **可行** | 只读页轮询，与现有"SSE 只给对话页"的口径不冲突 |

**汇总**：可行 18 条 · 需调整 5 条（D5/D12/D17/D21 与 D2 的拆分建议）· **不可行 2 条（D13 于现状、D18）** · 已是现状 1 条（D14）。

---

## 七、讨论前需要你拍板的 5 件事

1. **D18 改成"`tool_invocation` 状态机 + `pf_audit_log` 仅终态一行"，接受吗？**（零①）
2. **D13 的 120s 是否豁免于 60s idle？** 若豁免，选"加 `tool_progress` 事件"（推荐）还是"Agent 应用放大 idle"？（零②）
3. **D12 的交付形态**：本期是否接受"运维要额外做三步（改 daemon 开 TLS / 挂证书 / 容器到宿主可达）"？还是先只支持**开发期形态**（后端跑在宿主），把交付期形态留到后面？（A1）
4. **D9 的容器清理：允许"单实例假设"写进配置并拒绝多副本吗？**（E2②）
5. **D2 的拆分**：接受"假工具先通契约、再换真执行器"两步走吗？（E3）

---

## 八、附：本期新增/改动清单（按文件，便于估算）

**迁移（2 个）**
- `V129__tool_invocation.sql`（新表 + 三索引）
- `V130__artifact.sql`（新表 + 索引）
- 另需 `V131__assistant_type_agent.sql`（改 `chk_as_type`）——**D22 只分了两个号，这是第三个**

**后端新增（约 10 个类）**
- `platform/tool/ToolPort.java`、`ToolRegistry.java`、`InvocationRequest.java`、`InvocationResult.java`、`ToolSchema.java`、`AppKind.java`（`platform` 侧纯枚举）
- `toolkit/`（新模块）`DockerToolAdapter`、`ContainerManager`、`ContainerJanitor`、`PythonCalcTool`
- `platform/tool/ToolInvocationPort.java` + 实现（状态机）
- `conversation/application/ToolEventWriter`（调 `StreamAssembler`）

**后端改动**
- `EventKind`（+2 值）、`StreamAssembler`（+2 方法 + 业务帧刷新）、`ChatService`（idle 判据 / 工具执行接线）、`ChatTurnWriter:774`（`AppKind` 分支）、`AppBindingPort`（+`kind`）、`Assistant`/`AssistantType`/`AssistantService:819,825,775,1071`/`AssistantController:638`、`Permissions`/`PermissionCatalog`（+`runtime:view`）、`AuditAction`（+`TOOL_INVOKE`）
- 新端点：`ArtifactController`（GET 列表 + GET 下载）、`RuntimeStatusController`（GET）

**前端**
- `api/assistants.ts`（`AssistantType` + `'AGENT'`）、`api/stream-types.ts`、`lib/sse.ts`、`api/artifacts.ts`、`api/runtime.ts`
- `pages/conversation/components/ToolCard.vue`、`ArtifactCard.vue`；`useChatSession.ts`（`tool_call`/`tool_result` 归并到消息上）
- `pages/assistants/`（类型选择三选一 + Agent 配置区）
- `router/routes.ts` + `verify_permissions.py` 期望表（运行时状态菜单）
- 产物列表页 + 应用列表模式标签

**测试**
- `ToolPortContractTest`、`ToolInvocationStateMachineTest`（含"终态写失败仍发 error"）、`ContainerJanitorTest`（含"状态坏时靠时间兜底"）、`DomainToolBoundaryTest`（新 ArchUnit + 金丝雀）、`StreamToolEventOrderTest`（tool_call 先于 delta、done 恰好一次）、`ArtifactVisibilityTest`（越权 404）、`AuditInsertOnlyCanaryTest`（`update pf_audit_log` 必须抛）
- 集成：`ToolLoopEndToEndTest`（假工具全链路）、`ToolTimeoutInteractionTest`（75s 不掐断）

**文档**
- 4 处设计册订正（D4 的表）+ `06 §3.0.2` 排期 + `ROADMAP §11.7.2/§11.8` 三格台账

---

*本文档不改动任何既有文档；所有结论都可按文中给出的路径与命令复核。*
