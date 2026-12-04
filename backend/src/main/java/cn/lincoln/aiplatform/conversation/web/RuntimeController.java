package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.platform.web.ApiResponse;
import cn.lincoln.aiplatform.toolkit.ToolRuntimeQueryPort;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运行时状态读数（{@code 0.10.x} · S6）。
 *
 * <p>★ 它是只读的，且与业务链路<strong>没有执行关系</strong>：工具跑在问答链路里，这里只回答"跑过什么"。
 * 因此它单独一个端点、单独一个权限点（运营看板），用户即使没有工具权限也能看到「有过几次调用」—— 但看不到正文与产物内容（正文带工具输出，产物下载另走归属校验）。
 *
 * <p>权限：{@code dashboard:view}。与运营看板同权：它是运营读数，不是业务操作。
 */
@RestController
@RequestMapping("/api/v1/ops/runtime")
public class RuntimeController {

  private final ToolRuntimeQueryPort runtime;

  /** 运行读数的保留天数：与"要不要清理"无关，只决定这一页看多远（清理是保留策略的另一个问题）。 */
  private final int retentionDays;

  public RuntimeController(
      ToolRuntimeQueryPort runtime, @Value("${app.runtime.retention-days:7}") int retentionDays) {
    this.runtime = runtime;
    this.retentionDays = Math.max(1, retentionDays);
  }

  /**
   * 一次读全：汇总 + 最近调用 + 最近产物。
   *
   * <p>分页不做：状态页是"看最近发生了什么"，条数上限 200 足够；真需要翻历史时再按会话维度做。
   *
   * @param limit 最近多少条（夹到 1–200）
   * @return 汇总、调用列表、产物列表、任务列表
   */
  @GetMapping
  @PreAuthorize("hasAuthority('dashboard:view')")
  public ApiResponse<RuntimeView> load(@RequestParam(defaultValue = "50") int limit) {
    int safeLimit = Math.max(1, Math.min(200, limit));
    Instant since = Instant.now().minus(retentionDays, ChronoUnit.DAYS);
    return ApiResponse.ok(
        new RuntimeView(
            retentionDays,
            runtime.summary(since),
            runtime.recentInvocations(safeLimit, since),
            runtime.recentArtifacts(safeLimit, since),
            runtime.recentTasks(safeLimit, since),
            runtime.recentAudits(safeLimit, since)));
  }

  /**
   * 状态页的返回体。
   *
   * @param retentionDays 这一页看的天数（{@code app.runtime.retention-days}）
   * @param summary 汇总
   * @param invocations 最近的工具调用
   * @param artifacts 最近的产物
   * @param tasks 最近的智能体任务（{@code 0.11.0} · A5）
   * @param audits 与工具/产物相关的最近审计（{@code 0.13.0} · D2 第四段）
   */
  public record RuntimeView(
      int retentionDays,
      ToolRuntimeQueryPort.Summary summary,
      List<ToolRuntimeQueryPort.ToolInvocationRow> invocations,
      List<ToolRuntimeQueryPort.ArtifactRow> artifacts,
      List<ToolRuntimeQueryPort.TaskRow> tasks,
      List<ToolRuntimeQueryPort.AuditRow> audits) {}
}
