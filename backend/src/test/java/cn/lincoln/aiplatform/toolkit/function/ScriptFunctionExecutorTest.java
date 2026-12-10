package cn.lincoln.aiplatform.toolkit.function;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ScriptFunctionExecutorTest {

  private static FunctionDefinition definition() {
    return new FunctionDefinition(
        UUID.randomUUID(),
        "extract_amount",
        "提取金额",
        "从一段文本里提取金额",
        Map.of("type", "object", "properties", Map.of("text", Map.of("type", "string"))),
        "import json,sys\nprint(json.load(sys.stdin)['text'])",
        10_000,
        true,
        java.time.Instant.now(),
        java.time.Instant.now());
  }

  @Test
  void toolNameIsPrefixedAndStable() {
    assertThat(definition().toolName()).isEqualTo("fn_extract_amount");
    assertThat(new ScriptFunctionExecutor(definition(), "python:3.12-alpine").name())
        .isEqualTo("fn_extract_amount");
  }

  @Test
  void dockerCommandHasNoWorkspaceMountAndNoNetwork() {
    List<String> command =
        ScriptFunctionExecutor.command(definition(), "python:3.12-alpine", "aip-fn-x");

    assertThat(command).containsSequence("--network", "none");
    assertThat(command).containsSequence("--read-only");
    assertThat(command).containsSequence("--user", "65534:65534");
    assertThat(command).containsSequence("--memory", "128m");
    assertThat(command).containsSequence("--pids-limit", "32");
    assertThat(command).contains("-i");
    // ★ 不能出现 -v / --volume：函数库读不到会话工作区
    assertThat(command).doesNotContain("-v", "--volume", "--mount");
    assertThat(command).contains("python", "-c");
  }
}
