package cn.lincoln.aiplatform.toolkit.function;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 函数库管理入口（{@code 0.19.0} · C3）。
 *
 * <p>★ 只有 {@code system:manage} 能写：函数代码在平台侧执行，能改代码的人事实上能改“平台行为”。 绑定的写权限仍归 {@code
 * assistant:edit}，这里只管函数本身。
 */
@RestController
@RequestMapping("/api/v1/function-library")
@PreAuthorize("hasAuthority('system:manage')")
public class FunctionLibraryController {

  private final FunctionLibraryService service;

  public FunctionLibraryController(FunctionLibraryService service) {
    this.service = service;
  }

  @GetMapping
  public List<FunctionDefinition> list() {
    return service.list();
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @PreAuthorize("hasAuthority('system:manage')")
  public FunctionDefinition create(@Valid @RequestBody UpsertBody body) {
    return service.create(
        body.name(),
        body.displayName(),
        body.description(),
        body.parameters(),
        body.code(),
        body.timeoutMs(),
        body.enabled());
  }

  @PutMapping("/{id}")
  @PreAuthorize("hasAuthority('system:manage')")
  public FunctionDefinition update(@PathVariable UUID id, @Valid @RequestBody UpsertBody body) {
    return service.update(
        id,
        body.name(),
        body.displayName(),
        body.description(),
        body.parameters(),
        body.code(),
        body.timeoutMs(),
        body.enabled());
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @PreAuthorize("hasAuthority('system:manage')")
  public void delete(@PathVariable UUID id) {
    service.delete(id);
  }

  /** 新增/修改共用一份请求体：字段与 {@code tk_function} 一一对应。 */
  public record UpsertBody(
      @NotBlank @Size(max = 48) String name,
      @NotBlank @Size(max = 120) String displayName,
      @NotBlank @Size(max = 500) String description,
      @NotNull Map<String, Object> parameters,
      @NotBlank @Size(max = 65536) String code,
      @Min(1_000) @Max(30_000) int timeoutMs,
      boolean enabled) {}
}
