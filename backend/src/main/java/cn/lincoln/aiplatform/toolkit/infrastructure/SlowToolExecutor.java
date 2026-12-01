package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.List;
import java.util.Map;

/**
 * 慢工具（{@code 0.10.x} · S4 的假工具）：睡 N 秒再返回，用来在真栈上观察"执行中"的格子与心跳。
 *
 * <p>★ 它故意<strong>不</strong>自己判超时：超时由执行器（S5 的容器执行）负责，S4 的假工具只回答
 * "真的等了一会儿"。这样"执行中持续多久"是可控的，而"超时之后是什么样"留给 S5。
 *
 * @see EchoToolExecutor
 */
public final class SlowToolExecutor implements ToolExecutor {

  /** 工具名。 */
  public static final String NAME = "slow";

  /** 默认睡多久（秒）—— 足够让前端看到"执行中"，又不至于把测试拖很久。 */
  public static final int DEFAULT_SECONDS = 5;

  /** 上限（秒）：防止模型写个 3600 把线程占住。 */
  public static final int MAX_SECONDS = 30;

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public ToolSpec spec() {
    return new ToolSpec(
        NAME,
        "睡一会儿再回答，用于观察工具执行中的状态。",
        Map.of(
            "type", "object",
            "properties", Map.of("seconds", Map.of("type", "integer", "description", "睡几秒（1–30）")),
            "required", List.of()));
  }

  @Override
  public InvocationResult invoke(InvocationRequest request) {
    long startedAt = System.nanoTime();
    int seconds = seconds(request.arguments().get("seconds"));
    try {
      Thread.sleep(seconds * 1000L);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return InvocationResult.failed(
          InvocationResult.Status.CANCELLED,
          "等待被中断",
          "TOOL_CANCELLED",
          EchoToolExecutor.elapsedMs(startedAt));
    }
    return InvocationResult.succeeded(
        "等了 " + seconds + " 秒。", EchoToolExecutor.elapsedMs(startedAt));
  }

  @Override
  public void cancel(String invocationId) {
    // 线程中断由调用方负责；这里没有可取消的进程
  }

  private static int seconds(Object raw) {
    int value;
    if (raw instanceof Number number) {
      value = number.intValue();
    } else if (raw != null) {
      try {
        value = Integer.parseInt(String.valueOf(raw).trim());
      } catch (NumberFormatException e) {
        value = DEFAULT_SECONDS;
      }
    } else {
      value = DEFAULT_SECONDS;
    }
    return Math.max(1, Math.min(MAX_SECONDS, value));
  }
}
