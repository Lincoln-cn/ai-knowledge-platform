package cn.lincoln.aiplatform.toolkit.springai.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.domain.AuditAction;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** C5：WebSearch/Bash 与 WebFetch 共用一张白名单；拒绝必须留审计。 */
class OutboundToolGuardTest {

  private static final ToolExecutor OK =
      new ToolExecutor() {
        @Override
        public String name() {
          return "WebSearch";
        }

        @Override
        public ToolSpec spec() {
          return new ToolSpec("WebSearch", "搜索", Map.of());
        }

        @Override
        public InvocationResult invoke(InvocationRequest request) {
          return InvocationResult.succeeded("不该被调用", 1);
        }

        @Override
        public void cancel(String invocationId) {}
      };

  @Test
  void deniesWebSearchWhenAllowlistIsEmpty() {
    List<String> audited = new ArrayList<>();
    AuditLogPort audit = audit(audited);
    ToolExecutor guarded = OutboundToolGuard.wrap(OK, new OutboundGuard(List.of()), audit);

    InvocationResult result = guarded.invoke(request("WebSearch", Map.of("query", "x")));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.FAILED);
    assertThat(result.errorCode()).isEqualTo("OUTBOUND_DENIED");
    assertThat(audited).hasSize(1).contains("OUTBOUND");
  }

  @Test
  void deniesBashWithExplicitPrivateUrl() {
    ToolExecutor bash = executor("Bash");
    List<String> audited = new ArrayList<>();
    ToolExecutor guarded =
        OutboundToolGuard.wrap(bash, new OutboundGuard(List.of("example.com")), audit(audited));

    InvocationResult result =
        guarded.invoke(request("Bash", Map.of("command", "curl http://127.0.0.1:8080/admin")));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.FAILED);
    assertThat(result.errorCode()).isEqualTo("OUTBOUND_DENIED");
    assertThat(audited).hasSize(1);
  }

  @Test
  void deniesBashNetworkClientWithoutUrl() {
    ToolExecutor guarded =
        OutboundToolGuard.wrap(
            executor("Bash"), new OutboundGuard(List.of()), audit(new ArrayList<>()));

    InvocationResult result =
        guarded.invoke(request("Bash", Map.of("command", "curl https://evil.example")));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.FAILED);
    assertThat(result.errorCode()).isEqualTo("OUTBOUND_DENIED");
  }

  @Test
  void leavesNonNetworkCommandsAlone() {
    ToolExecutor guarded =
        OutboundToolGuard.wrap(
            executor("Bash"), new OutboundGuard(List.of()), audit(new ArrayList<>()));

    InvocationResult result = guarded.invoke(request("Bash", Map.of("command", "echo hi")));

    assertThat(result.status()).isEqualTo(InvocationResult.Status.SUCCEEDED);
  }

  private static ToolExecutor executor(String name) {
    return new ToolExecutor() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public ToolSpec spec() {
        return new ToolSpec(name, "测试", Map.of());
      }

      @Override
      public InvocationResult invoke(InvocationRequest request) {
        return InvocationResult.succeeded("ok", 1);
      }

      @Override
      public void cancel(String invocationId) {}
    };
  }

  private static InvocationRequest request(String tool, Map<String, Object> args) {
    return new InvocationRequest(
        "call-1", tool, args, UUID.randomUUID(), ClassificationLevel.PUBLIC, UUID.randomUUID());
  }

  private static AuditLogPort audit(List<String> seen) {
    return (action, type, id, actor, detail) -> {
      assertThat(action).isEqualTo(AuditAction.TOOL_INVOKE);
      assertThat(detail).containsEntry("outbound", "denied");
      seen.add("OUTBOUND");
    };
  }
}
