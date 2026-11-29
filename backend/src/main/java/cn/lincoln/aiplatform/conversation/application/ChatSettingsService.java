package cn.lincoln.aiplatform.conversation.application;

import cn.lincoln.aiplatform.conversation.infrastructure.ChatSettingsStore;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 「通用会话」设置的用例层。
 *
 * <p>★ 这一层只做两件事：<b>读</b>、<b>改（含校验）</b>。它<b>不</b>决定"某次对话用哪套策略" —— 那是 {@link ChatPolicyResolver}
 * 的事（三层继承）。分开的理由： 前者是配置管理，后者是运行期解析，混在一起会让"改配置"和"跑对话"共享同一段校验分支。
 */
@Service
public class ChatSettingsService {

  private static final Logger log = LoggerFactory.getLogger(ChatSettingsService.class);

  private final ChatSettingsStore store;

  public ChatSettingsService(ChatSettingsStore store) {
    this.store = store;
  }

  /**
   * 通用问答的默认开场白 —— **全平台唯一一份**。
   *
   * <p>★ 为什么放在后端而不是前端常量：它会同时被两处用到 —— ① 新建通用问答会话时落成第一条消息 （{@code
   * ConversationListService#ensurePrologue}）；② 设置页拿它当"留空会变成什么"的说明。
   * 若前端再抄一份，管理员改了这里、页面提示还停在旧文案，而这种不一致**在界面上看不出来**。
   *
   * <p>★ 写法口径（给用户看，不是给模型看）：身份一句 → 怎么开始一句 → 能核对一句。第三句用 "编号能点开、不确定说不知道"代替免责声明，让用户知道该在哪里怀疑答案。
   */
  public static final String DEFAULT_PROLOGUE =
      String.join(
          "\n",
          "你问什么，我答什么，不带预设的应用场景。",
          "问题直接写在下面就行，一句话也够；有文件可以拖进来，我会先读再答。",
          "回答里的编号能点开，核对它依据的是哪段原文；不确定的地方我会说不知道。");

  /**
   * @return 当前设置
   */
  @Transactional(readOnly = true)
  public ChatSettingsView get() {
    return store.load();
  }

  /**
   * 整行覆盖更新。
   *
   * <p>★★ 先**构造一次策略**再落库：`ChatStreamPolicy` 的构造器是唯一的不变量检查处 （heartbeat×3 ≤ idle、所有值 >
   * 0）。这样"存进去的一定是能跑的组合"， 而不是"存进去、等第一次对话时才炸"。
   *
   * @param command 新设置
   * @param operator 操作人
   * @return 落库后的设置
   * @throws cn.lincoln.aiplatform.platform.domain.BusinessException 数值非法（400 + 修复建议）
   */
  @Transactional
  public ChatSettingsView update(ChatSettingsCommand command, UUID operator) {
    ChatSettingsView candidate =
        new ChatSettingsView(
            command.defaultModelId(),
            command.streamEnabled(),
            command.idleTimeoutMs(),
            command.heartbeatIntervalMs(),
            command.firstTokenBudgetMs(),
            command.systemPrompt(),
            command.prologue(),
            Boolean.TRUE.equals(command.retrievalEnabled()),
            // ★ 没传 = 保持 FULLTEXT（迁移前的实际行为），不是 parse 的 HYBRID 默认 ——
            //   老调用方只改别的字段时，不该顺带把检索模式换掉。
            command.retrievalMode() == null || command.retrievalMode().isBlank()
                ? cn.lincoln.aiplatform.platform.retrieval.RetrievalMode.FULLTEXT
                : cn.lincoln.aiplatform.platform.retrieval.RetrievalMode.parse(
                    command.retrievalMode()),
            command.retrievalKbIds(),
            command.retrievalThreshold() == null ? 0.3 : command.retrievalThreshold(),
            command.retrievalTopN() == null ? 5 : command.retrievalTopN(),
            command.historyMaxMessages() == null ? 20 : command.historyMaxMessages(),
            // ★ 开关默认 true（与 DB 默认一致）：没传这个字段的老调用方保持「开着」
            command.suggestionEnabled() == null || command.suggestionEnabled(),
            command.suggestionCount() == null ? 3 : command.suggestionCount(),
            command.maxOutputTokens(),
            null);
    try {
      // ★ 只为触发校验，不保留返回值
      candidate.toPolicy();
    } catch (IllegalArgumentException invalid) {
      throw ChatStreamPolicy.asBadRequest(invalid);
    }
    ChatSettingsView saved = store.save(candidate, operator);
    log.info(
        "通用会话设置已更新：stream={} idle={}ms heartbeat={}ms firstTokenBudget={}ms maxTokens={}（操作人 {}）",
        saved.streamEnabled(),
        saved.idleTimeoutMs(),
        saved.heartbeatIntervalMs(),
        saved.firstTokenBudgetMs(),
        saved.maxOutputTokens(),
        operator);
    return saved;
  }

  /**
   * 一次更新的入参（契约 {@code ChatSettingsCommand}）。
   *
   * <p>★ 与 {@link ChatSettingsView} 分开：入参没有 {@code updatedAt}（那是服务端写的）， 而把两者合并成同一个类型会让"客户端能不能传
   * updatedAt"变成一个靠自觉的问题。
   *
   * @param defaultModelId 默认对话模型（可空）
   * @param streamEnabled 是否流式
   * @param idleTimeoutMs 空闲超时
   * @param heartbeatIntervalMs 心跳间隔
   * @param firstTokenBudgetMs 首字延迟预算
   * @param systemPrompt 通用问答的初始提示词（可空 = 不加前缀）
   * @param prologue 通用问答空态的开场白（可空 = 用平台默认文案；给用户看，不进 prompt）
   * @param maxOutputTokens 单轮最大输出（可空）
   */
  public record ChatSettingsCommand(
      UUID defaultModelId,
      boolean streamEnabled,
      long idleTimeoutMs,
      long heartbeatIntervalMs,
      long firstTokenBudgetMs,
      String systemPrompt,
      String prologue,
      Boolean retrievalEnabled,
      String retrievalMode,
      java.util.List<UUID> retrievalKbIds,
      Double retrievalThreshold,
      Integer retrievalTopN,
      Integer historyMaxMessages,
      Boolean suggestionEnabled,
      Integer suggestionCount,
      Integer maxOutputTokens) {}
}
