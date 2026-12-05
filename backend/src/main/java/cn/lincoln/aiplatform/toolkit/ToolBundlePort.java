package cn.lincoln.aiplatform.toolkit;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 工具包（{@code 0.13.x} · 1.1）。包是<strong>编辑期的便利</strong>：应用配置里一次选一包，落库时展开成 一个个 {@code
 * as_assistant_tool} 行 —— 运行时权限判定仍按单个工具名，包不参与判定。
 *
 * <p>★ 删包不撤销已展开的绑定：设计上"删包不影响已引用该包的应用与提示词"。{@link #delete(UUID)} 只删包与包内项， {@code as_assistant_tool}
 * / {@code as_prompt_tool} 里的工具名原样保留。
 */
public interface ToolBundlePort {

  /** 全部包（含工具明细与"被 N 个应用引用"）。 */
  List<BundleView> list();

  /** 新建。{@code code} 必须唯一；{@code toolCodes} 里每件都必须在 {@code tk_tool} 里且已启用。 */
  BundleView create(String code, String name, String description, List<String> toolCodes);

  /** 改名 / 改说明 / 换包内工具（全量替换）。 */
  BundleView update(UUID id, String name, String description, List<String> toolCodes);

  /** 删包（级联删包内项；不动应用已展开的绑定）。 */
  void delete(UUID id);

  /** 把若干包展开成工具名集合（不校验启用，调用方自己过滤）。 */
  Set<String> expand(Collection<UUID> bundleIds);

  /** 这个应用绑定过哪些包。 */
  List<UUID> bundleIdsOf(UUID assistantId);

  /** 这些包里哪些真实存在（用于把"不存在的包"拦成 400，而不是让外键抛 500）。 */
  Set<UUID> existing(Collection<UUID> bundleIds);

  /**
   * 一个包。
   *
   * @param id 包 id
   * @param code 稳定标识
   * @param name 显示名
   * @param description 说明
   * @param toolCodes 包内工具（按登记顺序）
   * @param refCount 有多少应用绑定过这个包（只作提示，不是权限来源）
   * @param promptRefCount 有多少提示词绑定过这个包（只作提示，不是权限来源）
   */
  record BundleView(
      UUID id,
      String code,
      String name,
      String description,
      List<String> toolCodes,
      int refCount,
      int promptRefCount) {}
}
