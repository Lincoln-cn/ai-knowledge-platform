package cn.lincoln.aiplatform.platform.domain;

/**
 * 审计动作的闭集（`#257`，设计见 {@code 13 §七}）。
 *
 * <p>★ 为什么要一个枚举而不是自由字符串：审计的用途是「事后按动作类型捞记录」， 一旦写成 {@code action = '改了密级'}/{@code
 * 'reclassify'}/{@code 'DOCUMENT_RECLASSIFY'} 三种混着， 按动作检索就永远漏。闭集让 {@code where action = ?} 成为可靠查询。
 *
 * <p>★ 值一旦发布就不要再改：它是**已经写进库里的历史**，改名等于把旧记录变成孤儿。 要加新动作就加新常量。
 */
public enum AuditAction {

  /** 删除文档（软删也算：它让内容从用户视野里消失）。 */
  DOCUMENT_DELETE("document.delete"),

  /** 改文档密级（升或降，`detail` 里带 from/to）。 */
  DOCUMENT_RECLASSIFY("document.reclassify"),

  /** 改文档标签（`detail` 里带 from/to 两份标签数组）。★ 与密级同级的安全变更：标签直接影响谁能检索到它。 */
  DOCUMENT_RELABEL("document.relabel"),

  /** 导出数据（`#257` 判据②：`AssistantService#export` 已在同事务里记录，`13 §7.3`）。 */
  DATA_EXPORT("data.export"),

  /** 授予/收回权限（`RoleService#replacePermissions` 已接线；明细带 from/to 两份权限点清单）。 */
  GRANT_CHANGE("grant.change"),

  /**
   * 按留存期清理审计记录（`#75`）。
   *
   * <p>★ 它是"对审计本身的变更"，所以必须自己留一条审计：一份只删不留痕的清理通道， 会把审计从"可追溯"变成"可选择性追溯"。
   */
  AUDIT_PURGE("audit.purge"),

  /**
   * 生成会话分享链接（`#258`：分享是最该留痕的一类动作 —— 它把一份内部内容变成"有链接就能看"）。
   *
   * <p>★ 明细里**只记令牌前 8 位**，不记完整令牌：令牌本身就是访问凭证，把它抄进审计表等于 让"能读审计的人"顺手拿到一批访问入口。
   */
  CONVERSATION_SHARE("conversation.share"),

  /** 撤销会话分享链接（与生成成对：一条链接的生命周期两端都要能回答"谁做的"）。 */
  CONVERSATION_UNSHARE("conversation.unshare"),

  /**
   * 会话彻底删除（`#299`）：会话、消息、引用快照、附件行与字节一起从库里消失。
   *
   * <p>★ 审计不删（`13 §7.2` 第 3 条）：业务数据消失得越干净，"发生过什么"越只能靠这条记录回答。 它与 {@link #DOCUMENT_PURGE} 是同一口径的两个域。
   */
  CONVERSATION_PURGE("conversation.purge"),

  /**
   * 会话附件彻底删除（`#299`）：附件的文档行、分段、向量与来源字节（{@code cv_file} + 磁盘）一起消失。
   *
   * <p>★ 与 {@link #CONVERSATION_PURGE} 各留一条（issue `#299` 判据）：会话整体删除与单个附件删除是
   * 两条独立入口，混成一条就无法回答"这次到底删了什么"。
   */
  ATTACHMENT_PURGE("attachment.purge"),

  DOCUMENT_PURGE("document.purge"),

  /**
   * ★ 从回收站恢复（`#259`）。
   *
   * <p>恢复也是"边界被移动"：内容重新进入检索面。删除有痕、恢复没痕，等于只记了一半。
   */
  DOCUMENT_RESTORE("document.restore"),

  /**
   * 发布一个编排版本（`#198` 第四块）。
   *
   * <p>★ 为什么发布必须留痕：它把"画布上正在改的图"变成"线上正在跑的那一版"，是一次 <strong>面向使用者的行为切换</strong>。没有这条记录，事后无法回答"第 3
   * 版是谁在什么时候推的"， 也无法把一次线上异常对齐到具体版本。
   *
   * <p>明细里带 {@code version} 与 {@code nodeCount}：前者是"哪一版"，后者是"这次改了多少" （只记版本号时，两个相邻版本差 1 个节点与差 20
   * 个节点在审计里读起来一样）。图原文不进明细 —— 它已经完整存在 {@code as_workflow_version.graph}，抄进审计表只会让审计表膨胀且两处可能不一致。
   */
  WORKFLOW_PUBLISH("workflow.publish"),

