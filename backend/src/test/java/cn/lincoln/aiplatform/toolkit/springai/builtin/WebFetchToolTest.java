package cn.lincoln.aiplatform.toolkit.springai.builtin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class WebFetchToolTest {

  @Test
  void matchesExactHostAndWildcardSuffixOnly() {
    assertThat(WebFetchTool.matches("example.com", "example.com")).isTrue();
    assertThat(WebFetchTool.matches("*.example.com", "docs.example.com")).isTrue();
    assertThat(WebFetchTool.matches("*.example.com", "example.com")).isFalse();
    assertThat(WebFetchTool.matches("example.com", "evil-example.com")).isFalse();
  }

  @Test
  void refusesAHostOutsideTheAllowlistBeforeCallingTheDelegate() {
    WebFetchTool tool = new WebFetchTool(null, List.of("docs.example.com"));
    assertThatThrownBy(() -> tool.webFetch("https://evil.example.net/a", "", null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("不在出站白名单");
  }

  @Test
  void refusesNonHttpSchemes() {
    WebFetchTool tool = new WebFetchTool(null, List.of("example.com"));
    assertThatThrownBy(() -> tool.webFetch("file:///etc/passwd", "", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("http/https");
  }
}
