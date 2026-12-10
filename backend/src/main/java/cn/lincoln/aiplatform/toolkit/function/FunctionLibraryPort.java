package cn.lincoln.aiplatform.toolkit.function;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 函数库的持久化端口（{@code 0.19.0} · C3）。
 *
 * <p>★ 与 {@code ToolCatalogPort} 分开：{@code tk_tool} 回答“平台承认哪些工具”，函数库回答“用户写了什么”。 把脚本正文塞进 {@code
 * tk_tool} 会让“改描述”和“改代码”变成同一张表的同一次更新，审计也分不清。
 */
public interface FunctionLibraryPort {

  /** 全部函数（含停用的；管理端要能看到并重新打开）。 */
  List<FunctionDefinition> list();

  /** 按主键找。 */
  Optional<FunctionDefinition> find(UUID id);

  /** 按稳定标识找。 */
  Optional<FunctionDefinition> findByName(String name);

  /** 新建；重名由调用方先校验。 */
  FunctionDefinition create(
      String name,
      String displayName,
      String description,
      java.util.Map<String, Object> parameters,
      String code,
      int timeoutMs,
      boolean enabled);

  /** 按主键更新；不存在返回 empty。 */
  Optional<FunctionDefinition> update(
      UUID id,
      String name,
      String displayName,
      String description,
      java.util.Map<String, Object> parameters,
      String code,
      int timeoutMs,
      boolean enabled);

  /** 删除；返回是否命中。 */
  boolean delete(UUID id);
}
