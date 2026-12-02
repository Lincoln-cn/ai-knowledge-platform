/**
 * 会话与问答（conversation）—— 流式问答、引用、多轮、停止/重生成，以及引用分享的实时再滤。
 *
 * <p>★ <strong>不直接依赖 {@code knowledge}</strong>（{@code 01 §三.3} 的刻意取舍）：
 * 问答需要的是"命中分段的完整引用信息"（标题、内容、文档名、库名、排名）， 那正是 {@code retrieval} 的返回值 —— 少一个依赖，少一处耦合。
 *
 * <p>★ SSE 契约的四条时序由这里保证（{@code api/stream-types.ts} 权威）： {@code meta → refs → delta* → artifact →
 * done} · <strong>refs 必须先于第一个 delta</strong> · 任何终止路径（正常/停止/断开/超时）<strong>恰好一次 done</strong> · 心跳
 * {@code :keep-alive}（20s，60s 空闲主动结束）。流式下命中文档要从流元素 context 读， 不能等 {@code
 * ChatResponse.metadata}（{@code 11 §9}）。
 *
 * <p>依赖：{@code platform} · {@code identity} · {@code modelcatalog} · {@code retrieval} · {@code
 * toolkit}。
 *
 * <p>★ {@code toolkit} 是"被问答调用"的一侧（{@code 0.10.x} · S4 接入）：问答把"模型要工具"这件事 交给 {@code ToolLoop}
 * 编排，自己只管把两条过程事件写进流。方向必须是 {@code conversation → toolkit}，反向由 {@code ModuleBoundaryTest} 钉死。
 *
 * <p>★★ {@code assistant} <strong>已从本清单撤下</strong>（第 17 周收口）：问答链路此前直接持有 {@code Assistant}/{@code
 * AssistantRepository}，那读的是另一个 {@code CLOSED} 模块的内部类型；现在它只认识 {@code
 * platform.assistant.AppBindingPort}（跨模块 SPI 放 platform、实现放 assistant）。
 *
 * <p>★ 撤下这一条本身就是<strong>收紧</strong>：将来若有人再让 {@code conversation} 直接依赖 {@code assistant}
 * 的内部类型，{@code ModuleBoundaryTest} 会立刻判红（而不是等到"那个类型恰好不在暴露面上"才偶然红一次）。
 */
@ApplicationModule(
    allowedDependencies = {"platform", "identity", "modelcatalog", "retrieval", "toolkit"})
package cn.lincoln.aiplatform.conversation;

import org.springframework.modulith.ApplicationModule;