  /**
   * 安全围栏的规则与分类变更（`#43` / `ROADMAP §11.53`）。
   *
   * <p>★ 明细里**记分类与规则序列，不记词面**：词表本身就是敏感内容，把它抄进审计表等于让"能读审计的人" 拿到一份可绕过清单的副本（同 {@link
   * #CONVERSATION_SHARE} 的令牌理由）。排障要的内容是"哪一类、哪一条、变了几条"。
   */
  GUARD_RULE_CHANGE("guard.rule.change"),

  /**
   * 安全围栏的**运行开关**变更（`inputEnabled` / `advisorsEnabled` / 默认话术）。
   *
   * <p>★ 为什么不与 {@link #GUARD_RULE_CHANGE} 合用一条：关掉围栏是本项目最危险的一次改动（它让全平台问答在无检查状态下运行），
   * 必须能被独立捞出来。两条动作合一条时，"最近有没有人关过围栏"这个问题就没法用一条查询回答。
   */
  GUARD_SETTINGS_CHANGE("guard.settings.change"),

  /**
   * 一次问答被安全围栏拦下（`13 §12` 的输入审计那一块）。
   *
   * <p>★ 明细里只有"分类 / 类型 / 规则 id / 归一化内容哈希前 8 位"，**没有用户原话也没有命中的词**： 前者是用户内容，后者是词表。留哈希前 8
   * 位只为把"同一条规则在一段时间内拦了多少次"聚起来。
   */
  GUARD_BLOCK("guard.block"),

  /**
   * 一次工具调用到达终态（{@code 0.10.x} · S5）。
   *
   * <p>★ 只记终态、不记"发起"：{@code tk_tool_invocation} 是状态机（有 RUNNING），而审计表是只追加的不可改记录。 两段都写会让同一个 {@code
   * callId} 在审计里出现两次，且"发起"那一条永远无法回答"结果如何"。
   *
   * <p>★ 明细里带 {@code status / durationMs / errorCode}，<strong>不带</strong>工具参数与结果正文：
   * 参数里可能有用户的业务数据（例如要处理的表格片段），审计不是内容仓库 —— 要复现请按 {@code tk_tool_invocation.args} 取原文。
   */
  TOOL_INVOKE("tool.invoke"),

  /**
   * 一次智能体任务到达终态（{@code 0.11.0}）。
   *
   * <p>★ 与 {@link #TOOL_INVOKE} 同一口径：只记终态、不记"发起"。{@code tk_task} 是状态机（有
   * RUNNING/PAUSED），审计表是只追加的不可改记录 —— 两段都写会让同一个任务在审计里出现两次。
   *
   * <p>★ 明细里带 {@code status / stepCount / errorCode}，不带任务目标与产物正文：目标可能是用户原话， 审计不是内容仓库（要复现按 {@code
   * tk_task.goal} 取）。
   */
  AGENT_TASK("agent.task"),

  /**
   * 下载一份工具产物（{@code 0.12.x} · 工程欠账：对外的"读取"动作要留痕）。
   *
   * <p>★ 为什么这条值得记：产物是<strong>文件</strong>，一次下载就是一次完整的内容搬运，比"看一条消息"重得多； 而且定向共享之后，被共享者也能下 ——
   * 没有留痕，"谁把这份文件拿走了"就答不上来。
   *
   * <p>★ 明细只带 {@code name / sizeBytes / mediaType}，不带内容；actor 是下载者本人。
   */
  ARTIFACT_DOWNLOAD("artifact.download"),

  /**
   * 出站正文的 PII 被掩码（{@code #85} · 0.16.0）。
   *
   * <p>★ 只记"哪几类、各几次"，<strong>不记原值与掩码后的值</strong>：原值本身就是敏感内容； 明细里带 {@code kinds}（如 {@code
   * phone:2,email:1}）与 {@code conversationId}。
   */
  GUARD_PII_MASK("guard.pii.mask"),

  /**
   * 检索正文疑似间接提示注入（{@code #84} · 0.16.0，只记不拦）。
   *
   * <p>★ 明细带 {@code rules}（规则 id 列表）与 {@code conversationId}，不带命中原文。
   */
  GUARD_INJECTION_SUSPICION("guard.injection.suspicion");

  private final String code;

  AuditAction(String code) {
    this.code = code;
  }

  /** 落库用的稳定编码（点分小写）。 */
  public String code() {
    return code;
  }
}
