package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import cn.lincoln.aiplatform.toolkit.ToolRegistry;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * "没有工具"的注册表实现（半步 1 的骨架阶段，唯一允许的实现）。
 *
 * <p>★ <strong>为什么要有这个类</strong>，与 {@code platform.infrastructure.NoopToolProvider} 的理由逐字相同：
 *
 * <ul>
 *   <li><strong>不装配的情况</strong>，将来任何一处 {@code ObjectProvider<ToolRegistry>} 拿到的是空，
 *       于是"没有工具"与"有人忘了装配"在代码里长得一模一样 —— 这正是本项目反复记录的头号病 {@code silent-failure} 的形状；
 *   <li><strong>装配一个明确返回空表的实现</strong>之后，"今天没有工具可调"变成一件 <strong>可以被读出来、也可以被断言</strong>的事。
 * </ul>
 *
 * <p>★ 它<strong>不是</strong>"将来会被替换掉的占位实现"意义上的占位 —— 只要没有真正的工具执行链路，
 * 它就一直是正确实现。接真工具时应当<strong>新增</strong>一个实现（例如 {@code DeclaredToolRegistry}） 并由配置决定用哪个，而不是把这个类改成半成品。
 *
 * @see cn.lincoln.aiplatform.toolkit.ToolRegistry
 */
@Component
public class NoopToolRegistry implements ToolRegistry {

  /**
   * 恒返回空表。
   *
   * <p>★ 空表而不是 {@code null}：调用方拿到的永远是一个可迭代的集合，"没有工具"不需要额外判空。
   */
  @Override
  public List<ToolSpec> visibleTools(UUID modelId, ScopeFilter scope) {
    return List.of();
  }

  /**
   * 恒返回 {@code null}（看不见 ⇒ 404）。
   *
   * <p>★ 不抛异常：把"不存在的工具"与"越权的工具"抛成两种异常，等于让 404/403 的分支散落到每个调用点； 统一返回 {@code
   * null}、由上层一处映射，是本项目"看得见才存在"的口径。
   */
  @Override
  public ToolExecutor resolve(String name, ScopeFilter scope) {
    return null;
  }
}
