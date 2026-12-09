package cn.lincoln.aiplatform.toolkit.springai.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class OutboundGuardTest {

  @Test
  void matchesExactAndWildcardSuffixOnly() {
    assertThat(OutboundGuard.matches("example.com", "example.com")).isTrue();
    assertThat(OutboundGuard.matches("*.example.com", "docs.example.com")).isTrue();
    assertThat(OutboundGuard.matches("*.example.com", "example.com")).isFalse();
    assertThat(OutboundGuard.matches("example.com", "evil-example.com")).isFalse();
  }

  @Test
  void refusesLoopbackEvenWhenItIsAllowlisted() {
    OutboundGuard guard = new OutboundGuard(List.of("127.0.0.1"));
    assertThatThrownBy(() -> guard.check("http://127.0.0.1/"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("非公网");
  }

  @Test
  void refusesCloudMetadataAddress() {
    OutboundGuard guard = new OutboundGuard(List.of("169.254.169.254"));
    assertThatThrownBy(() -> guard.check("http://169.254.169.254/latest/meta-data"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("非公网");
  }

  @Test
  void refusesNonStandardPorts() {
    OutboundGuard guard = new OutboundGuard(List.of("example.com"));
    assertThatThrownBy(() -> guard.check("http://example.com:8080/"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("80/443");
  }

  @Test
  void refusesUserInfoAndEmptyAllowlist() {
    assertThatThrownBy(
            () -> new OutboundGuard(List.of("example.com")).check("http://user:pass@example.com/"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("userinfo");
    assertThatThrownBy(() -> new OutboundGuard(List.of()).check("https://example.com/"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("白名单");
  }
}
