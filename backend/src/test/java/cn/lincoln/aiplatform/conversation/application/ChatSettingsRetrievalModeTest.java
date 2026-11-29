package cn.lincoln.aiplatform.conversation.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.lincoln.aiplatform.platform.retrieval.RetrievalMode;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalParams;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 通用问答的检索模式必须来自平台设置（`V128`），不能是一个写死的常量。
 *
 * <h3>这条判据防的是什么</h3>
 *
 * <p>改造前 `ChatService.effectiveRetrieval` 里是 `RetrievalMode.FULLTEXT` 字面量，注释还写着"平台设置没有检索模式这一格" ——
 * 于是"从知识库发起的对话只走全文检索"成了一个**界面上看不见、日志里也不说**的事实。
 *
 * <p>★ 它躲过了所有既有闸门：`RetrievalParams` 能存这个值（`AppRetrievalParamsTest` 断的就是"能存"），但
 * **没有任何一条判据断到"这一格是从设置里读的"**。所以把 `policyResolver.retrievalMode()` 换回字面量，全仓仍然是绿的。
 *
 * <h3>★ 每条断言红在哪</h3>
 *
 * <ul>
 *   <li>把 `effectiveRetrieval` 里的 `policyResolver.retrievalMode()` 换回 `RetrievalMode.FULLTEXT` ⇒
 *       第一条红（拿到 FULLTEXT 而设置是 HYBRID）；
 *   <li>把 null 兜底那一行删掉 ⇒ 第二条红（拿到 null）。
 * </ul>
 *
 * <p>★ 本类不碰数据库、不碰 Spring：`setPolicyResolver` 是包可见的可选注入，直接给替身即可。
 */
class ChatSettingsRetrievalModeTest {

  /** 只造 `effectiveRetrieval` 会读的两格：`retrieval`（null = 走平台设置）与 `rerankListwise`。 */
  private static ChatTurnWriter.PreparedTurn turn() {
    return new ChatTurnWriter.PreparedTurn(
        UUID.randomUUID(), // conversationId
        UUID.randomUUID(), // assistantMessageId
        UUID.randomUUID(), // userMessageId
        "trace-mode", // traceId
        "test-model", // modelLabel
        UUID.randomUUID(), // modelId
        List.of(UUID.randomUUID()), // kbIds
        false, // multiTurn
        false, // thinkingEnabled
        null, // appId（null = 通用问答）
        null, // rolePrompt
        List.of(), // promptTexts
        null, // 应用级检索参数（null = 走平台设置，正是被测的那条路）
        null, // rerankListwise
        null); // userId
  }

  /** 8 个参数全 null：`effectiveRetrieval` 是纯函数式的一段，只读 `turn` 与 `policyResolver`。 */
  private static ChatService serviceWith(ChatPolicyResolver resolver) {
    ChatService service = new ChatService(null, null, null, null, null, null, null, null);
    service.setPolicyResolver(resolver);
    return service;
  }

  @Test
  void theModeComesFromTheSettingsRowNotFromAConstant() {
    ChatPolicyResolver resolver = mock(ChatPolicyResolver.class);
    when(resolver.retrievalMode()).thenReturn(RetrievalMode.HYBRID);
    when(resolver.retrievalThreshold()).thenReturn(0.42);
    when(resolver.retrievalTopN()).thenReturn(7);

    RetrievalParams got = serviceWith(resolver).effectiveRetrieval(turn());

    // ★ 改回写死的 FULLTEXT ⇒ 这条立刻红
    assertThat(got.mode()).isEqualTo(RetrievalMode.HYBRID);
    // 顺带断住同一段里另外两格也还在读设置（而不是被改成常量）
    assertThat(got.threshold()).isEqualTo(0.42);
    assertThat(got.topN()).isEqualTo(7);
  }

  @Test
  void aMissingModeFallsBackToFulltextInsteadOfPropagatingNull() {
    ChatPolicyResolver resolver = mock(ChatPolicyResolver.class);
    when(resolver.retrievalMode()).thenReturn(null);
    when(resolver.retrievalThreshold()).thenReturn(0.30);
    when(resolver.retrievalTopN()).thenReturn(5);

    RetrievalParams got = serviceWith(resolver).effectiveRetrieval(turn());

    // ★ 兜底成迁移前的行为：设置没读到 ≠ 该换一种检索方式。
    //   删掉兜底那一行 ⇒ 这里拿到 null，断言红。
    assertThat(got.mode()).isEqualTo(RetrievalMode.FULLTEXT);
  }
}
