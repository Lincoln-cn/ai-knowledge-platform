package cn.lincoln.aiplatform.toolkit.function;

import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * 函数库的管理用例（{@code 0.19.0} · C3）。
 *
 * <p>★ 校验放在这里而不是 Controller：脚本正文、JSON Schema、超时上限都是“换一条入口也必须成立”的约束。 尤其是 {@code timeoutMs}
 * 的上限，它直接决定一个函数最多能占住工具线程多久。
 */
@Service
public class FunctionLibraryService {

  private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{1,47}");
  private static final int MAX_CODE_BYTES = 64 * 1024;
  private static final int MAX_SCHEMA_BYTES = 16 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper();

  private final FunctionLibraryPort port;

  public FunctionLibraryService(FunctionLibraryPort port) {
    this.port = port;
  }

  public List<FunctionDefinition> list() {
    return port.list();
  }

  public FunctionDefinition create(
      String name,
      String displayName,
      String description,
      Map<String, Object> parameters,
      String code,
      int timeoutMs,
      boolean enabled) {
    validate(name, displayName, description, parameters, code, timeoutMs);
    if (port.findByName(name).isPresent()) {
      throw new BusinessException(ErrorCode.CONFLICT, "函数标识已被占用：" + name, "换一个标识，或编辑已有函数");
    }
    return port.create(name, displayName, description, parameters, code, timeoutMs, enabled);
  }

  public FunctionDefinition update(
      UUID id,
      String name,
      String displayName,
      String description,
      Map<String, Object> parameters,
      String code,
      int timeoutMs,
      boolean enabled) {
    validate(name, displayName, description, parameters, code, timeoutMs);
    port.findByName(name)
        .filter(existing -> !existing.id().equals(id))
        .ifPresent(
            existing -> {
              throw new BusinessException(ErrorCode.CONFLICT, "函数标识已被占用：" + name);
            });
    return port.update(id, name, displayName, description, parameters, code, timeoutMs, enabled)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "函数不存在：" + id));
  }

  public void delete(UUID id) {
    if (!port.delete(id)) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "函数不存在：" + id);
    }
  }

  private static void validate(
      String name,
      String displayName,
      String description,
      Map<String, Object> parameters,
      String code,
      int timeoutMs) {
    if (name == null || !NAME.matcher(name).matches()) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "函数标识不合法", "使用小写字母开头，只含小写字母、数字、下划线，长度 2–48；模型看到的名字会自动加 fn_ 前缀");
    }
    if (displayName == null || displayName.isBlank() || displayName.length() > 120) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "显示名不能为空且不超过 120 字");
    }
    if (description == null || description.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "说明不能为空", "模型靠这句话判断什么时候调用函数");
    }
    if (parameters == null || !"object".equals(parameters.get("type"))) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "参数 Schema 的根类型必须是 object");
    }
    if (JSON.writeValueAsString(parameters).getBytes(java.nio.charset.StandardCharsets.UTF_8).length
        > MAX_SCHEMA_BYTES) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "参数 Schema 超过 16KB");
    }
    if (code == null || code.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "函数代码不能为空");
    }
    if (code.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_CODE_BYTES) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "函数代码超过 64KB");
    }
    if (timeoutMs < 1_000 || timeoutMs > 30_000) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "超时必须在 1–30 秒之间");
    }
  }
}
