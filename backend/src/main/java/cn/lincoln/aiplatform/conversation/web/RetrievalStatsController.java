package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.RetrievalStageReport;
import cn.lincoln.aiplatform.conversation.infrastructure.JdbcRetrievalStageStatsAdapter;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 检索分段耗时的只读聚合（契约 {@code frontend/src/api/retrieval.ts}）。
 *
 * <h3>它补的是哪个缺口</h3>
 *
 * <p>`ROADMAP.md:2235` 写的是"分段耗时进回包与日志"。日志那半一直是有的（{@code RetrievalService} 13 个 {@code
 * timer.add}），回包那半只做在命中测试页；而**"这几天检索慢不慢"**在两者里都查不到 —— 日志是一次一个请求，回包只看当前这一条。
 *
 * <h3>为什么路径挂在 {@code /conversations} 下</h3>
 *
 * <p>数据在 {@code cv_message}，而 {@code retrieval} 模块不得依赖 {@code conversation}（那条边是模块金丝雀守的分层）。
 * 端点跟着数据的主人走，不为了让 URL 好看把分层拆掉。
 *
 * <h3>权限</h3>
 *
 * <p>与检索参数同族用 {@code platform:retrieval:manage}：它是"这一域的可见性跟着它的管理者"。★ 只回聚合数字 —— 没有会话 id、没有问句、没有文档名，
 * 所以它不会变成"看别人问了什么"的侧门。
 */
@RestController
@RequestMapping("/api/v1/conversations")
public class RetrievalStatsController {

  private final JdbcRetrievalStageStatsAdapter stats;

  public RetrievalStatsController(JdbcRetrievalStageStatsAdapter stats) {
    this.stats = stats;
  }

  /**
   * 最近若干天的分段分布。
   *
   * @param days 窗口（天），夹在 1..90 —— 上界是为了让 p95 落在有意义的样本量上，下界是 {@code make_interval} 不接受 0
   */
  @GetMapping("/retrieval-stats")
  @PreAuthorize("hasAuthority('platform:retrieval:manage')")
  public ApiResponse<RetrievalStageReport> retrievalStats(
      @RequestParam(name = "days", defaultValue = "7") int days) {
    int window = Math.min(90, Math.max(1, days));
    return ApiResponse.ok(
        new RetrievalStageReport(window, stats.measuredMessages(window), stats.stages(window)));
  }
}
