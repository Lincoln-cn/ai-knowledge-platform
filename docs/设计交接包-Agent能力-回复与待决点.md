# 设计交接包《AIP 平台 Agent 能力》· 回复与待决点

> 对象：`AIP 平台 Agent 能力 · 开发前设计交接包`（下称"交接包"，未入仓）
> 回复日期：2026-11-30
> 回答方式：按交接包 §六 的 A–F 逐条回答；每条标注证据来源。
> **证据分级**（本文所有结论都带这一级）：
>
> - **【实测】** —— 本文档写作时真跑过命令/读过 jar 字节码得到的结果，可直接复核
> - **【读码】** —— 读过仓内具体文件，给出路径与行号
> - **【外部】** —— 官方文档/仓库元数据，给出来源
> - **【推断】** —— 有理据但未验证，标了"待验"与验证命令
> - **【不确定】** —— 明确写"不确定 + 缺什么信息"
>
> 本文**没有修改任何代码**，也**没有开 Issue**——第一轮先把口径对齐，避免把"设计待定"记成"缺陷"（`#40` 的教训：同一状态四处各写一份）。

---

## 零、先给三条必须在讨论前拍板的结论

这三条不是"技术细节"，而是**会让后面 11 条答案全部作废**的前提。建议讨论从这三条开始。

### 0.1 与 `ROADMAP` 的既有裁定正面冲突 —— 这个 PR 现在没有版本位置

**【读码】** `docs/ROADMAP.md` 对同一件事已有裁定，且是反对的：

| 位置 | 原文要点 |
|---|---|
| `docs/ROADMAP.md:566` | V1.0 = "`workflow` 执行引擎（真实按图执行 + 条件分支运行时判定 + **工具调用**）· `toolkit`" |
| `docs/ROADMAP.md:840` | 工具调用 + 工具级权限 + **调用审计** + 出网白名单（防 SSRF）= **V1.0** |
| `docs/ROADMAP.md:916`·`:1102` | **§11.7.2 A 类裁定**："A 类全部（**工具调用 + 审计** · MCP · 多租户/分库 · V1.1 产物）= **只记账（不留缝）**"，理由 = "MVP 用不到，**也不产生返工**" |
| `docs/ROADMAP.md:1117` | Issue `#294` 曾为"工具调用/MCP"开"留缝"，**违反 A 类裁定，已关闭并改为 `#76` 的一条评论** |
| `docs/ROADMAP.md:81` | "三张清单是 MVP 的唯一定义（范围不加码）"，工具调用与审计被明确排除在 MVP 之外 |

**【读码】** `docs/系统设计方案/06-版本演进与扩展点.md:555` 把同一批能力排在 **1.0.0 = 第 36 周起**。

⇒ **交接包要做的，正是 `ROADMAP` 与 `#294` 明令"只记账、不留缝"的那一项。** 这不是"实现方式"分歧，是"要不要改计划"的问题。

**需要拍板**（架构 / 你）：
- (A) 改计划：把"工具调用 + 审计"从 A 类挪出，给一个版本号与周次（并解释 `#294` 的关闭理由为何失效）
- (B) 不改计划：交接包降级为"V1.0 的设计预研"，本期只产出**设计文档**、不产出代码
- (C) 只做形状（`ToolPort` 接口 + `mode` 字段），不做执行层——但这条**踩 `§四 约束 9`**（见 0.3 与 Q14-2）

我**没有**能力替代这个拍板。后面 §A–§F 的回答默认按 (A) 走（即"假设要做"），但结论会在相关条目上标出"若选 (B) 则整条作废"。

### 0.2 迁移号 `V55` / `V56` 已被占用，预分配失效

**【实测】** `backend/src/main/resources/db/migration/` 下现有 **116** 个迁移，**最大号 `V128`**（`conversation/128__conversation_chat_settings_retrieval_mode.sql`）。且：

- **`V56` 已被 `platform/V56__platform_audit_log.sql` 占用**（建 `pf_audit_log`）
- `V55` 同样在既有号段内

⇒ 交接包 §2.4 的"迁移号预先分配（`V55` artifact、`V56` tool_invocation），不许与其他轨抢"**是基于过期的号段快照写的**。按项目既定规则（`MEMORY` 里那条 Flyway 口径）应改为 **`V129` / `V130`**，且：

- 取号必须取**全部子目录的最大号 +1**（Flyway 跨子目录共享版本号）
- 改号后必须删 `target/classes` 里改名前的旧副本（Maven 只增量复制资源，不删孤儿），再 `process-resources` 并 diff 源与产物

判据（可执行）：

```bash
# 号段唯一性：应输出空
ls backend/src/main/resources/db/migration/*/*.sql | sed 's#.*/V##;s#__.*##' | sort -n | uniq -d
# 目标号未被占用：应输出空
ls backend/src/main/resources/db/migration/*/V129__* backend/src/main/resources/db/migration/*/V130__* 2>/dev/null
```

### 0.3 `mode` 与既有 `type` 语义重叠，且 `WORKFLOW` 是两边同名值

**【读码】**

| 位置 | 现状 |
|---|---|
| `backend/src/main/java/cn/lincoln/aiplatform/assistant/domain/AssistantType.java:15-17` | `enum AssistantType { SIMPLE, WORKFLOW }`，javadoc 明写"**创建时选定，之后不可更改**" |
| `backend/src/main/java/cn/lincoln/aiplatform/assistant/domain/Assistant.java:77` | `type` 字段；`SIMPLE` 必须有 `modelId`，`WORKFLOW` 必须为空 |
| `frontend/src/api/assistants.ts:15` | `export type AssistantType = 'SIMPLE' \| 'WORKFLOW'` |
| `docs/系统设计方案/02-领域模型与数据设计.md:230` | `type` = `SIMPLE`（MVP）/ `WORKFLOW`（V1.0） |
| 迁移 `chk_as_type` | 库里有 check 约束钉死这两个值 |

交接包要的 `mode` = `STANDARD` / `AGENT` / `WORKFLOW`，其中：

- `STANDARD` ≈ 现有 `SIMPLE`
- `WORKFLOW` **同名，语义也应该相同**
- `AGENT` 是唯一的新值

⇒ **新增一个与 `type` 语义重叠的字段，会让"一个应用有两种类型"**：`type=SIMPLE` + `mode=AGENT` 是合法组合还是非法？`chk_as_type` 要不要跟着改？导入导出包里的 `config.type`（`AssistantService.java:819-825`）怎么办？

**建议（需拍板）**：**复用 `type` 枚举加值 `AGENT`**，不新增 `mode`。代价是要改 `chk_as_type` 的 check 约束（一条迁移），收益是不产生第二个"类型"字段、导入导出格式不分裂。

若坚持用 `mode`，则必须回答：**`type` 与 `mode` 冲突时谁赢**（例如 `type=WORKFLOW` + `mode=STANDARD`）。

---

## 一、A. 版本升级

### A1 · 升到 Spring AI 2.1 / Boot 4.2.x，哪些地方最可能受影响

