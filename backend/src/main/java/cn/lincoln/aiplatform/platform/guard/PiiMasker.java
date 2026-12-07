package cn.lincoln.aiplatform.platform.guard;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 出站正文的 PII 掩码（{@code #85} · 0.16.0）。
 *
 * <p>★ 位置：检索结果拼进提示词之前（{@code 13 §12.12} 选 A）。它<strong>只改发给上游的正文</strong>， 不改 {@code
 * SourceRef}、不改引用展示 —— 用户看到的仍是原文。
 *
 * <p>★ 只做<strong>结构化、强格式</strong>的四类：身份证、手机号、银行卡、邮箱。姓名/地址这类需要上下文的
 * 类型不在这里猜：误伤率没有读数之前，宁可只打标也不改正文（{@code 13 §12.10} 风险 1）。
 *
 * <p>★ 它不负责“发不发”。{@code #72} 的密级 × 供应商闸门是前置；本类只在“已经决定要发”之后处理内容。
 */
public final class PiiMasker {

  /** 命中的 PII 类型。 */
  public enum Kind {
    ID_CARD,
    PHONE,
    BANK_CARD,
    EMAIL
  }

  /** 一类命中的次数。 */
  public record Hit(Kind kind, int count) {}

  /** 掩码结果；{@code hits} 为空表示正文没有变化。 */
  public record Result(String text, List<Hit> hits) {
    public boolean changed() {
      return !hits.isEmpty();
    }
  }

  // ★ 顺序有讲究：先邮箱，再身份证，再银行卡，最后手机号。
  //   身份证 18 位若先被银行卡的 16–19 位吃掉，末尾 4 位就会错位；手机号 11 位又可能落在身份证内部。
  private static final Pattern EMAIL =
      Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
  private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");
  private static final Pattern BANK_CARD = Pattern.compile("(?<!\\d)\\d{16,19}(?!\\d)");
  private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");

  private PiiMasker() {}

  /** 对一段正文做掩码；{@code null}/空串原样返回。 */
  public static Result mask(String text) {
    if (text == null || text.isEmpty()) {
      return new Result(text == null ? "" : text, List.of());
    }
    Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
    String masked = replace(text, EMAIL, Kind.EMAIL, counts);
    masked = replace(masked, ID_CARD, Kind.ID_CARD, counts);
    masked = replace(masked, BANK_CARD, Kind.BANK_CARD, counts);
    masked = replace(masked, PHONE, Kind.PHONE, counts);
    List<Hit> hits = new ArrayList<>();
    for (Kind kind : Kind.values()) {
      int count = counts.getOrDefault(kind, 0);
      if (count > 0) {
        hits.add(new Hit(kind, count));
      }
    }
    return new Result(masked, List.copyOf(hits));
  }

  private static String replace(
      String text, Pattern pattern, Kind kind, Map<Kind, Integer> counts) {
    Matcher matcher = pattern.matcher(text);
    StringBuilder out = new StringBuilder(text.length());
    int last = 0;
    while (matcher.find()) {
      out.append(text, last, matcher.start());
      out.append(maskValue(kind, matcher.group()));
      last = matcher.end();
      counts.merge(kind, 1, Integer::sum);
    }
    if (last == 0) {
      return text;
    }
    out.append(text, last, text.length());
    return out.toString();
  }

  private static String maskValue(Kind kind, String value) {
    return switch (kind) {
      case EMAIL -> maskEmail(value);
      case ID_CARD -> keep(value, 3, 4);
      case BANK_CARD -> keep(value, 4, 4);
      case PHONE -> keep(value, 3, 4);
    };
  }

  private static String maskEmail(String value) {
    int at = value.indexOf('@');
    if (at <= 0) {
      return "***";
    }
    return value.charAt(0) + "***" + value.substring(at);
  }

  /** 保留前 {@code head} 位与后 {@code tail} 位，中间全部换成 {@code *}。 */
  private static String keep(String value, int head, int tail) {
    if (value.length() <= head + tail) {
      return "*".repeat(value.length());
    }
    return value.substring(0, head)
        + "*".repeat(value.length() - head - tail)
        + value.substring(value.length() - tail);
  }
}
