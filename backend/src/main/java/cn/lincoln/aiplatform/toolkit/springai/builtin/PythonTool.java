package cn.lincoln.aiplatform.toolkit.springai.builtin;

import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.infrastructure.PythonToolExecutor;
import cn.lincoln.aiplatform.toolkit.springai.SpringAiToolAdapter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Python 工具（0.15.0 · A5 迁移）：执行仍交给旧的 {@link PythonToolExecutor}，这里只做参数与产物/取消的桥接。
 *
 * <p>为什么保留旧执行器：一次性容器、网络禁用、内存/CPU 限额、产物大小上限都是它实现的；重写一遍只会把安全边界写丢。
 */
public class PythonTool {

  private static final PythonToolExecutor EXECUTOR = new PythonToolExecutor();

  @Tool(name = "python", description = "在隔离容器里执行一段 Python，返回标准输出与 /work/out 下的文件清单")
  public String python(
      @ToolParam(description = "要执行的 Python 3 代码；工作目录 /work，写出的文件放进 /work/out/") String code,
      ToolContext context)
      throws InterruptedException {
    InvocationRequest request = (InvocationRequest) context.getContext().get("aip.invocation");
    SpringAiToolAdapter.ArtifactSink artifacts =
        (SpringAiToolAdapter.ArtifactSink) context.getContext().get("aip.artifacts");
    SpringAiToolAdapter.Cancellation cancellation =
        (SpringAiToolAdapter.Cancellation) context.getContext().get("aip.cancel");
    if (request == null || artifacts == null || cancellation == null) {
      throw new IllegalStateException("Python 工具缺少平台调用上下文");
    }

    InvocationRequest withCode =
        new InvocationRequest(
            request.invocationId(),
            request.toolName(),
            java.util.Map.of("code", code),
            request.subjectId(),
            request.clearance(),
            request.conversationId(),
            request.kbIds());
    cancellation.register(() -> EXECUTOR.cancel(withCode.invocationId()));
    InvocationResult result = EXECUTOR.invoke(withCode);
    if (result.status() == InvocationResult.Status.CANCELLED) {
      throw new InterruptedException("等待被中断");
    }
    if (result.status() != InvocationResult.Status.SUCCEEDED) {
      throw new IllegalStateException(result.text());
    }
    result.artifacts().forEach(artifacts::add);
    return result.text();
  }
}
