package cn.lincoln.aiplatform.platform.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link PiiMasker} 的判据测试（{@code #85} · 0.16.0）。 */
class PiiMaskerTest {

  @Test
  void masksIdCardKeepingFirstThreeAndLastFour() {
    var result = PiiMasker.mask("身份证 110101199001011234 已登记");

    assertEquals("身份证 110***********1234 已登记", result.text());
    assertTrue(result.changed());
    assertEquals(List.of(new PiiMasker.Hit(PiiMasker.Kind.ID_CARD, 1)), result.hits());
  }

  @Test
  void masksPhoneAndBankCard() {
    var result = PiiMasker.mask("手机 13800138000，卡号 6222020200112233445，请联系");

    assertTrue(result.text().contains("138****8000"));
    assertTrue(result.text().contains("6222***********3445"));
    assertFalse(result.text().contains("13800138000"));
    assertFalse(result.text().contains("6222020200112233445"));
  }

  @Test
  void masksEmailKeepingDomain() {
    var result = PiiMasker.mask("联系 zhang.san@example.com 获取附件");

    assertEquals("联系 z***@example.com 获取附件", result.text());
    assertEquals(List.of(new PiiMasker.Hit(PiiMasker.Kind.EMAIL, 1)), result.hits());
  }

  @Test
  void leavesOrdinaryTextUntouched() {
    var result = PiiMasker.mask("员工手册第三条：请假需提前一天申请。");

    assertEquals("员工手册第三条：请假需提前一天申请。", result.text());
    assertFalse(result.changed());
    assertTrue(result.hits().isEmpty());
  }

  @Test
  void masksMultipleOccurrencesOfSameKind() {
    var result = PiiMasker.mask("13800138000、13900139000");

    assertEquals("138****8000、139****9000", result.text());
    assertEquals(List.of(new PiiMasker.Hit(PiiMasker.Kind.PHONE, 2)), result.hits());
  }
}
