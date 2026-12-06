package cn.lincoln.aiplatform.toolkit.springai.builtin;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/** 慢工具（0.15.0 · A5）：行为与旧 {@code SlowToolExecutor} 一致，超时/取消由适配器与 ToolLoop 负责。 */
public class SlowTool {

  public static final int DEFAULT_SECONDS = 5;
  public static final int MAX_SECONDS = 30;

  @Tool(name = "slow", description = "睡一会儿再回答，用于观察工具执行中的状态。")
  public String slow(@ToolParam(description = "睡几秒（1–30）", required = false) Integer seconds)
      throws InterruptedException {
    int value = seconds == null ? DEFAULT_SECONDS : Math.max(1, Math.min(MAX_SECONDS, seconds));
    Thread.sleep(value * 1000L);
    return "等了 " + value + " 秒。";
  }
}
