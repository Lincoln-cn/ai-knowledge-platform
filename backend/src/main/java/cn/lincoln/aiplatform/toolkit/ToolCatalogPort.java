package cn.lincoln.aiplatform.toolkit;

import java.util.List;
import java.util.UUID;

/**
 * 工具登记表（{@code tk_tool}）的只读视图（{@code 0.10.x} · 工具绑定）。
 *
 * <p>★ 它回答"平台有哪些工具、开关开没开、调用它要哪个权限点"，不回答"某个应用能用哪些"：后者是应用绑定（{@code as_assistant_tool}）。分开的理由 ——
 * 登记是全局的，绑定是按应用的，混在一张表里会让"改工具描述"与"给应用授权" 变成同一个动作。
 *
 * <p>★ {@code code} 是稳定标识（{@code ToolExecutor.name()} 与审计都用它），{@code name} 只是显示名： 改显示名不能让已有的绑定失效。
 */
public interface ToolCatalogPort {

  /** 全部登记项（含已停用的 —— 管理端要能看到并重新打开）。 */
  List<ToolEntry> entries();

  /**
   * 开关一项工具（{@code 0.13.0} · D4）。
   *
   * <p>★ 停用后注册表下一轮就不再返回它 —— 模型看不到，而不是"看得见但点了报错"。
   *
   * @param code 稳定标识
   * @param enabled 开 / 关
   * @return 是否命中一行（未登记的工具返回 {@code false}，调用方据此回 400）
   */
  boolean setEnabled(String code, boolean enabled);

  /**
   * 一条登记。
   *
   * @param id 主键
   * @param code 稳定标识（与执行器 name 对齐）
   * @param name 显示名
   * @param description 一句话说明
   * @param enabled 是否允许被放出（停用后注册表不再返回它）
   * @param permissionCode ★ 调用它需要的权限点（{@code tk_tool.permission_code}）；{@code null}/空白 = 不按权限点收口
   */
  record ToolEntry(
      UUID id,
      String code,
      String name,
      String description,
      boolean enabled,
      String permissionCode) {}
}
