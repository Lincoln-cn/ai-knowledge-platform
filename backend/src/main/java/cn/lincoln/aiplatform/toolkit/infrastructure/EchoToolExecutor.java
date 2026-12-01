package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.List;
import java.util.Map;

/**
 * 回显工具（{@code 0.10.x} · S4 的假工具）：把调用方给的 {@code text} 原样返回。
 *
 * <p>★ <strong>它在做什么、不在做什么</strong>：它只证明"模型要工具 → 平台执行 → 结果进下一轮"这条链路
 * 真的通了；它<strong>不</strong>证明沙箱、超时、产物这些 S5 的能力。所以它永远只在 {@code app.toolkit.dev-tools.enabled=true}
 * 时被装配（见 {@link DevToolRegistry}）， 不会出现在默认部署里 —— 一个"回显一切"的工具上了生产，等于把模型收到的输入原样吐回给用户。
 *
 * <p>★ {@link #invoke} 不抛异常：参数缺失返回空串（仍是成功），因为"模型少给一个字段"是模型的事， 不是工具故障；真正的参数校验在 schema 里，模型能读到。
 */
public final class EchoToolExecutor implements ToolExecutor {

  /** 工具名（与 {@link #spec()} 逐字相同）。 */
  public static final String NAME = "echo";

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public ToolSpec spec() {
    return new ToolSpec(
        NAME,
        "把你给的文本原样返回。用于测试工具调用链路是否接通。",
        Map.of(
            "type", "object",
            "properties", Map.of("text", Map.of("type", "string", "description", "要回显的文本")),
            "required", List.of("text")));
  }

  @Override
  public InvocationResult invoke(InvocationRequest request) {
    long startedAt = System.nanoTime();
    Object text = request.arguments().get("text");
    String value = text == null ? "" : String.valueOf(text);
    return InvocationResult.succeeded(value, elapsedMs(startedAt));
  }

  @Override
  public void cancel(String invocationId) {
    // 回显是瞬时完成的，没有可取消的进程
  }

  static long elapsedMs(long startedAt) {
    return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000L);
  }
}
