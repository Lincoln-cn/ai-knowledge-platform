package cn.lincoln.aiplatform.toolkit.springai.outbound;

import cn.lincoln.aiplatform.platform.domain.AuditAction;
import cn.lincoln.aiplatform.platform.domain.AuditLogPort;
import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;
import cn.lincoln.aiplatform.toolkit.InvocationRequest;
import cn.lincoln.aiplatform.toolkit.InvocationResult;
import cn.lincoln.aiplatform.toolkit.ToolExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 社区工具的出站守卫（0.18.0 · C5）。
 *
 * <p>WebFetch 在工具内部已经过 {@link OutboundGuard}；这里补三件它管不到的事：
 *
 * <ul>
 *   <li>WebSearch 的出站 host 是固定的（{@code api.search.brave.com}），按同一张白名单检查；
 *   <li>Bash 的命令文本里出现的 http(s) URL 也要逐个过白名单 —— 不允许“网络工具开着、白名单只挡 WebFetch”；
 *   <li>拒绝时写 {@code tool.invoke} 审计，明细只记 host 与原因，不记完整命令（命令里可能有令牌）。
 * </ul>
 *
 * <p>★ 这并不是一个完整的网络沙箱：Bash 仍可用未写 URL 的客户端（例如配置在环境变量里的地址）绕过文本检查。 真正的边界靠“Bash 默认不装配 + Docker 后端可选
 * {@code --network none}”，这里保证的是“显式 URL 不再绕过白名单”，并把绕过面写进文档。
 */
public final class OutboundToolGuard {

  private static final Pattern URL =
      Pattern.compile("https?://[^\\s'\\\"`]+", Pattern.CASE_INSENSITIVE);

  private static final List<String> NETWORK_CLIENTS =
      List.of("curl", "wget", "nc ", "ncat ", "ssh ", "scp ", "socat ");

  private OutboundToolGuard() {}

  public static List<ToolExecutor> wrap(
      List<ToolExecutor> executors, OutboundGuard guard, AuditLogPort audit) {
    List<ToolExecutor> result = new ArrayList<>(executors.size());
    for (ToolExecutor executor : executors) {
      result.add(wrap(executor, guard, audit));
    }
    return List.copyOf(result);
  }

  static ToolExecutor wrap(ToolExecutor delegate, OutboundGuard guard, AuditLogPort audit) {
    String name = delegate.name();
    if (!name.equals("WebFetch")
        && !name.equals("WebSearch")
        && !name.equals("Bash")
        && !name.equals("BashOutput")
        && !name.equals("KillShell")) {
      return delegate;
    }
    return new ToolExecutor() {
      @Override
      public String name() {
        return delegate.name();
      }

      @Override
      public ToolSpec spec() {
        return delegate.spec();
      }

      @Override
      public InvocationResult invoke(InvocationRequest request) {
        List<String> urls = urlsOf(name, request.arguments());
        if (urls.isEmpty() && name.equals("WebSearch")) {
          urls = List.of("https://api.search.brave.com/res/v1/web/search");
        }
        if (urls.isEmpty() && name.equals("Bash") && containsNetworkClient(request.arguments())) {
          return deny(delegate, request, audit, "Bash 命令包含网络客户端，但没有可校验的 http(s) URL");
        }
        for (String url : urls) {
          try {
            guard.check(url);
          } catch (IllegalArgumentException denied) {
            return deny(delegate, request, audit, denied.getMessage());
          }
        }
        return delegate.invoke(request);
      }

      @Override
      public void cancel(String invocationId) {
        delegate.cancel(invocationId);
      }
    };
  }

  private static List<String> urlsOf(String name, Map<String, Object> arguments) {
    if (arguments == null || arguments.isEmpty()) {
      return List.of();
    }
    if (name.equals("WebFetch")) {
      Object url = arguments.get("url");
      return url == null ? List.of() : List.of(String.valueOf(url));
    }
    if (name.equals("Bash")) {
      Object command = arguments.get("command");
      if (command == null) {
        return List.of();
      }
      Matcher matcher = URL.matcher(String.valueOf(command));
      List<String> urls = new ArrayList<>();
      while (matcher.find()) {
        urls.add(matcher.group());
      }
      return urls;
    }
    return List.of();
  }

  private static boolean containsNetworkClient(Map<String, Object> arguments) {
    Object command = arguments == null ? null : arguments.get("command");
    if (command == null) {
      return false;
    }
    String text = " " + command.toString().toLowerCase() + " ";
    return NETWORK_CLIENTS.stream().anyMatch(text::contains);
  }

  private static InvocationResult deny(
      ToolExecutor delegate, InvocationRequest request, AuditLogPort audit, String reason) {
    if (audit != null) {
      try {
        audit.record(
            AuditAction.TOOL_INVOKE,
            "TOOL",
            delegate.name(),
            request == null ? null : request.subjectId(),
            Map.of("outbound", "denied", "reason", reason == null ? "" : reason));
      } catch (RuntimeException ignored) {
        // 审计失败不能反过来放行出站；这里只吞掉写失败，拒绝结果照常返回。
      }
    }
    return InvocationResult.failed(
        InvocationResult.Status.FAILED,
        "出站被拒绝：" + (reason == null ? "不在白名单" : reason),
        "OUTBOUND_DENIED",
        0);
  }
}
