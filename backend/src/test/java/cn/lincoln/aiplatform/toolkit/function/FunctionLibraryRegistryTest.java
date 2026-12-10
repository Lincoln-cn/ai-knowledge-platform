package cn.lincoln.aiplatform.toolkit.function;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class FunctionLibraryRegistryTest {

  @Test
  void enabledFunctionsBecomeToolsWithoutTouchingToolLoop() {
    FunctionDefinition on = row("amount", "提取金额", true);
    FunctionDefinition off = row("secret", "停用的函数", false);
    FunctionLibraryRegistry registry =
        new FunctionLibraryRegistry(new Port(List.of(on, off)), "python:3.12-alpine");

    List<ToolExecutor> enabled = registry.enabled();
    assertThat(enabled).extracting(ToolExecutor::name).containsExactly("fn_amount");
    assertThat(registry.find("fn_amount")).isNotNull();
    assertThat(registry.find("fn_secret")).isNull();
    assertThat(registry.find("echo")).isNull();
  }

  private static FunctionDefinition row(String name, String display, boolean enabled) {
    return new FunctionDefinition(
        UUID.randomUUID(),
        name,
        display,
        "说明",
        Map.of("type", "object", "properties", Map.of()),
        "print('ok')",
        1000,
        enabled,
        Instant.now(),
        Instant.now());
  }

  private record Port(List<FunctionDefinition> rows) implements FunctionLibraryPort {
    @Override
    public List<FunctionDefinition> list() {
      return rows;
    }

    @Override
    public Optional<FunctionDefinition> find(UUID id) {
      return rows.stream().filter(row -> row.id().equals(id)).findFirst();
    }

    @Override
    public Optional<FunctionDefinition> findByName(String name) {
      return rows.stream().filter(row -> row.name().equals(name)).findFirst();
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
