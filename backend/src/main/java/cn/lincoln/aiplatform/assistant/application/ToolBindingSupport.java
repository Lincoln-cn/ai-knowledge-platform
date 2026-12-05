package cn.lincoln.aiplatform.assistant.application;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.toolkit.ToolBundlePort;
import cn.lincoln.aiplatform.toolkit.ToolCatalogPort;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 工具绑定的公共解析（{@code 0.13.2}）。
 *
 * <p>应用与提示词共用同一套口径：直接勾选的工具名与所选工具包展开出的工具名取并集，逐个核对"存在且启用"， 再交给调用方落库。包只是编辑期的便利，任何权限判定都不看包。
 *
 * <p>★ 工具包不存在也在这里拦成 400：{@code as_assistant_bundle} / {@code as_prompt_bundle} 对包有外键， 直接插会让数据库抛成
 * 500，用户看到的只是一句"保存失败"。
 */
@Component
public class ToolBindingSupport {

  private final ToolCatalogPort catalog;
  private final ToolBundlePort bundlePort;

  public ToolBindingSupport(ToolCatalogPort catalog, ToolBundlePort bundlePort) {
    this.catalog = catalog;
    this.bundlePort = bundlePort;
  }

  /**
   * 解析并校验一次全量选择。
   *
   * @param codes 直接勾选的工具名
   * @param bundleIds 整包选择的包 id（包内工具会与 codes 取并集）
   */
  public Resolution resolve(Collection<String> codes, Collection<UUID> bundleIds) {
    List<UUID> wantedBundles =
        bundleIds == null
            ? List.of()
            : bundleIds.stream().filter(x -> x != null).distinct().toList();
    Set<UUID> existing = bundlePort.existing(wantedBundles);
    List<UUID> missing = wantedBundles.stream().filter(id -> !existing.contains(id)).toList();
    if (!missing.isEmpty()) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST,
          "这些工具包不存在：" + String.join("、", missing.stream().map(UUID::toString).toList()),
          "刷新工具包列表后重试");
    }

    Set<String> wantedSet = new LinkedHashSet<>();
    if (codes != null) {
      codes.stream()
          .filter(c -> c != null && !c.isBlank())
          .map(String::trim)
          .forEach(wantedSet::add);
    }
    wantedSet.addAll(bundlePort.expand(wantedBundles));

    Set<String> enabled =
        catalog.entries().stream()
            .filter(ToolCatalogPort.ToolEntry::enabled)
            .map(ToolCatalogPort.ToolEntry::code)
            .collect(java.util.stream.Collectors.toSet());
    List<String> unknown = wantedSet.stream().filter(c -> !enabled.contains(c)).toList();
    if (!unknown.isEmpty()) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "这些工具不存在或已停用：" + String.join("、", unknown), "刷新工具列表后重试");
    }
    return new Resolution(List.copyOf(wantedSet), wantedBundles);
  }

  /**
   * 一次选择解析后的结果。
   *
   * @param toolCodes 展开后的单个工具名（已去重、已校验）
   * @param bundleIds 选中的包（用于回显与引用计数）
   */
  public record Resolution(List<String> toolCodes, List<UUID> bundleIds) {}
}
