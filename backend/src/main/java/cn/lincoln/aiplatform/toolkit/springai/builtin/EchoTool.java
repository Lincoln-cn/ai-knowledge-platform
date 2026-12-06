package cn.lincoln.aiplatform.toolkit.springai.builtin;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 回显工具（0.15.0 · A5）：原来手写 {@code ToolExecutor} 的 {@code echo}，现在改用 Spring AI 的 {@code @Tool}。
 *
 * <p>★ 它是"适配器能跑通"的最小样本：一个参数、一个返回值、没有副作用。行为与旧的 {@code EchoToolExecutor} 一致 —— 参数缺失返回空串，不抛异常。
 */
public class EchoTool {

  @Tool(name = "echo", description = "把你给的文本原样返回。用于测试工具调用链路是否接通。")
  public String echo(@ToolParam(description = "要回显的文本") String text) {
    return text == null ? "" : text;
  }
}
