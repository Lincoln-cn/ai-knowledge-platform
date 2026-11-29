package cn.lincoln.aiplatform.conversation.application;

import java.util.List;

/**
 * 检索分段的实测读数（聚合视图）。
 *
 * <h3>它回答什么问题</h3>
 *
 * <p>"这几天的检索链路，时间都花在哪一段、有没有哪一段在抖。" — 此前这个问题只能靠翻日志：{@code RetrievalService} 有 13 个 {@code
 * timer.add}，但那是**单次请求**的读数，而"慢"通常是个分布问题（p95 才是用户感受到的那个）。
 *
 * <h3>★ 为什么它落在 conversation 而不是 retrieval</h3>
 *
 * <p>数据在 {@code cv_message.retrieval_stages}（`V127`），而 {@code retrieval} 模块**不得依赖 {@code
 * conversation}** —— 那条边正是模块金丝雀样本要守住的分层：检索是"被问答调用"的一侧，反向依赖意味着分层塌了。所以端点跟着数据的主人走。
 *
 * <h3>★ 只回聚合数字，不回任何正文</h3>
 *
 * <p>{@link RetrievalStageStats} 里没有会话 id、没有问句、没有文档名 —— 一旦带上这些，"看耗时"就顺手变成了"看别人问了什么"。
 *
 * @param days 统计窗口（天）
 * @param measuredMessages 窗口内**带读数**的消息条数（不是总数 —— 总数要另给，否则"平均值"的分母会被沉默的消息稀释）
 * @param stages 按 p95 倒序的分段
 */
public record RetrievalStageReport(
    int days, long measuredMessages, List<RetrievalStageStats> stages) {

  /** 一个分段名在窗口内的分布。 */
  public record RetrievalStageStats(
      String name, long samples, double p50Ms, double p95Ms, int maxMs) {}
}
