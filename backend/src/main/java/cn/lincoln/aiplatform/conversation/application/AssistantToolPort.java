package cn.lincoln.aiplatform.conversation.application;

import java.util.Set;
import java.util.UUID;

/**
 * 应用绑定的工具（{@code as_assistant_tool}）的只读视图（{@code 0.10.x} · 工具绑定）。
 *
 * <p>★ 语义只有一句：<strong>有行 = 这个应用只允许这几件工具；没有行 = 不挂工具</strong>。 调用方（{@code
 * ChatService}）据此把注册表里的可见工具再收窄一层；返回空集合时**不能**回落成"全部放行"， 否则"应用没绑工具"会被读成"应用能用所有工具"——这正是本项目头号病的形状。
 */
public interface AssistantToolPort {

  /**
   * 这个应用绑定的工具 code（只含 enabled 的）。
   *
   * @param assistantId 应用 id
   * @return 绑定的 code；空集合 = 没绑（不是"不知道"）
   */
  Set<String> boundCodes(UUID assistantId);
}
