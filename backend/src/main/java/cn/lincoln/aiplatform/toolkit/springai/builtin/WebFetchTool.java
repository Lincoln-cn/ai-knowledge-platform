package cn.lincoln.aiplatform.toolkit.springai.builtin;

import cn.lincoln.aiplatform.toolkit.springai.outbound.OutboundGuard;
import java.util.List;
import org.springaicommunity.agent.tools.SmartWebFetchTool;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * WebFetch（0.15.0 · A5）：在社区工具外面加一层出站白名单。
 *
 * <p>★ 为什么包一层而不是给社区工具传配置：{@code SmartWebFetchTool} 没有 host 过滤钩子。出站是"数据发给谁"的边界，
 * 不能只靠开关表达；白名单为空时一律拒绝（fail closed）。
 */
public class WebFetchTool {

  private static final System.Logger LOG = System.getLogger(WebFetchTool.class.getName());

  private final SmartWebFetchTool delegate;
  private final OutboundGuard guard;

  public WebFetchTool(SmartWebFetchTool delegate, List<String> allowlist) {
    this.delegate = delegate;
    this.guard = new OutboundGuard(allowlist);
  }

  @Tool(name = "WebFetch", description = "抓取一个网页并整理成 markdown；只允许访问出站白名单里的域名")
  public String webFetch(
      @ToolParam(description = "要抓取的 http/https URL") String url,
      @ToolParam(description = "想从页面里找什么；为空则整理全文", required = false) String prompt,
      ToolContext context)
      throws InterruptedException {
    checkAllowed(url);
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException("等待被中断");
    }
    String result = delegate.webFetch(url, prompt == null ? "" : prompt);
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException("等待被中断");
    }
    return result;
  }

  private void checkAllowed(String rawUrl) {
    try {
      guard.check(rawUrl);
    } catch (IllegalArgumentException e) {
      LOG.log(System.Logger.Level.WARNING, "WebFetch 拒绝出站：{0}", e.getMessage());
      throw e;
    }
  }
}
