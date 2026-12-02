package cn.lincoln.aiplatform.toolkit;

import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import java.util.List;
import java.util.UUID;

/**
 * 工具的注册表：<strong>先问"这个模型能声明什么"，再问"这个用户能看见什么"</strong>。
 *
 * <p>★ 两个过滤维度<strong>不能互相替代</strong>：
 *
 * <ul>
 *   <li>{@code modelId} 维度（模型能力：这个模型支不支持工具、有没有配工具集）来自 {@code platform.model.ToolProvider#toolsFor}；
 *   <li>{@link ScopeFilter} 维度（用户权限：这个人有没有用某个工具的权限点、能不能碰某密级）来自本接口。
 * </ul>
 *
 * <p>★ <strong>顺序是"先模型、再权限"</strong>：反过来的话，同一个模型会被反复问同一份清单， 而权限过滤是纯内存运算（{@code ScopeFilter}
 * 已经把库查完了，见它的 javadoc：展开发生在构造范围那一刻）。
 *
 * <p>★ 实现必须遵守一条：{@link #visibleTools} 里出现的每个 {@code name}， {@link #resolve}
 * 都必须能解析到实例。否则就是<strong>"看得见、点不动"</strong>——比"看不见"更糟， 因为用户会一直点。这条由 {@code ToolRegistryContractTest}
 * 钉住。
 */
public interface ToolRegistry {

  /**
   * 这次对话、这个用户能声明给模型的工具清单（<strong>已过模型维度与权限维度</strong>）。
   *
   * <p>★ 空表表示"不启用工具调用"，不是"这个模型没有工具"。两者的区别在请求体上：空表时上游请求里 <strong>连 {@code tools}
   * 键都不出现</strong>（不是空数组）—— 与 {@code ToolProvider#toolsFor} 的口径一致。
   *
   * @param modelId 这次对话用的模型
   * @param scope 当前用户的可见范围（不可空）
   */
  List<ToolSpec> visibleTools(UUID modelId, ScopeFilter scope);

  /**
   * 按名字找到执行者。
   *
   * <p>★ <strong>越权与不存在都返回 {@code null}</strong>（上层映射为 404，不是 403）：返回 403 等于告诉
   * 调用者"这个工具存在但你无权用"，而"看不见 ⇒ 404"是本项目的硬约束（{@code 05 §3}、{@code 07 §3.3}）。
   *
   * @return 可执行者；看不见或不存在时为 {@code null}
   */
  ToolExecutor resolve(String name, ScopeFilter scope);
}
