package cn.lincoln.aiplatform.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.DataScope;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.toolkit.infrastructure.NoopToolRegistry;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 工具注册表的契约（半步 1 的骨架阶段只有 {@link NoopToolRegistry}）。
 *
 * <p>★ 这两条是<strong>读数</strong>，不是"实现细节的抄写"：它们钉住的是
 * <strong>"今天没有工具可调"这件事可以被证伪</strong>。将来接第一个真工具时，它们会红 —— 那一刻的处置是<em>改测试</em>（并同时补"每个可见 {@code
 * ToolSpec} 必有 executor"的断言）， 而不是把断言删掉。
 *
 * <p>★ 为什么用 {@code CONFIDENTIAL} 这种最高密级去调：如果连最高权限的人看到的都是空表， 那"空表"就不是权限过滤的结果，而是"确实没有工具"——
 * 两者混在一起的话，这条测试的绿说明不了任何事。
 */
class ToolRegistryContractTest {

  private final ToolRegistry registry = new NoopToolRegistry();

  /**
   * 骨架阶段没有可见工具：空表才意味着上游请求体里不会出现 tools 键（不是空数组）。
   *
   * <p>★ 方法名必须是 ASCII（{@code TestNamingConventionTest}）：中文的「为什么」写进本 javadoc。
   */
  @Test
  void noVisibleToolsToday() {
    assertThat(registry.visibleTools(UUID.randomUUID(), scopeOf(ClassificationLevel.CONFIDENTIAL)))
        .as("骨架阶段必须是空表：空表才意味着上游请求体里不会出现 tools 键（不是空数组）")
        .isEmpty();
  }

  /** 看不见的工具名解析不到 ⇒ null（上层映射 404，不是 403）。 */
  @Test
  void noToolNameResolvesToday() {
    assertThat(registry.resolve("calc", scopeOf(ClassificationLevel.CONFIDENTIAL)))
        .as("看不见 ⇒ null（上层映射 404，不是 403）")
        .isNull();
  }

  private static ScopeFilter scopeOf(ClassificationLevel level) {
    return new ScopeFilter(UUID.randomUUID(), DataScope.OWN, Set.of(), level, Set.of(), Set.of());
  }
}
