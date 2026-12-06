package cn.lincoln.aiplatform.toolkit.springai;

import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.List;

/**
 * 社区工具的执行器集合。
 *
 * <p>★ 单独包一层而不是让 {@code DevToolRegistry} 直接注入 {@code List<ToolExecutor>}：Spring 的泛型集合 注入会把本类的 bean
 * 也当成一个元素，装配关系不清晰；这里显式命名，注册表只加一次。
 */
public record CommunityToolSet(List<ToolExecutor> executors) {

  public CommunityToolSet {
    executors = executors == null ? List.of() : List.copyOf(executors);
  }
}
