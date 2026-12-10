package cn.lincoln.aiplatform.toolkit.function;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.toolkit.ToolCatalogPort;
import cn.lincoln.aiplatform.toolkit.infrastructure.DevToolRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DevToolRegistryFunctionTest {

  @Test
  void functionToolsAreVisibleAndResolvableEvenWhenCatalogDoesNotKnowThem() {
    FunctionDefinition definition =
        new FunctionDefinition(
            UUID.randomUUID(),
            "extract_amount",
            "提取金额",
            "从文本里取金额",
            Map.of("type", "object", "properties", Map.of()),
            "print('ok')",
            1000,
            true,
            Instant.now(),
            Instant.now());
    FunctionLibraryRegistry functions =
        new FunctionLibraryRegistry(new SinglePort(definition), "python:3.12-alpine");

    DevToolRegistry registry = new DevToolRegistry(null, null);
    registry.setFunctions(functions);
    registry.setCatalog(new EmptyCatalog());

    ScopeFilter scope = ScopeFilter.nobody();
    // tk_tool 没登记任何内置工具 ⇒ 内置全被过滤；函数库不受 tk_tool 影响，仍然出现。
    assertThat(registry.visibleTools(null, scope))
        .extracting(spec -> spec.name())
        .containsExactly("fn_extract_amount");
    assertThat(registry.resolve("fn_extract_amount", scope)).isNotNull();
    assertThat(registry.resolve("echo", scope)).isNull();
  }

  private record EmptyCatalog() implements ToolCatalogPort {
    @Override
    public List<ToolEntry> entries() {
      return List.of();
    }

    @Override
    public boolean setEnabled(String code, boolean enabled) {
      return false;
    }
  }

  private record SinglePort(FunctionDefinition row) implements FunctionLibraryPort {
    @Override
    public List<FunctionDefinition> list() {
      return List.of(row);
    }

    @Override
    public Optional<FunctionDefinition> find(UUID id) {
      return Optional.of(row);
    }

    @Override
    public Optional<FunctionDefinition> findByName(String name) {
      return row.name().equals(name) ? Optional.of(row) : Optional.empty();
    }

    @Override
    public FunctionDefinition create(
        String name,
        String displayName,
        String description,
        Map<String, Object> parameters,
        String code,
        int timeoutMs,
        boolean enabled) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<FunctionDefinition> update(
        UUID id,
        String name,
        String displayName,
        String description,
        Map<String, Object> parameters,
        String code,
        int timeoutMs,
        boolean enabled) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean delete(UUID id) {
      throw new UnsupportedOperationException();
    }
  }
}