**【外部】** 官方升级指南：[Upgrading to 2.1.0](https://docs.spring.io/spring-ai/reference/2.1-SNAPSHOT/upgrading/spring-ai-2-1.html)、[Spring AI 2.1.0 GA 公告](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now)

先纠一条前提：**文档写"Boot 4.1.1 → 4.2.x"，实际当前 4.2.x 只有 `4.2.0`。** 【实测】阿里云 central 元数据里 4.2 线只有 `4.2.0`（2026-11-19 发布）。所以目标是 **Boot 4.2.0**，不是"4.2.x 某个 LATEST"。另外官方明写 **"Spring AI 2.1 构建在 Boot 4.2 之上，2.0 构建在 4.1 之上，必须与 Boot 4.2 一起升"** ⇒ 两条版本线**不能拆**，这一点交接包判断正确。

下面按交接包点名的三个风险面逐个给结论。

#### (1) `ChatMemory` 弃用 —— 影响面 **0**

**【实测】** 全后端 `grep -rn "ChatMemory"` **零命中**；`MessageChatMemoryAdvisor`、`ChatMemoryRepository`、`InMemoryChatMemoryRepository` 同样零命中。

**【外部】** 官方口径：弃用但"运行时无变化，3.0.0 才移除"。`ChatMemory.CONVERSATION_ID` 迁移到 `MemoryAdvisor.CONVERSATION_ID`（值相同）。

⇒ 本项目的多轮历史是**自研的**（`conversation` 域，`ChatTurnWriter` 落库 + prompt 组装），压根没走 Spring AI 的 chat memory。**这一条在本项目不产生任何改动**。

**但有一条要写进"升级后不要做的事"**：不要因为官方推 session memory 就把自研的历史链路换掉——`13 §十二` 的安全闸门、密级 pre-filter、`ScopeFilter` 都挂在自研链路上。这是"官方有对应物"但"我们的对应物耦合了更深的约束"的一例，不属于 `ARCHITECTURE` 里"官方advisor优先"的适用范围。

#### (2) `MessagePart` 消息结构变更 —— 影响面 **小，但有 3 个会咬人的点**

**【实测】** 全后端 `grep -rn "MessagePart"` 零命中（我们没直接用这个类型）。
**【外部】** 官方说"构造器与既有 builder 方法继续可用，**不需要改代码**"。真正会咬人的是下面三处语义变化：

| 风险点 | 官方原文 | 本项目受影响处 | 结论 |
|---|---|---|---|
| **相等性变了** | `AssistantMessage`/`UserMessage` 的 `equals()/hashCode()` 现在比较 parts，**media 参与相等性**（`Media` 获得值相等，name 除外） | 【实测】`backend/src/test` 下**没有**对 `AssistantMessage`/`UserMessage` 的相等断言 | 今天不红；**但以后写"消息相等"断言会踩**，建议在测试规范里记一句 |
| **`getText()` 的 null/空语义** | 有 parts 但无 text part ⇒ `getText()` 返回**空串**；完全没有 part 才是 `null` | 需扫一遍对 `getText() == null` 的判断 | **待验**，见下方命令 |
| **流式聚合** | `MessageAggregator` **不再**把 partial `ToolCallPart` 的参数拼进 call；自定义 `ChatModel` 若只 stream partial，聚合结果会**丢掉这个 tool call** | `NativeSpringAiChatModel` 是自研的 ChatModel 包装（【读码】`modelcatalog` 侧），将来要支持工具调用时必须自己发**完整** `ToolCallPart` | **今天不影响**（还没做工具调用）；**做工具调用时是必踩的坑**，要提前写进设计 |

验证命令（可执行）：

```bash
# getText() == null 的判断点：应输出空（若命中，逐处确认语义）
grep -rn "getText() == null\|getText() != null" backend/src/main/java --include=*.java
```

#### (3) `ChatClient.entity()` 异常语义变更 —— 影响面 **命中，且是本项目最需要改的一处**

**【外部】** 两处变更，都在 `entity()` 上：

1. **FILTERED 响应抛 `ContentFilteredException`**：当被 `entity()` 转换的那个 generation 的 finish reason 类别是 `FILTERED`（如 `content_filter` / `refusal` / `guardrail_intervened` / `SAFETY`），且文本为空或无法转换时，`entity()` **抛 `ContentFilteredException`**（以前是抛转换器的解析错误，或无文本时返回 `null`）。`responseEntity()` 则返回 entity 为 `null` 的响应。
2. **`SafeGuardAdvisor` 的拒绝被标记**：它的失败响应现在带 `GuardrailRefusal.FINISH_REASON`（`guardrailRefusal`），于是 `entity()` 抛 `GuardrailRefusalException`（**是 `ContentFilteredException` 的子类**）。以前是把失败响应交给转换器（JSON 转换器会失败 ⇒ 抛解析错误；纯文本转换器则会返回转换结果）。

**【读码】** 本项目的命中点：

- `backend/src/main/java/cn/lincoln/aiplatform/modelcatalog/infrastructure/SpringAiChatAdapter.java:192` —— 用 `.entity(type)` 做结构化输出
- 同文件 `:226` —— `ChatClient.builder(model).defaultAdvisors(...).build()`
- 【实测】advisor 链里**只有自研的** `SafeGuardChatAdvisor`（`backend/src/main/java/cn/lincoln/aiplatform/modelcatalog/infrastructure/SafeGuardChatAdvisor.java:46`），**没有**官方 `SafeGuardAdvisor`，也**没有** `StructuredOutputValidationAdvisor`

⇒ 结论分两半：

- **`GuardrailRefusalException` 这一半不会触发**（我们不是官方 `SafeGuardAdvisor` 产生的拒绝，不会带 `guardrailRefusal` finish reason）。这一半可以不管。
- **`ContentFilteredException` 这一半会触发**：只要上游网关返回的 `finish_reason` 报成 `content_filter`（OpenAI 兼容网关常见），且该轮正好在走 `.entity()`，就会得到一个**新异常类型**。**以前我们捕获的是"解析失败"路径，现在变成 `ContentFilteredException`** ⇒ 若 `SpringAiChatAdapter` 的 catch 只处理旧的异常类型，这条会被当成"未知错误"上报，而**面向用户的文案会变成技术性错误**（违反项目"失败路径要有可读错误"的口径）。

**必改**：`SpringAiChatAdapter.java:192` 附近的异常映射，把 `ContentFilteredException` 单独归为**可读的业务错误**（"内容被模型供应商的安全策略拦截"），并带 `hint`（换供应商 / 改问法 / 该轮不计入配额）。判据见下。

**可执行断言**（按项目"金丝雀优先"口径，先写"破坏它必须红"的测试）：

```bash
# 1) 编译能红：升版本后若实体转换路径有编译错误，这里先炸
mvn -q -pl backend -DskipTests compile
# 2) 行为能红：构造一个 finish_reason=content_filter 的桩上游 → 走 .entity()
#    断言：抛出的异常被映射成 BusinessException(可读文案)，而不是 500/未知异常
mvn -q -pl backend -Dtest=SpringAiChatAdapterTest    # 类名按实际调整
```

轮换建议（可讨论）：**先升 `2.0.3` 再升 `2.1.0`？** 【实测】阿里云上 Spring AI 有 `2.0.2` / `2.0.3` 两个补丁版。若目标只是"吃掉 2.0 线的 bugfix"，`2.0.3` 是零风险的一步；但**交接包要 agent-utils 0.14，而它编译在 2.1.0 上** ⇒ 只要引 agent-utils，就必须直接到 2.1.0，**分成两步没有意义**。除非分期：PR1 只升 `2.1.0 + Boot 4.2.0`（不吃 agent-utils），PR2 才引 agent-utils。**建议就按这个分两批**（见 A2 结论）。

#### 另外两条顺带发现（不在问题清单里，但升级会碰到）

- **【外部】** `OpenAiChatModel` 有两个 metadata key 进入弃用期：`reasoningContent`（改用 `AssistantMessage.getReasoning()`）、`openai.tool_calls.additional_properties`（改用 `ToolCallPart` 的 payload）。若我们的网关链路里有读这两个 key 的地方，会得到 `null` 而不是异常——**典型的静默失效**，要扫。
- **【外部】** `ChatGenerationMetadata.getFinishReason()` 不再把"API 未定义的 finish reason"吞成 `null`（以前报 `eos` 之类会变 `null`）。新增 `getFinishReasonCategory()`（`COMPLETED / TRUNCATED / TOOL_CALL / FILTERED / OTHER / UNSPECIFIED`）。**这个枚举值得直接用**：后面 A6 / Q4 的"为什么这轮没有答案"可以直接落在它上面，比自研一套判据省事。

### A2 · agent-utils 的 BOM 与项目 `spring-ai-bom` 会不会产生两个版本来源

**【实测】** 我把三个构件都拉下来看了：

| 坐标 | 结论 |
|---|---|
| `org.springaicommunity:spring-ai-agent-utils:0.14.0` | 存在，最新版（2026-11-20 发布，**与 Spring AI 2.1.0 GA 同日**） |
| `org.springaicommunity:spring-ai-agent-utils-bom:0.14.0` | **存在**——所以"两个 BOM"的担心方向是对的 |
| `org.springaicommunity:spring-ai-agent-utils-docker-cli:0.14.0` | **存在**（`0.12.0` 才有，只有 3 个版本） |
| `org.springaicommunity:spring-ai-agent-utils-common:0.14.0` | 存在 |

**关键实测结果**：`spring-ai-agent-utils-bom-0.14.0.pom` 的 `<dependencyManagement>` 里**只管理自家 artifact**（`spring-ai-agent-utils-*`），**不 import `spring-ai-bom`、不声明任何 `org.springframework.ai` 的版本**。

而 `spring-ai-agent-utils-common-0.14.0.pom` 对 Spring AI 的依赖是：

```xml
<dependency>
  <groupId>org.springframework.ai</groupId>
  <artifactId>spring-ai-client-chat</artifactId>
  <version>2.1.0</version>
  <scope>provided</scope>   <!-- ★ 关键 -->
</dependency>
```

⇒ **结论：不会产生"两个 Spring AI 版本来源"。** `provided` 意味着这个版本号**不进依赖树**，运行期用的是项目自己的 `spring-ai-bom` 管的那个版本。

**但真正的风险换了个位置**：`provided` 的语义是"编译期按 2.1.0 编，运行期不保证"。⇒ 若项目还在 2.0.1 上就引入 agent-utils，会出现**编译通过、运行时 `NoSuchMethodError`**——这是最坏的一类失败（部署才炸，且栈里看不到根因）。

同理，`docker-cli` 的 pom 里 `spring-web` 也是 `provided`（框架侧 7.1.0，对应 Boot 4.2 的 Spring Framework 7.1）；项目停在 Boot 4.1.1（Framework 7.0.x）时，又是一处"编译过、运行炸"。

⇒ **强制顺序**：`Spring AI 2.1.0 + Boot 4.2.0` 必须先合入并全绿，**才能**引 agent-utils。这也正好是交接包"升级是独立的第一个 PR"判断的正确依据——建议在交接包里把**理由**从"不与 Agent 功能混在一起"补成"**agent-utils 是 `provided` 依赖，跨版本引会变成运行期错误**"。

**验证命令 / 断言（可执行，且"能红"）**：

```bash
# ① 依赖树里 org.springframework.ai 的版本应唯一（应只有 2.1.0，没有 2.0.1）
mvn -q -pl backend dependency:tree -Dincludes=org.springframework.ai
# ② agent-utils 的三件套版本应唯一（应只有 0.14.0）
mvn -q -pl backend dependency:tree -Dincludes=org.springaicommunity
# ③ 应为 0：残留的 2.0.x 传递依赖
mvn -q -pl backend dependency:tree -Dincludes=org.springframework.ai | grep -c ":2\.0\.[0-9]"
```

更结实的是把它做成**能红的闸门**（`maven-enforcer-plugin` 的 `bannedDependencies`）：

```xml
<rule><!-- 禁止任何 2.0.x 的 Spring AI 构件进树 -->
  <bannedDependencies>
    <excludes><exclude>org.springframework.ai:*:2.0.*</exclude></excludes>
  </bannedDependencies>
</rule>
```

理由：`dependency:tree` 的输出**没有人会每次看**，而 enforcer 会在构建时红——符合 `MEMORY` 里"修闸门必须带一条'它能红'的反证"的口径。

#### 建议：**只引两个构件，不引主 jar**（这条我觉得比交接包原方案好）

**【实测】** 列出 `spring-ai-agent-utils-0.14.0` 主 jar 的 44 个类，里面是：

```
FileSystemTools / ShellTools / GrepTool / GlobTool / ListDirectoryTool
SmartWebFetchTool / BraveWebSearchTool / SkillsTool / TodoWriteTool
TaskTool / AskUserQuestionTool / ClaudeSubagentExecutor / AutoDreamAdvisor ...
LocalExecBackend（★ 本地进程执行）
```

⇒ 这是**一整套给"编码 agent"用的工具箱**（Claude Code 风格），业务工具**一个都没有**。而 `docker-cli` 的 pom **只依赖 `common`**，不依赖主 jar。

**所以**：若只是为了 `DockerCliExecBackend`，就**只引 `spring-ai-agent-utils-docker-cli` + `spring-ai-agent-utils-common`**，不引主 jar。收益三条：

1. 不把 `ShellTools`（"模型可以执行任意 shell"）、`FileSystemTools`、`BraveWebSearchTool`（**出网**）带进依赖树——这些一旦在 classpath 上，就多一层"哪天有人顺手注册了它"的风险
2. 不把 `LocalExecBackend` 带进来（本项目**绝不能**在 Java 进程内执行不可信代码，`§四 约束 6`；连"有这个选项"都不该存在）
3. 依赖面小：主 jar 会拖 `flexmark-html2md-converter 0.64.8`（【实测】在 `common` 的 pom 里没有，属主 jar 或工具模块侧）

**仍需登记**：`THIRD-PARTY-NOTICES.md` 要加 `org.springaicommunity` 两项（Apache-2.0），并记录"社区项目、非 Spring 官方发布"这个事实。

---

## 二、B. 后端形状

### A3 · `invoke` 同步 vs `CompletableFuture`

**【实测】** 这是本回复里证据最硬的一条：我把 `spring-ai-agent-utils-common-0.14.0.jar` 解出来 `javap` 了：

```java
public interface ExecBackend {
  ExecResult run(ExecSpec spec);      // ★ 同步阻塞
  ExecHandle start(ExecSpec spec);    // ★ 异步句柄
}
public interface ExecHandle {
  String id(); boolean isAlive(); String newOutput(String marker);
  int exitCode(); void kill();        // ★ 真正的"停止"入口
}
public final class ExecResult extends Record {
  Status status(); int exitCode(); String stdout(); String stderr();
  static ExecResult completed(int, String, String);
  static ExecResult timedOut(String, String);
  static ExecResult launchFailed(String);
  static ExecResult interrupted(String, String);
}
public enum Status { COMPLETED, TIMED_OUT, LAUNCH_FAILED, INTERRUPTED }
```

⇒ **上游库本来就同时给了同步 `run` 与带 `kill()` 的异步 `start`。** 所以答案是：

**保持 `ToolPort.invoke` 同步，让适配器内部做"异步 + 有界等待"（`start()` → 有界 `await` → 超时 `kill()`）。不改 `ToolPort` 签名。**

三条理由，按重要性排：

1. **`CompletableFuture.cancel()` 杀不掉容器里的进程。** 能杀进程的只有 `ExecHandle.kill()`（实测其内部走 `killInContainer` → `signalPid`，发 `TERM` 再 `KILL`）。若 `ToolPort` 暴露为 `CompletableFuture`，接入层会自然地把"停止"写成 `future.cancel(true)`——**看起来停了，容器里那个进程还在跑，产物还在长**。这是典型的"读数一样、行为不同"的坑（本项目 `MEMORY` 里有同族判据：`"修闸门"与"把闸门改成绿的"读数完全一样`）。同步签名逼着适配器**显式**持有 `ExecHandle`，`cancel(id)` 才能落到 `kill()`。
2. **`ChatStreamWriter` 是单线程顺序写、每帧 flush 的。** 【读码】`conversation/application/ChatStreamWriter.java` —— 它逐帧 `out.write(frame); out.flush();`，并靠"事件顺序"表达语义（`REFS` 必须先于第一个 `DELTA`）。若 `invoke` 返回 `CompletableFuture`，回调线程要往同一个 `Writer` 写 ⇒ 必须加锁/串行化 ⇒ 把"顺序由单线程保证"变成"顺序由锁保证"。
3. **`ExecResult.Status` 与交接包的四态几乎一一对应**，同步返回值能直接映射，不需要额外的状态机：

| `ExecResult.Status` | 交接包 `InvocationResult.status` | 备注 |
|---|---|---|
| `COMPLETED` | `SUCCEEDED` | 注意 exitCode≠0 时算 `FAILED`，不是 `SUCCEEDED` |
| `TIMED_OUT` | `TIMEOUT` | 与交接包"超时必须返回 `TIMEOUT` 状态、不抛异常"完全一致 |
| `INTERRUPTED` | `CANCELLED` | 由 `kill()` 触发 |
| `LAUNCH_FAILED` | **交接包没有这一态** | ⚠️ 见下 |

⚠️ **交接包的状态枚举少一个 `LAUNCH_FAILED`**：容器起不来、`docker` 命令不在 PATH、镜像不存在——这些既不是"工具执行失败"也不是"超时"，适配器甚至还没进到"执行"阶段。若硬塞进 `FAILED`，运维排查时会分不清"模型的工具逻辑错了"还是"沙箱环境坏了"。**建议 `InvocationResult.status` 补 `LAUNCH_FAILED`**（或叫 `UNAVAILABLE`），且 `errorCode` 与之正交。

**同步签名的代价（要拍板）**：同步阻塞**占用一个请求线程**。`POST /api/v1/conversations/chat` 返回 `StreamingResponseBody`，【读码】`ChatController` 刻意不用 `SseEmitter` ⇒ 它跑在 servlet 线程池上。工具执行 30s 就占 30s 线程。⇒ 必须定：**Tomcat 线程池大小 / 是否开虚拟线程**（Boot 4.2 + Java 25 支持 `spring.threads.virtual.enabled=true`）。这条交接包没写（Q14-6）。

**另一条（可执行判据）**：单次工具执行的超时上限。**【实测】** `ExecSpec.DEFAULT_TIMEOUT_MILLIS = 120_000`、`MAX_TIMEOUT_MILLIS = 600_000`（即默认 2 分钟、硬上限 10 分钟）。交接包 §3.1 只写了"单轮最大工具调用次数（有平台上限）"，**没写单次超时** ⇒ 必须补，且不能超过 600s（库会截断/拒绝）。

### A4 · `ToolRegistry.resolve` 越权抛 `NotFound`，在 SSE 里怎么映射

**先纠一个层次问题：这条不该只有一种映射，因为越权有两条完全不同的出现路径。**

| 路径 | 触发方式 | 正确处置 | 理由 |
|---|---|---|---|
| ① 模型自选工具 | 模型输出 `tool_call`，里面是某个 `toolId` | **`visibleTools` 里本来就不该有它** ⇒ 模型不会选它 | 可见性必须在**喂给模型的工具清单**上就过滤掉，不是在解析时才拦 |
| ② 解析期兜底 | 模型凭空编了个 `toolId`（幻觉）、或可见性计算与解析不一致 | **`error` 事件 + `tool_invocation` 记 `FAILED`/`TOOL_NOT_FOUND`** | 这说明**服务端内部不一致**，不是"用户越权"；把它当成一次正常的 `tool_result FAILED` 会被读成"工具暂时不可用"，从而掩盖一个真 bug |

⇒ **我的答案：主路径是"看不见就不存在"（不产生事件），兜底路径是 `error`，不是 `tool_result.FAILED`。**

理由（按项目口径）：

- 【读码】`ScopeFilter` 的语义已经是 fail-closed（未认证 ⇒ false；空 `orgIds` ⇒ 收紧），`resolve` 抛 `NotFound` 是同一口径的延续
- **`tool_result.FAILED` 是"这次调用失败了"，它会被模型读到并可能让模型继续换个工具试**。若真是越权，让模型"换个工具试试"是**帮它绕过可见性**。这与"看不见 ⇒ 404"的初衷相反
- 但**不能因为越权就整条流失败**——如果模型同时调了 3 个工具，第 2 个越权，不该让第 1 个的产物白跑。⇒ 这也是为什么我倾向"② 是内不一致、该报 error"：内不一致本来就该整条失败并要求修代码

**唯一例外**：若将来支持"用户手动指定/固定工具"（`tool_choice` 强制），那时"用户指定了一个自己看不见的工具"是**用户输入错误**，应走 `tool_result.FAILED` + 可读文案（"该工具不可用"），并且**不暴露"它存在但你没权限"**（否则成了存在性探测）。

**可执行断言（金丝雀，破坏它必须红）**：

```
给定：桩模型输出 tool_call(toolId="secret-tool")，而 CallerContext 下 visibleTools 不含它
断言：① 流上出现 error（reason 含"工具不可用"、不出现 secret-tool 的名字/是否存在的信息）
      ② 紧接着仍有 done（terminalTaken 恰好一次）
      ③ tool_invocation 里有一条 status=FAILED, errorCode=TOOL_NOT_FOUND, callerSubjectId=当前用户
      ④ 流上【不出现】tool_result
```

### A5 · `argsDigest` / `resultDigest` 用什么算法；要不要含长度

**算法：SHA-256，小写十六进制，带算法前缀。** 项目已有现成的收口点，不要另起一套：

**【读码】** `backend/src/main/java/cn/lincoln/aiplatform/platform/domain/CryptoPort.java` —— `String digestHex(String plain)`，注释写明"摘要（小写十六进制），用途是「不可逆、只用来比对」"。实现见 `platform/infrastructure/AesGcmCryptoPort.java:41,83-84`（`SHA-256` + `HexFormat`）。

⇒ `argsDigest = CryptoPort.digestHex(...)`，形状建议 `sha256:<64hex>`（带算法前缀，将来换算法/加盐时不留歧义）。

**"要不要包含长度" —— 要，但不要拼进 digest，而是单独存列。** 理由：

1. **长度防的不是哈希碰撞**（SHA-256 的抗碰撞性足够），防的是**排查时的歧义**："这两条记录是不是同一个大 payload？" 需要长度；"这两条是不是同一次调用？" 只需要 digest。两个问题，两个字段。
2. **把长度拼进 digest 会引入假差异**：同一份参数用不同 JSON 缩进/键序序列化，UTF-8 字节数不同 ⇒ digest 不同 ⇒ 审计里"同一个调用"被读成两次。**这比碰撞危险得多，而且是必然发生的**。
3. 项目已有**同族先例**可引用：`backend/src/main/java/cn/lincoln/aiplatform/platform/guard/GuardText.java:63-72` 的做法是"拿不到 SHA-256 就退回长度信息，**不静默成功一个空串**"；`platform/guard/GuardHit.java:16` 用"SHA-256 前 8 位"。⇒ 本项目对 digest 的立场是"**长度是兜底维度，不是摘要的一部分**"。

**建议的表列**（在交接包 §2.4 的字段上补三列）：

```
argsDigest     varchar(71)  -- "sha256:" + 64 hex
argsBytes      int          -- 规范化后的 UTF-8 字节数（长度维度，独立存）
resultDigest   varchar(71)
resultBytes    int
```

**★ 交接包漏掉的一个必要设计：域分隔（domain separation）。**

若 `argsDigest = sha256(参数 JSON)`，那么"工具 A 的参数"与"工具 B 的同一份参数"会得到**同一个 digest**，审计里无法区分。必须：

```
argsDigest = sha256( "tool-args\0" + toolId + "\0" + canonicalJson(args) )
```

**且 JSON 必须规范化**（键排序、无多余空白），否则同一参数两次序列化得到不同 digest。这两条交接包都没写，但它们是 digest 能不能用的**充分条件**。

**可执行断言**：

```
① 键序无关：digest(toolA, {"b":1,"a":2}) == digest(toolA, {"a":2,"b":1})
② 工具无关性：digest(toolA, x) != digest(toolB, x)
③ 长度独立性：同 digest（同规范序列化）时 argsBytes 一致；不同缩进序列化后 digest 不同而"内容等价"——
   ⇒ 这条断言实际在钉"我们用的是规范序列化"，不是原文序列化
④ 不可逆性：库里不得出现任何原文片段（用一条"全表 like '%关键字%' 应为 0"的测试兜）
```

⚠️ **`resultDigest` 有个额外难点**：结果是"工具产出"，可能巨大（一个 CSV 几十 MB）。⇒ 要么对**落盘文件求 digest**（推荐，且与"产物从宿主机侧取走"一致），要么对**结果 JSON 的前 N KB** 求 digest 并**在列名上写明是截断**（`resultDigestPrefix`）——后者容易骗人。**建议只对文件求 digest，且 resultDigest 就是产物的 digest**，不另造一套。

### A6 · 审计"必须在工具调用返回之前完成"，事务上怎么做；写库失败要不要回滚

**先说结论：交接包这句话在当前形态下是做不到的，且"回滚"在这里是假的安全感。**

**【读码】** 项目已经有审计基建，口径很硬：

| 位置 | 内容 |
|---|---|
| `backend/src/main/java/cn/lincoln/aiplatform/platform/domain/AuditLogPort.java` | 契约明写"写入与业务**同事务**"、"**不做 `REQUIRES_NEW`**"、"不许吞异常"、"端口**不提供**尽力而为重载" |
| `platform/domain/AuditWriteFailedException` | 专类异常，映射 **500**，提示"已回滚、别重试" |
| 迁移 `platform/V56__platform_audit_log.sql` | 建 `pf_audit_log`，trigger 保证**只追加** |

**问题在于"回滚"的边界**：工具执行是**外部副作用**——代码已经在 Docker 容器里跑过、文件已经写进挂载目录、外网请求可能已经发出去。数据库事务回滚**撤销不了这些**。所以：

- "审计写失败 ⇒ 回滚工具调用"**在语义上不成立**
- 但"审计写失败 ⇒ 静默继续"**违反项目口径**（不许吞异常）

**我的方案：两段式，且只有第一段在事务内。**

| 阶段 | 写什么 | 事务 | 失败处置 |
|---|---|---|---|
| **① 调用前** | `tool_invocation` 插一行 `status=STARTED`（含 `toolId/callerSubjectId/conversationId/argsDigest/argsBytes/startedAt`） | **同事务，可回滚** | 写失败 ⇒ **拒绝调用**（fail-closed，符合"失败路径先于成功路径"）。此时**什么都没发生**，回滚是真的 |
| **② 调用后** | 同一行 update 为终态（`status/resultDigest/resultBytes/errorCode/durationMs`） | **独立事务，不可回滚工具副作用** | 写失败 ⇒ **必须让上层可见**：SSE 发 `error`，HTTP 返 500，并**保留产物不删**（产物可能已是唯一证据）。同时落一条运维告警（`#73` 的指标口径） |

⇒ **回答"是否需要回滚"：第一段需要（且能真回滚），第二段不需要（回滚不了，只能显式失败 + 留证据）。** 交接包把这两段合成一句"审计必须在返回之前完成"，会导致实现时**把不可回滚的东西塞进可回滚的事务**，然后在压力下写成"尽力而为"——而那正是 `AuditLogPort` 明令禁止的。

**另外三个必须定的点（交接包没写）**：

1. **`tool_invocation` 与 `pf_audit_log` 是什么关系？** 【读码】`platform/domain/AuditAction.java:78` 已有 `WORKFLOW_PUBLISH("workflow.publish")` 这类值，`pf_audit_log` 的 `resource_type/resource_id` 是字符串，**完全可以容纳工具调用**。
   ⇒ 若两套都写，就是"同一状态两处写"（`#40` 的教训）；若只写新表，则 `AuditLogController` 的审计查询页**看不到工具调用**，运维要在两个地方查。
   **建议**：`tool_invocation` 存**业务摘要**（给产品/用户看"这次问了什么、跑了什么"），`pf_audit_log` 加一个 `AuditAction.TOOL_INVOKE` 存**合规留痕**（给审计/等保看），并在口径里写清"两表的写入点都在同一个方法里，先后顺序固定"——**两套读数，一个写入口**。
2. **`STARTED` 行的孤儿问题**：进程崩溃/重启后，`status=STARTED` 的行永远不更新。⇒ 需要一条"启动后把超龄 `STARTED` 标成 `UNKNOWN/INTERRUPTED`"的收尾（本项目已有 `AuditRetentionSweeper` 这种 sweeper 形态可参照）。
3. **`argsDigest` 在 ① 就要算**（因为 `STARTED` 行要存），而参数校验（schema 校验）也在 ① 之前 ⇒ 顺序必须是：可见性检查 → 参数校验 → **算 digest** → 写 `STARTED` → 执行。这个顺序要写进 javadoc，否则实现时随手一放就变成"执行完再算 digest"。

---

## 三、C. SSE 与停止

### A7 · 多个工具连续调用时，`tool_result` 是否允许乱序

**答案：本期不允许乱序，明确写进契约，且适配器串行化。**

三条理由：

1. **现有写出层是单线程顺序写。**【读码】`ChatStreamWriter.write()` 每帧立刻 `flush`，事件之间没有并发保护 ⇒ 并发执行 + 回调写流 = 需要锁；而 `REFS` 必须先于第一个 `DELTA` 这类顺序约束已经有闸门在守（`StreamContractCrossCheckTest`），加锁后这些顺序保证会从"结构上成立"降级为"只要锁写对了就成立"。
2. **交接包自己就是这么设计的**：§2.5 写"停止信号同时传给模型和**当前**工具调用"（单数）、§五 写"**Agent 循环控制（多工具、多轮规划）本期不做**"。多工具并行属于"循环控制"的一部分 ⇒ 本期做并行，等于悄悄把不做的东西做了。
3. **乱序配对要前端加缓冲区 + 三态渲染**（"来了 result 没有 call" / "call 等 result" / "孤儿"），全部是**纯增量风险**，与"失败路径先于成功路径"相冲。

**但要把"未来放开"的缝留对**：`tool_call` / `tool_result` 已经以 `invocationId` 为配对键 ⇒ **将来放开并行不需要改协议**，只改适配器调度与前端渲染顺序。这正是"接口形状留对、实现不留空壳"（`§四 约束 9`）的正确用法。

**必须补的一条契约条文**：交接包说"按 `invocationId` 配对，孤儿事件不允许"——但没写**"result 必须在其 call 之后"**。建议写成两条：
- `tool_result.invocationId` 必须在**已经出现过的 `tool_call.invocationId`** 集合里（否则该帧是非法的）
- **串行模式**下，`tool_call` 与 `tool_result` 严格交替（N 个调用就是 `call,result,call,result,...`）

**可执行断言**：

```
① 桩模型输出 3 个 tool_call（A/B/C）⇒ 流上顺序必须是 call A, result A, call B, result B, call C, result C
② 构造"result 先于 call"的坏顺序 ⇒ 断言 ChatStreamWriter 或装配层拒绝（红）
③ 构造"只有 call 没有 result"就 done ⇒ 断言红（这条防"工具执行被吞掉"）
```

### A8 · 停止时工具正在执行，`cancel` 的幂等语义如何保证"恰好一次 `done`"

**先把两个保证拆开——它们经常被混成一句，但机制完全不同：**

| 保证 | 靠什么 | 现状 |
|---|---|---|
| **`done` 恰好一次** | `Run#terminalTaken` 的 `compareAndSet(false, true)` | 【读码】已存在：`conversation/application/ChatService.java:2469`（字段）、`:1338`（CAS）；类注释 `:113` 明写"三条线都可能先到，先到的那一条收，其余什么都不做" |
| **重复 `cancel` 不报错、不重复杀进程** | `ExecHandle.kill()` 的幂等性 + 适配器记住"已取消" | 需要新增 |

⇒ **`cancel` 的"幂等"不应该承担"保证 done 恰好一次"的责任**。`cancel` 只负责一件事：**让工具尽快结束**。无论它结束与否，收尾都走同一条 `terminalTaken` CAS。把这两件事绑一起，就会写出"cancel 里也去发 done"的双发 bug。

**`cancel` 具体怎么落地**（有实测依据）：

- 【实测】`DockerCliExecBackend` 的 kill 路径是 `killInContainer` → `signalPid(TERM)` 再 `KILL`，且 `DockerExecHandle.kill()` 是 `ExecHandle` 接口方法 ⇒ **`ToolPort.cancel(id)` 必须映射到 `ExecHandle.kill()`**，不是 `Future.cancel()`
- 【读码】停止信号现状：`ChatStopService` + `ChatStopSignal`（进程内、按助手消息 id、**一次性 consume**），`#143` 补过"置完再读一次、读到就收回"的原子补票；已收尾消息返回 `200 accepted=false`
- ⇒ 工具侧要加的是一条新路径：`ChatStopSignal` 被消费时，**除了通知模型，还要查出"这个会话当前在跑的 invocationId"并 `cancel` 它**

**★ 一个交接包没写但会炸的点：`cancel` 之后产物还能不能拿到？**

交接包说"工具 `CANCELLED`，已产出产物仍可下载"。这要求：

- **产物必须是"挂载目录里的文件"**，不能是 stdout 里的内容。因为 `ExecResult.interrupted(String stdout, String stderr)` 拿到的是**进程被杀时的输出缓冲**，可能截断
- 宿主机侧文件在容器被 `rm` 之后**仍然存在**（bind mount 是独立目录）⇒ 所以"先取产物、再 `close()` 容器"的顺序不能反

⇒ **建议写死一条口径**：*产物只认挂载目录下的文件；stdout/stderr 只进审计摘要，不进产物。* 这条不写，实现时会有人图省事把 stdout 存成产物，然后"停止后产物是半截的"变成一个不可复现的 bug。

**可执行断言（这条就是"停止语义"的金丝雀）**：

```
① 桩工具 sleep 60s 后写产物 → 第 2 秒点停止
   断言：tool_result.status == CANCELLED、紧随 error（或 done.status=STOPPED）、done 恰好一次、
         tool_invocation.durationMs < 10s（说明真的杀了，不是等它跑完）
② 连续点 3 次停止 ⇒ 断言：没有异常、done 仍然只有一次、tool_invocation 只有一行
③ 停止后产物仍可下载 ⇒ 断言：HTTP 200 + 内容完整（对比 sha256）
④ 停止一个已经收尾的消息 ⇒ 200 accepted=false，不产生第二个 done（已有行为，别退化）
```

---

## 四、D. 前端

### A9 · 三格渲染"按应用模式启用"，前端怎么拿到 `mode`

**答案：走应用详情接口，不进 `meta` 事件。** 但对**公开分享页**要单独处理。

理由三条，第一条最硬：

1. **【读码】`ChatStreamWriter` 的既有纪律是"只在有语义时加字段，既有帧的字节形状因此不变"**（`payloadOf` 里对 `conversationId` / `notice` 的处理都写了这句注释）。`mode` 是**应用属性，不是"这一轮对话"的属性** ⇒ 放进 `meta` 违反这条纪律的**精神**（虽然技术上不会红，因为 `StreamContractCrossCheckTest` 只对读它认识的字段）。
2. **时序问题**：`meta` 是流的**第一个**事件，但它仍然要等"连接建立 + 首字节"。而"三格渲不渲染"是**页面进入时**就要定的布局问题。若 mode 从流里来，会有"先按默认渲染、meta 到了再切"的闪烁；且**流建立失败时 mode 拿不到** ⇒ 那恰好是"失败态也要能显示工具卡片"的时候。
3. **标准模式要"防御性丢弃"三格**（交接包 §3.2 明写）：判断依据若来自流，就等于"用流里的自称来校验流里的内容"——这不算防御，只是自洽。

**建议的落地**：

- 已登录面：`assistants` 详情接口（`frontend/src/api/assistants.ts` 的 `Assistant`）加 `mode`（或按 0.3 的建议复用 `type` 加 `AGENT`）
- **公开分享面：`frontend/src/pages/conversation/public/Share.vue` 走的是公开接口，用户没有应用详情权限** ⇒ 需要一次"公开面能拿到的应用元信息"。**建议加在已有的公开会话详情接口的响应里**（而不是新开端点），且**同样不进 SSE**
- 枚举定义放 `frontend/src/api/assistants.ts`（与 `AssistantType` 同处），**不要放 `stream-types.ts`**（那是 wire 协议，mode 不是 wire 上的东西）

**★ 一个交接包没提的风险：`AssistantMode` 枚举放前端契约里，会不会与后端 `type` 漂移？**
⇒ 会，且 `ContractDriftTest` **管不到**（它只比 method+path，不比枚举值）。现有的对读闸门 `MessageContractCrossCheckTest` 是逐字对读 `conversations.ts` 的枚举的——**建议照它的形状，为 `AssistantType`/`mode` 加一条同类对读**，否则"前端以为有三个值、后端只有两个"这类漂移没有任何地方会红。

### A10 · 产物跳转到对话页时，会话已删除或不可见怎么处理

**【读码】** 会话是**软删**（`deletedAt`）：`conversation/infrastructure/JpaConversationRepository.java:28-41`，且 `deleted_at is null` 是所有查询的前提。

**答案：由"产物列表接口"决定链接是否存在，不靠前端探测。**

具体：

- 列表接口返回每行时，顺带算一次"来源会话对当前用户是否可见"（`ScopeFilter.canSee` 已经在做这件事，【读码】`platform` 侧）
- 不可见 / 已删 ⇒ 该行的 `sourceConversation` 字段返回 **`null`**，或返回 `{ id, visible: false }`
- 前端：`visible == false` ⇒ 渲染成**纯文本**（"来源会话已不可用"），**不渲染链接**
- **绝对不要**的做法：前端渲染一个可点链接，点进去再由对话接口 404。理由：那等于允许用户**用 404/200 的差异探测"某个会话 id 是否存在"**，而"看不见 ⇒ 404"的本意是"连存在性都不能泄露"

**★ 但有一个必须拍的决策（交接包没写）**：**产物可见性 与 来源会话可见性，是不是同一个条件？**

- 情形：A 和 B 都能看同一个知识库，A 在会话里生成了一个产物，产物归属是 A。B 能看到这条产物吗？
- 若"只看产物 owner"⇒ B 看不到，一致
- 若"产物随会话共享"（会话可被共享，`ShareDialog.vue` 存在 ⇒ 会话分享是既有功能！）⇒ B 可能看不到产物但能看到会话，**或者反过来**

**建议**：产物可见性**只由产物自身决定**（owner + 密级 + `ScopeFilter`），来源会话**只影响能不能跳转**。理由：让"能否看内容"与"能否看上下文"解耦，避免"产物随会话删除而消失"这种不可预期的连带（产物是"资源"，交接包 §2.1 自己把它归到"归属资源"层）。**这条要拍板。**

---

## 五、E. 范围与边界

### A11 · `WORKFLOW` 模式"显式拒绝"的具体表现

**【实测】** 现状与交接包的描述**不一样**——现在 `WORKFLOW` 应用**可以创建**，也可以发起对话（只是没有可读的拒绝）：

| 位置 | 现状 |
|---|---|
| `assistant/web/AssistantController.java:638` | 只校验 `type` 取值合法（"应用类型只支持 SIMPLE / WORKFLOW"），**没有拒绝 WORKFLOW** |
| `assistant/domain/Assistant.java:692` | `if (type == WORKFLOW && modelId != null)` ⇒ 只拒绝"WORKFLOW 带了模型"，不拒绝"创建 WORKFLOW" |
| `assistant/application/AssistantService.java:775`·`:1071` | 导入/导出 WORKFLOW 时**降级提示**"画布后端（workflow 模块）未落地"——**这是静默降级，正是交接包要禁的那种** |
| 【读码】`conversation/application/ChatTurnWriter.java:766-800`（`pickModelId`） | ★★ `modelId == null` 时**不报错，改为"挑一个可用的模型"**（先问 `policyResolver.defaultModelId()`，再 `chatModels.pickChatModel()`，都拿不到才 400"当前没有可用的对话模型"） |

⇒ **★ 实际情况比"没有可读错误"更糟**：给一个 `WORKFLOW` 应用发起对话，**不会报错**，而是被 `pickModelId` 拾一个模型，**正常地答出一段看起来完全合理的普通问答**。用户看到的是"这个应用能用"，而它本该由画布流程回答。这是 `silent-failure` 的教科书形态（现象正常、答案合理、错在语义层）。

**⚠️ 而且这里有一条既有设计会与"对话时拒绝 WORKFLOW"冲突，必须显式处理**：

`ChatTurnWriter.pickModelId` 的 javadoc 明写 ——

> ★ 应用的 `modelId` 可以是 `null`（`WORKFLOW` 类型没有应用级模型）—— **那不是"出错"，而是"另挑一个可用的"这条正常降级输入**

这条设计是为**通用问答（没有应用）**设的，但它和"WORKFLOW 应用"**共用同一条路径**。⇒ 两者必须拆开：

| 输入 | 现状 | 应改为 |
|---|---|---|
| `app == null`（通用问答，无应用） | 拾一个可用模型 | **保持不变**（这是既有正确设计） |
| `app != null` 且 `modelId == null`（必是 `WORKFLOW`） | 拾一个可用模型 ⇒ **静默答普通问答** | **400 + 可读文案**："该应用是工作流类型，当前版本尚不能对话（执行引擎规划中）" |

⇒ **交接包的"显式拒绝"实际上是在修一个现存的 silent failure**，不只是新功能。这个理由比"设计一致性"更能说服人，建议写进 PR 描述；而且它能顺带把 `pickModelId` 里"两种 null 混用一个分支"这件事拆干净。

**我的建议：创建时拒绝 + 对话时拒绝，但存量不许"变砖"。**

| 位置 | 行为 |
|---|---|
| 创建（POST） | 400 + 可读文案："工作流应用需要执行引擎，当前版本仅支持标准/Agent 模式，执行引擎规划中" + `hint` |
| 对话（`ChatTurnWriter` / `ChatService`） | 400 + 可读文案："该应用类型尚不可对话（画布执行引擎未落地）" |
| **存量 WORKFLOW 应用** | **列出/查看/编辑/导出照旧**，只能在"发起对话"处被拦 ⇒ 不破坏已有数据 |
| 导入 | 保持现有降级提示（**但要把"导入成功"改成"导入成功但不可执行"**，现在是"降级说明"，前端未必显示） |

**要拍板的两点**：
1. 存量 WORKFLOW 应用是否允许**导出**（导出会带一个空流程定义）——建议允许，但导出包里标注 `runnable: false`
2. 拒绝发生在**创建**还是**保存**（编辑页保存一个 WORKFLOW 应用算不算创建）——建议只在创建拦，编辑不拦（否则存量应用连改名都不行）

### A12 · 容器镜像 Dockerfile 放哪、谁维护、版本如何对齐

**三个问题分开答，其中第三个牵出一个必须实测的安全缺口。**

#### (1) 目录

**【读码】** `deploy/` 现状：`Dockerfile`（**应用镜像**：`eclipse-temurin:25-jre` + 烤进 tesseract-ocr）、`docker-compose.yml`（开发期只起 PG）、`README.md`、`check_env_parity.py`、`check_image_manifest.py`、`verify_image_ocr.py`、`verify_image_pg.py`、`restore-drill-record.md`。

⇒ **建议**：`deploy/tool-sandbox/<toolkit-id>/Dockerfile`，**每个工具集一个目录**。理由：镜像是"**工具集**的函数"，不是"平台版本的函数"——A 工具集和 B 工具集的基础依赖完全不同（Python 数据栈 vs 只读文件），合成一个镜像只会越来越大、且任何一次改动都触发全量重建。

**明确不要**：把沙箱镜像混进现有 `deploy/Dockerfile`（那会让"应用镜像"同时承担两种角色，而两者的**信任等级相反**：应用镜像里有平台密钥，沙箱镜像里绝不许有）。

#### (2) 谁维护

**运维 + 后端共同，但"构建与推送必须走 CI"，本地不许手 push。**

判据（可执行）：镜像必须带 labels 能回答"这个镜像由哪个 commit 构建"：

```bash
docker inspect <image> --format '{{json .Config.Labels}}' | grep -E 'org.opencontainers.image.(revision|version|source)'
```

`deploy/check_image_manifest.py` 已经在管 image manifest 的校验，**扩展它**而不是新写一个。

#### (3) 版本对齐 —— **不要用代码版本号给镜像打 tag**

用 **digest** 钉死（compose/k8s 引用 `image@sha256:...`）。理由：工具镜像与平台版本**生命周期不同**（工具镜像可能一个季度不换），用版本号绑定会造成"平台升 10 次、工具镜像打 10 个 tag 但内容一样"，以及反向的"镜像悄悄换了但平台版本没变"。

#### ★★ (4) 这条最要紧：**"网络默认关闭"当前做不到，而且是硬证据**

**【实测】** 我把 `spring-ai-agent-utils-docker-cli-0.14.0.jar` 里的 `DockerCliExecBackend$Builder` 反编译出来，**方法列表只有这七个**：

```java
Builder dockerCommand(String);
Builder containerId(String);              // 复用已有容器
Builder image(String);                    // 否则自己起容器
Builder mount(Path hostDir, String containerDir);
Builder containerWorkingDirectory(String);
Builder environment(Map<String,String>);
Builder shellCommand(String...);
```

**没有任何 network / networkMode / privileged / user / cgroup 参数。**

⇒ 交接包 `§四 约束 7`「网络默认关闭：容器 `--network none`」**无法通过这个 backend 施加**。若让 backend 自己用 `image(...)` 起容器，容器网络取的是 Docker 的默认值（`default` / `bridge`）——**有网**。

**唯一可行的两种走法**：

- **(A) 平台自己建容器**：`docker run -d --network none --label ...` 之后，把 `containerId` 传给 `DockerCliExecBackend.builder().containerId(...)`（它就此变成 `managedContainer=false`，`close()` 不会删容器 ⇒ **生命周期要平台自己管**，包括清理）
- **(B) 不改网络，靠别的层拦**（出网白名单/eBPF/网络策略）——**项目现在没有这一层**（`#72` 只做了"密级 × 模型供应商"，是模型侧不是容器侧）

⇒ **必须拍板**：(A) 还是 (B)。选 (A) 意味着"容器生命周期由平台管"是一个**新模块**（建/查/删/回收/僵尸清理），工作量不小；选 (B) 意味着"网络默认关闭"这条约束**暂时不成立**，得写进文档并在 `#72` 上挂一条。

**可执行判据（能红，且红得有意义）**：

```bash
# 沙箱容器必须在 none 网络下
docker inspect <container> --format '{{.HostConfig.NetworkMode}}'   # 必须输出 none
# 容器内不许出网（需镜像里有 curl/wget 之一，或用一个固定 IP 的 TCP 探测）
docker exec <container> sh -c 'timeout 5 curl -sS -o /dev/null https://example.com; echo "exit=$?"'  # 必须非 0
```

⇒ 建议固化成一条集成测试 `SandboxNetworkIsolationTest`，**它就是 `§四 约束 7` 的金丝雀**。

### A13 · `maxClassification` 写了但下载端点不实现，会不会在契约漂移闸门里告警

**答案：不会。这条担心基于对闸门的误读。**

**【读码】** `ContractDriftTest`（`backend/src/test/java/cn/lincoln/aiplatform/ContractDriftTest.java`，978 行）的实际比对范围：

- 后端侧：从 `RequestMappingHandlerMapping` 读**真实映射**
- 前端侧：只读 TS 源码里 `request({ method, url })` 的**字面量**
- 归一化：`/users/:id` ↔ `/users/{id}` → `/users/{*}`；查询参数不参与
- **完全不比对响应体 / 字段名 / 枚举值**

⇒ 一个**数据库列**（`maxClassification`）的存在与否，**这个闸门根本看不到**。SSE 载荷由 `backend/src/test/java/cn/lincoln/aiplatform/conversation/domain/stream/StreamContractCrossCheckTest.java` 对读（读 `frontend/src/api/stream-types.ts` + `frontend/src/lib/sse.ts`），但那是**事件字段**，也不是 DB 列；`backend/src/test/java/cn/lincoln/aiplatform/conversation/MessageContractCrossCheckTest.java` 对读的是 `conversations.ts` 里的 `MessageStatus` / `ChatRole` / `ChatMessage`。

**真正会红的是**：前端契约里声明了一条**后端没有的端点** ⇒ 必须进 `KNOWN_MISSING` 台账（每条要有 issue + week，不许留白）。

⇒ **所以：只要前端契约里不写"产物下载"端点，就不会红。**

**★ 但这里暴露了交接包的一个真矛盾，需要拍板**：

- §3.3 产物列表页的操作列写了"**下载**、软删"
- §五 写"本期不做：**公开面**产物下载"

⇒ 两处合起来只能读成"**登录面下载要做**"。**要确认**。若要做，它就是一条**新端点**，要同时登三格（`ROADMAP §11.8` 的纪律）：后端端点 / 契约登记 / 前端消费点 —— **缺一格就是"契约层成对但功能没成对"**，而本项目这样的事发生过（`#79`）。

**另一条相关但容易漏的**：`EventKind.ARTIFACT` 的注释现写着"结构化产物（**当前为 suggestions**）—— 契约里有，**本批不产出**（V1.1）"。交接包要把载荷从"单个产物"改成"产物列表"⇒ 这一条要**改注释 + 改 `StreamContractCrossCheckTest` 的对读样本 + 改 `stream-types.ts`**。这三处不同步，就会出现"后端发列表、前端按单对象解析"——`JSON.parse` 不报错，`undefined` 静默，**正是 `ChatStreamWriter` javadoc 里点名要防的那类静默失效**。

---

## 六、F. 交接包没覆盖、但实现时会卡住的决策点

每条写"卡在哪 + 谁拍板 + 我建议的默认值"。**这是本次回复最重要的部分**——14 条问答题里有 9 条能靠读码回答，但下面这些不拍板就动不了手。

### F-1 · 【最高优先】与 `ROADMAP` A 类裁定的冲突

- **卡在哪**：`ROADMAP.md:916/1102` 明写"工具调用 + 审计 = 只记账（不留缝）"，`#294` 因违反此裁定**已被关闭**；而交接包整篇就是在做这一项。**不解决，这个 PR 没有版本位置，写了也合不进去**
- **谁拍板**：你 / 架构
- **我的建议**：先出"要不要改计划"的结论（见 0.1 的三个选项），**再谈技术方案**

### F-2 · 【逻辑矛盾】本期不做任何工具实现，那 `ToolPort` 的"实现"是什么？

- **卡在哪**：§五 写"任何具体工具的实现（PPT、Word、数据分析等）本期不做"；§2.3 写"Docker 执行适配器是本期唯一实现方向"。⇒ **一个没有任何工具注册的 Docker 适配器 = 没有任何调用者的代码**，直接撞 `§四 约束 9`「不写'为未来预留'的代码路径，接口形状留对，实现不留空壳」
- **谁拍板**：架构
- **我的建议**：本期**至少落一个"最小工具"**用于打通链路（例如"在沙箱里跑一段 Python 算个数/转个 CSV"），它不是为了有用，是为了让"可见性 → 调用 → SSE 两格 → 产物 → 审计 → 停止"这条链**有一个能跑通的对象**。否则这套抽象无法验收——**没有任何测试能证明它是对的**
- 备选：若坚持"不做任何工具"，则本期只交**设计 + 接口定义**（不写实现类），把 Docker 适配器推到下一期。**两者选一，不能既要"不做工具"又要"做适配器"**

### F-3 · 容器由谁建、`docker` CLI 从哪来、后端跑在哪

- **卡在哪**：`DockerCliExecBackend` 是**调 `docker` 命令**（`dockerCommand` 参数），实测只用到 `docker exec` / `docker rm`（自己建容器时还需要 `run`）。⇒ 运行它的进程必须能访问 Docker daemon
- **三种部署形态，成本与安全等级完全不同**：
  - 后端跑宿主机 + 装了 docker ⇒ 简单，但**后端进程等于宿主机 root**（能起任意容器）
  - 后端跑容器 + 挂 `/var/run/docker.sock` ⇒ **容器逃逸级风险**（挂 socket 等于给容器 root）
  - 后端跑容器 + 远程 Docker API / 独立执行节点 ⇒ 最安全，但交接包没设计这一层
- **谁拍板**：运维 + 安全 + 架构
- **我的建议**：**先定部署形态再写代码**。若选前两种，必须在 `13 §十二`（安全闸门）补一节说明"平台获得了宿主机容器控制权"这个新攻击面，并按 `§四 约束 6` 的口径写"为什么这是可接受的"

### F-4 · `InvocationResult.status` 少一个 `LAUNCH_FAILED`

- **卡在哪**：实测库有 `Status.LAUNCH_FAILED`（容器起不来 / 镜像不存在 / docker 不在 PATH），交接包四态里没有对应值
- **谁拍板**：架构
- **我建议**：补 `LAUNCH_FAILED`（或 `UNAVAILABLE`），且与 `errorCode` 正交

### F-5 · 单次工具执行的超时上限

- **卡在哪**：交接包只写了"单轮最大工具调用次数"，没写单次超时；实测库限制 `DEFAULT=120s` / `MAX=600s`
- **谁拍板**：架构
- **我建议**：默认 120s，上限 300s（留出安全余量给 `kill`），且**与"单轮最大调用次数"相乘后要不超 SSE 的 idle timeout**（现有 `properties.idleTimeoutMs()`）——否则会出现"工具还在跑，心跳还在发，但前端已超时"的错位

### F-6 · 同步 `invoke` 占用请求线程

- **卡在哪**：`POST /chat` 是 `StreamingResponseBody`（跑 servlet 线程池），同步阻塞的工具执行会占着线程
- **谁拍板**：架构
- **我建议**：明确 `spring.threads.virtual.enabled` 的取值，并写一条"并发 N 个对话 + 每个跑 M 秒工具 ⇒ 线程池不枯竭"的压测判据

### F-7 · 产物只认挂载目录，还是也认 stdout

- **卡在哪**：决定"被 kill 之后产物还是不是完整的"（见 A8）
- **谁拍板**：架构
- **我建议**：**只认挂载目录里的文件**；stdout/stderr 只进审计摘要（`resultDigest` 对文件求，不对 stdout 求）

### F-8 · `tool_invocation` 与 `pf_audit_log` 的关系

- **卡在哪**：`AuditLogPort` 已有、`AuditLogController` 已有查询页；新增一张 `tool_invocation` 就有两套审计入口（见 A6）
- **谁拍板**：架构
- **我建议**：`tool_invocation` 存业务摘要（用户/产品视角），`pf_audit_log` 加 `TOOL_INVOKE` 存合规留痕（审计视角），**同一个写入口**

### F-9 · `mode` vs `type`

- **卡在哪**：见 0.3。一个应用有两个"类型"字段，且 `WORKFLOW` 同名
- **谁拍板**：架构
- **我建议**：复用 `type` 加 `AGENT` 值

### F-10 · 公开分享页怎么拿到 mode

- **卡在哪**：`pages/conversation/public/Share.vue` 走公开面，用户未必有应用详情权限（见 A9）
- **谁拍板**：架构
- **我建议**：加在**已有的公开会话详情接口**的响应里，不进 SSE

### F-11 · 产物可见性与来源会话可见性是否独立

- **卡在哪**：见 A10。会话有分享功能（`ShareDialog.vue`），两者可能交叉
- **谁拍板**：产品 + 架构
- **我建议**：产物可见性只看产物自身；来源会话只影响能否跳转

### F-12 · 事件命名与设计册口径不一致

- **卡在哪**：`docs/系统设计方案/06-版本演进与扩展点.md:439` 定的是"新增**一种** `tool` 事件（零成本）"；交接包是 `tool_call` + `tool_result` **两种**
- **谁拍板**：架构
- **我建议**：用两种（配对语义更清晰、前端渲染更直接），**但要把 `06:439` 一并订正**，否则设计册与实现两处口径。且必须同步三处：`EventKind` javadoc（"事件名只在这里找"）、`frontend/src/lib/sse.ts` 的 switch、`StreamContractCrossCheckTest`

### F-13 · `agent-utils` 是社区项目（非 Spring 官方）

- **卡在哪**：坐标 `org.springaicommunity`，作者 Christian Tzolov，Apache-2.0，**不在 `spring-ai-bom` 的版本承诺范围内**
- **【实测】** 0.14.0 与 Spring AI 2.1.0 GA **同日发布** ⇒ 跟进很紧，但**这是事实，不是承诺**
- **谁拍板**：架构（供应商评估）
- **我建议**：① 只引 `docker-cli` + `common`（不引主 jar，见 A2）；② 在 `THIRD-PARTY-NOTICES.md` 登记；③ 在口径里写清"**升级 Spring AI 前先确认 agent-utils 有对应版本**"，并把这条做成升级清单的第一项

### F-14 · `WORKFLOW` 存量应用不"变砖"的具体边界

- **卡在哪**：见 A11。导入导出、编辑、改名、删除都算"还能不能用"
- **谁拍板**：产品
- **我建议**：只在"创建"与"发起对话"两处拦；其余照旧

---

## 七、我这边的三条反对意见（如果你要听"不同意"的部分）

前面都是按"如果要做，怎么做对"回答的。但我有三条是**倾向不做/换个做**的，单独列出来，免得被埋在 14 条问答里。

1. **"先做形状、后做实现"这次的性价比是负的。** 本项目已经吃过 `#78` 的教训——"留了数据层却被读成已接入"，最后不得不写一条"断言检索链路现在不消费它"的测试来防。`ToolPort` 若在本期是一个**没有任何实现、没有任何调用者**的接口，它只会变成第二个需要被"断言没人用它"的东西。**要么做通（含一个最小工具），要么只写设计文档。**

2. **`mode` 字段我建议不要加**（见 0.3）。加字段的成本看起来低，但它会让 `type`/`mode`/导入导出/`chk_as_type`/前端契约五处都产生"两个真源"的边缘情况。复用 `type` 加 `AGENT` 只需要一条迁移。

3. **`argsDigest` 的"域分隔 + 规范化序列化"比"用哪个哈希算法"重要一个数量级**（见 A5）。SHA-256 还是 SHA-1 在这个场景几乎没有差别，但"同一参数两次序列化得不同 digest"会**每天都发生**。

---

## 八、建议的讨论议程（下一次）

按"必须先定的先定"排，前 3 条定不了，后面 11 条讨论了也要重来：

| # | 议题 | 需要谁 | 产出 |
|---|---|---|---|
| 1 | 这个 PR 有没有版本位置（F-1：改 `ROADMAP` / 降级为设计预研 / 只做形状） | 你 / 架构 | 一个决定 |
| 2 | 本期到底做不做"一个能跑通的最小工具"（F-2） | 架构 | 做 / 不做 |
| 3 | 部署形态：后端怎么拿到容器能力（F-3） | 运维 / 安全 | 三选一 |
| 4 | `mode` vs `type`（0.3 / F-9） | 架构 | 字段名 + 迁移号 |
| 5 | 迁移号改 `V129`/`V130`（0.2） | 架构 | 确认 |
| 6 | `LAUNCH_FAILED` / 单次超时 / 线程模型（F-4/5/6） | 架构 | 三个数 |
| 7 | `tool_invocation` × `pf_audit_log`（F-8） | 架构 | 一套写入口 |
| 8 | 产物只认文件（F-7） | 架构 | 一句口径 |
| 9 | 产物可见性是否独立于会话（F-11） | 产品 | 一句口径 |
| 10 | 公开分享页的 mode 来源（F-10） | 架构 | 端点位置 |
| 11 | 事件命名两处统一（F-12） | 架构 | `tool_call`/`tool_result` |
| 12 | agent-utils 只引两件套 + 社区项目登记（F-13） | 架构 | pom 片段 |

**关于第 1 条的一个具体建议**：如果这次是"想先看到端到端长什么样"，那更省成本的做法可能是——**先在 `workflow` 执行引擎（V1.0 主线，`#295` 之后）里做，而不是现在插一个 `toolkit`**。因为 `06:98` 自己写了"工具调用与编排**共用同一套底层机制**（多步执行、节点/工具注册、执行记录、调试）"，两者放同一版本是有设计理由的。现在单独做工具调用，等于**先把共用机制的"工具"半边拉出来，编排那半边将来还得再对一次**。

---

## 九、逐条回答索引（便于对照交接包 §六）

| 问题 | 一句话答案 | 详见 |
|---|---|---|
| A1 ChatMemory 弃用影响 | 全库零命中，影响面 **0** | §A1(1) |
| A1 MessagePart 变更影响 | 构造不变；三处语义变化（相等性/getText 空串/流式聚合），今天只有第三处需要"提前知道" | §A1(2) |
| A1 `entity()` 异常语义 | **命中 `SpringAiChatAdapter.java:192`**，要补 `ContentFilteredException` 映射；`GuardrailRefusalException` 不触发（我们不用官方 `SafeGuardAdvisor`） | §A1(3) |
| A2 两个 BOM | **不会**。agent-utils-bom 只管自家；它依赖 spring-ai 是 `provided`。真风险是"provided 跨版本引 ⇒ 运行期炸" | §A2 |
| A3 同步 vs Future | **保持同步**。库同时给 `run()` 与带 `kill()` 的 `start()`；`Future.cancel()` 杀不掉进程 | §A3 |
| A4 NotFound 映射 | 主路径**不产生事件**（可见性先过滤）；兜底走 **`error`**，不是 `tool_result.FAILED` | §A4 |
| A5 digest 算法/长度 | `CryptoPort.digestHex`（SHA-256）；**长度单独存列**；**必须加域分隔 + 规范化序列化** | §A5 |
| A6 审计事务 | **两段**：STARTED 同事务（可回滚、失败则拒绝调用）；终态独立事务（回滚不了副作用、失败必须显式可见） | §A6 |
| A7 乱序 | **不允许，串行**。协议留了 `invocationId` 将来可放开 | §A7 |
| A8 cancel 幂等 | 拆两个保证：done 唯一靠 `terminalTaken` CAS；cancel 只负责杀进程，靠 `ExecHandle.kill()` | §A8 |
| A9 mode 从哪来 | **应用详情接口**，不进 `meta`；公开分享页另给一次 | §A9 |
| A10 会话不可见 | **列表接口返回 `visible:false`**，前端不渲染链接；不做"点进去 404" | §A10 |
| A11 WORKFLOW 拒绝 | **创建时拒 + 对话时拒**，存量不砖；★ 这其实在修一个现存 silent failure（现在会**拾个模型正常作答**），且要拆开 `pickModelId` 里两种 `null` | §A11 |
| A12 镜像 | `deploy/tool-sandbox/<toolkit>/`；digest 钉版本；**`--network none` 当前做不到（builder 无 network 参数）** | §A12 |
| A13 契约漂移告警 | **不会**。`ContractDriftTest` 只比 method+path，不看字段 | §A13 |
| A14 未覆盖的卡点 | 14 条，见六 | §六 |
