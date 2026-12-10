package cn.lincoln.aiplatform.toolkit.function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class FunctionLibraryServiceTest {

  private static final Map<String, Object> SCHEMA =
      Map.of("type", "object", "properties", Map.of());

  @Test
  void rejectsBadNameAndTimeoutAndNonObjectSchema() {
    FunctionLibraryService service = new FunctionLibraryService(new MemoryPort());

    assertThatThrownBy(() -> service.create("Bad-Name", "显示", "说明", SCHEMA, "print(1)", 1000, true))
        .isInstanceOf(BusinessException.class)
        .extracting("code")
        .isEqualTo(ErrorCode.BAD_REQUEST);

    assertThatThrownBy(
            () -> service.create("ok_name", "显示", "说明", SCHEMA, "print(1)", 30_001, true))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("超时");

    assertThatThrownBy(
            () ->
                service.create(
                    "ok_name", "显示", "说明", Map.of("type", "array"), "print(1)", 1000, true))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("object");
  }

  @Test
  void duplicateNameIsConflictAndValidCreateSucceeds() {
    MemoryPort port = new MemoryPort();
    FunctionLibraryService service = new FunctionLibraryService(port);

    FunctionDefinition created =
        service.create("extract_amount", "提取金额", "从文本里取金额", SCHEMA, "print(1)", 5000, true);
    assertThat(created.toolName()).isEqualTo("fn_extract_amount");

    assertThatThrownBy(
            () -> service.create("extract_amount", "另一个", "说明", SCHEMA, "print(2)", 5000, true))
        .isInstanceOf(BusinessException.class)
        .extracting("code")
        .isEqualTo(ErrorCode.CONFLICT);
  }

  /** 内存端口：本测试只关心校验分支，不需要数据库。 */
  private static final class MemoryPort implements FunctionLibraryPort {
    private final Map<UUID, FunctionDefinition> rows = new LinkedHashMap<>();

    @Override
    public List<FunctionDefinition> list() {
      return new ArrayList<>(rows.values());
    }

    @Override
    public Optional<FunctionDefinition> find(UUID id) {
      return Optional.ofNullable(rows.get(id));
    }

    @Override
    public Optional<FunctionDefinition> findByName(String name) {
      return rows.values().stream().filter(row -> row.name().equals(name)).findFirst();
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
      FunctionDefinition row =
          new FunctionDefinition(
              UUID.randomUUID(),
              name,
              displayName,
              description,
              parameters,
              code,
              timeoutMs,
              enabled,
              Instant.now(),
              Instant.now());
      rows.put(row.id(), row);
      return row;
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
      if (!rows.containsKey(id)) {
        return Optional.empty();
      }
      FunctionDefinition row =
          new FunctionDefinition(
              id,
              name,
              displayName,
              description,
              parameters,
              code,
              timeoutMs,
              enabled,
              rows.get(id).createdAt(),
              Instant.now());
      rows.put(id, row);
      return Optional.of(row);
    }

    @Override
    public boolean delete(UUID id) {
      return rows.remove(id) != null;
    }
  }
}
