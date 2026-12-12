package cn.lincoln.aiplatform.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.DataScope;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.toolkit.infrastructure.DevToolRegistry;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 工具级权限（{@code 06 §11} 判据④ / Issue #402）。
 *
 * <p>★ 要钉住的是<strong>“看不见”与“调不到”是同一把尺</strong>：只在 {@code visibleTools} 过滤、{@code resolve} 放行，会留下“模型
 * 看不到但可以猜名字调”的洞。两条测试各守一侧。
 */
class ToolPermissionTest {

  private final DevToolRegistry registry = new DevToolRegistry(null, null);

  @Test
  void toolWithPermissionCodeIsHiddenWithoutIt() {
    registry.setCatalog(catalog("echo", "tool:echo:run"));

    assertThat(registry.visibleTools(UUID.randomUUID(), scope(Set.of())))
        .as("没有 tool:echo:run 时 echo 不应出现在 tools 请求体里")
        .noneMatch(spec -> spec.name().equals("echo"))
        .as("同样没有权限时 slow / python 也不该冒出来")
        .isEmpty();

    assertThat(registry.resolve("echo", scope(Set.of()))).as("看不见的名字必须解析不到").isNull();
  }

  @Test
  void toolWithPermissionCodeIsVisibleAndResolvableWithIt() {
    registry.setCatalog(catalog("echo", "tool:echo:run"));

    ScopeFilter scope = scope(Set.of("tool:echo:run"));
    assertThat(registry.visibleTools(UUID.randomUUID(), scope))
        .extracting(spec -> spec.name())
        .containsExactly("echo");
    assertThat(registry.resolve("echo", scope)).as("权限点对上才允许执行").isNotNull();
  }

  @Test
  void blankPermissionCodeStaysOpenForBackwardCompatibility() {
    registry.setCatalog(catalog("echo", null));

    ScopeFilter scope = scope(Set.of());
    assertThat(registry.visibleTools(UUID.randomUUID(), scope))
        .extracting(spec -> spec.name())
        .containsExactly("echo");
    assertThat(registry.resolve("echo", scope)).as("空白权限点 = 不锁，既有工具不因升级消失").isNotNull();
  }

  private static ToolCatalogPort catalog(String code, String permissionCode) {
    return new ToolCatalogPort() {
      @Override
      public List<ToolEntry> entries() {
        return List.of(
            new ToolEntry(UUID.randomUUID(), code, code, code + " 工具", true, permissionCode));
      }

      @Override
      public boolean setEnabled(String ignored, boolean enabled) {
        return false;
      }
    };
  }

  private static ScopeFilter scope(Set<String> permissions) {
    return new ScopeFilter(
        UUID.randomUUID(),
        DataScope.OWN,
        Set.of("ADMIN"),
        ClassificationLevel.CONFIDENTIAL,
        Set.of(),
        Set.of(),
        permissions);
  }
}
