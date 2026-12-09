package cn.lincoln.aiplatform.toolkit.springai.outbound;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

/**
 * 出站访问的统一守卫（0.18.0 · C5）。
 *
 * <p>三条判据，缺一不可：
 *
 * <ol>
 *   <li><strong>host 必须命中白名单</strong>（精确或 {@code *.example.com} 后缀）；白名单为空时一律拒绝。
 *   <li><strong>只允许 http/https、标准端口</strong>；不允许 userinfo、片段和非常规端口，避免把 URL 当跳板。
 *   <li><strong>解析后的每个地址都必须是公网地址</strong>：回环、私网、链路本地、组播、未指定地址一律拒绝。 这一条挡的是 {@code
 *       http://127.0.0.1}、{@code http://169.254.169.254} 这类 SSRF，而不只是“域名好不好看”。
 * </ol>
 *
 * <p>★ 残余风险：这里检查的是 URL 解析出来的地址，真正发起连接的 {@code SmartWebFetchTool} 会再次解析域名。 DNS rebinding
 * 仍可能在这两次解析之间换答案；彻底堵住要把“解析后的 IP”钉给 HTTP 客户端。当前实现至少保证 静态私网地址与元数据地址不会被放行，并在文档里写明这条残余。
 */
public final class OutboundGuard {

  private final List<String> allowlist;

  public OutboundGuard(List<String> allowlist) {
    this.allowlist =
        allowlist == null ? List.of() : allowlist.stream().map(OutboundGuard::normalize).toList();
  }

  /** 校验并返回规范化 URI；不允许时抛 {@link IllegalArgumentException}（工具层会把它变成失败结果）。 */
  public URI check(String rawUrl) {
    if (rawUrl == null || rawUrl.isBlank()) {
      throw new IllegalArgumentException("URL 不能为空");
    }
    URI uri;
    try {
      uri = URI.create(rawUrl.trim());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("URL 不合法：" + rawUrl, e);
    }
    if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
      throw new IllegalArgumentException("URL 不允许携带 userinfo 或片段：" + rawUrl);
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) {
      throw new IllegalArgumentException("只支持 http/https URL：" + rawUrl);
    }
    int port = uri.getPort() == -1 ? (scheme.equals("https") ? 443 : 80) : uri.getPort();
    if (port != 80 && port != 443) {
      throw new IllegalArgumentException("只允许 80/443 端口：" + rawUrl);
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw new IllegalArgumentException("URL 缺少 host：" + rawUrl);
    }
    String normalizedHost = normalize(host);
    if (allowlist.isEmpty()
        || allowlist.stream().noneMatch(entry -> matches(entry, normalizedHost))) {
      throw new IllegalArgumentException("域名不在出站白名单里：" + host);
    }
    assertPublicAddresses(normalizedHost);
    return uri;
  }

  private static void assertPublicAddresses(String host) {
    InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(host);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("域名无法解析：" + host, e);
    }
    if (addresses.length == 0) {
      throw new IllegalArgumentException("域名没有解析结果：" + host);
    }
    for (InetAddress address : addresses) {
      if (!isPublic(address)) {
        throw new IllegalArgumentException(
            "域名解析到非公网地址，拒绝出站：" + host + " -> " + address.getHostAddress());
      }
    }
  }

  static boolean isPublic(InetAddress address) {
    if (address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress()) {
      return false;
    }
    byte[] bytes = address.getAddress();
    if (bytes.length == 16) {
      // IPv6 ULA fc00::/7 与 IPv4-mapped（::ffff:x.x.x.x）都按非公网处理。
      int first = bytes[0] & 0xff;
      if ((first & 0xfe) == 0xfc) {
        return false;
      }
      boolean mapped = true;
      for (int i = 0; i < 10; i++) {
        if (bytes[i] != 0) {
          mapped = false;
          break;
        }
      }
      if (mapped && (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) {
        return false;
      }
    }
    return true;
  }

  static boolean matches(String entry, String host) {
    String value = normalize(entry);
    if (value.startsWith("*.")) {
      String suffix = value.substring(1); // ".example.com"
      return host.endsWith(suffix) && !host.equals(suffix.substring(1));
    }
    return host.equals(value);
  }

  private static String normalize(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }
}
