package cn.lincoln.aiplatform.conversation.web;

import cn.lincoln.aiplatform.conversation.application.TraceStore;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 请求链路只读查询（C6）。
 *
 * <p>★ 权限用 {@code audit:view} 而不是 {@code system:manage}：它带用户问句，是排查材料，
 * 不是配置入口；真实组织里“能看审计”和“能改角色”也常是两个岗位。
 *
 * <p>★ 列表只回摘要（问句 + 状态 + 总耗时 + 段数），详情才回段；这样列表页不会因为 一次取 50 条 × 几十段而变慢。
 */
@RestController
@RequestMapping("/api/v1/traces")
public class TraceController {

  private final TraceStore traces;

  public TraceController(TraceStore traces) {
    this.traces = traces;
  }

  @GetMapping
  @PreAuthorize("hasAuthority('audit:view')")
  public ApiResponse<List<TraceStore.Summary>> list(
      @RequestParam(name = "traceId", required = false) String traceId,
      @RequestParam(name = "conversationId", required = false) UUID conversationId,
      @RequestParam(name = "limit", defaultValue = "50") int limit) {
    return ApiResponse.ok(traces.list(traceId, conversationId, limit));
  }

  @GetMapping("/{traceId}")
  @PreAuthorize("hasAuthority('audit:view')")
  public ApiResponse<TraceStore.Detail> detail(@PathVariable String traceId) {
    return ApiResponse.ok(
        traces
            .find(traceId)
            .orElseThrow(
                () ->
                    new cn.lincoln.aiplatform.platform.domain.BusinessException(
                        cn.lincoln.aiplatform.platform.domain.ErrorCode.NOT_FOUND,
                        "没有这条请求链路（可能已过 30 天保留期）")));
  }
}
