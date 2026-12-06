package cn.lincoln.aiplatform.platform.model;

import java.util.UUID;

/**
 * 子代理的一次性补全入口。
 *
 * <p>★ 为什么不让子代理自己用全局 {@code ChatClient.Builder}：它只会拿到**部署级默认模型**，而应用可以选自己的模型。 Task
 * 工具由哪个应用调用、那一轮用的哪个模型，只有对话链路知道；所以由链路把 {@code modelId} 带进工具上下文，子代理再从这里按同一个模型发起请求。否则“应用 A 用模型
 * X，子代理偷偷用模型 Y”会在费用、可见范围与输出风格上三处都对不上，而且界面上看不出来。
 */
public interface SubagentChatPort {

  /**
   * 用指定模型跑一次独立的补全。
   *
   * @param modelId 应用这一轮实际使用的模型目录 id；null 表示调用方没有模型上下文（由实现方决定退回默认或拒绝）
   * @param system 子代理的系统指令
   * @param user 子任务正文
   */
  String complete(UUID modelId, String system, String user);
}
