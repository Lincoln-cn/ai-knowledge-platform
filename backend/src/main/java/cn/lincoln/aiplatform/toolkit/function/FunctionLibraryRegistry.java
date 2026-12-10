package cn.lincoln.aiplatform.toolkit.function;

import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 把函数库里的启用项翻译成 {@link ToolExecutor}（{@code 0.19.0} · C3）。
 *
 * <p>★ 每次问“有哪些工具”都查一次库，而不是启动时快照：管理端新增/停用函数后，下一轮对话就生效。 函数数量是个位数到几十的量级，查询成本远低于“让用户重启服务”。
 *
 * <p>★ 这里不加缓存：缓存会让“停用一个函数”和“删掉一个函数”在运行中的进程里出现两套真相。
 */
@Component
public class FunctionLibraryRegistry {

  private final FunctionLibraryPort port;
  private final String image;

  public FunctionLibraryRegistry(
      FunctionLibraryPort port,
      @Value("${app.toolkit.function.image:python:3.12-alpine}") String image) {
    this.port = port;
    this.image = image;
  }

  /** 当前启用、可交给模型的函数工具。 */
  public List<ToolExecutor> enabled() {
    return port.list().stream()
        .filter(FunctionDefinition::enabled)
        .map(definition -> (ToolExecutor) new ScriptFunctionExecutor(definition, image))
        .toList();
  }

  /** 按模型看到的 {@code fn_<name>} 解析；只认启用的函数。 */
  public ToolExecutor find(String toolName) {
    if (toolName == null || !toolName.startsWith("fn_")) {
      return null;
    }
    String name = toolName.substring(3);
    return port.findByName(name)
        .filter(FunctionDefinition::enabled)
        .map(definition -> (ToolExecutor) new ScriptFunctionExecutor(definition, image))
        .orElse(null);
  }
}
