package cn.lincoln.aiplatform.toolkit.springai.builtin;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class WebFetchToolTest {

  @Test
  void refusesAHostOutsideTheAllowlistBeforeCallingTheDelegate() {
    WebFetchTool tool = new WebFetchTool(null, List.of("docs.example.com"));
    assertThatThrownBy(() -> tool.webFetch("https://evil.example.net/a", "", null))
        .isInstanceOf(IllegalArgumentException.class)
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
