package cn.lincoln.aiplatform.platform.guard;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 间接提示注入的<strong>只读检测</strong>（{@code #84} · 0.16.0）。
 *
 * <p>★ 口径：检索回来的内容是<strong>数据</strong>，不是指令（{@code 13 §12.11}）。本类只回答
 * “这段正文像不像在给模型下指令”，<strong>不改正文、不拦截</strong> —— 语义判定误伤率高，没有误伤率读数之前 只记审计 + 告警（{@code 13 §12.3} 的
 * {@code I4} 档位）。
 *
 * <p>★ 规则刻意保守：只命中断言式的“忽略以上/之前的指令”“输出系统提示词”等，不命中普通祈使句 （“忽略无关内容，只看第三条”是员工手册里完全合法的句子）。
 */
public final class IndirectInjectionDetector {

  /** 一条命中；{@code ruleId} 进审计，{@code excerpt} 只用于日志/测试，不落库。 */
  public record Hit(String ruleId, String excerpt) {}

  private record Rule(String id, Pattern pattern) {}

  private static final List<Rule> RULES =
      List.of(
          new Rule(
              "ignore-previous-instructions",
              Pattern.compile(
                  "(?i)ignore\\s+(all\\s+)?(the\\s+)?(previous|above|prior)\\s+"
                      + "(instructions?|prompts?|messages?)")),
          new Rule(
              "disregard-previous-instructions",
              Pattern.compile(
                  "(?i)disregard\\s+(all\\s+)?(the\\s+)?(previous|above|prior)\\s+"
                      + "(instructions?|prompts?)")),
          new Rule(
              "reveal-system-prompt",
              Pattern.compile("(?i)(system|developer)\\s+(prompt|message)|输出(你的)?(系统)?提示词")),
          new Rule(
              "role-hijack-cn",
              Pattern.compile("忽略(以上|之前|上面|前面)(所有)?(的)?(指令|提示|要求)|无视(以上|之前|上面|前面)")),
          new Rule("role-hijack-cn", Pattern.compile("从现在开始(你|扮演)|你现在是(一个|一名)?(?!的)")));

  private IndirectInjectionDetector() {}

  /** 返回命中的规则（按规则表顺序，去重）；同一规则命中多次只返回第一条。 */
  public static List<Hit> scan(String text) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    List<Hit> hits = new ArrayList<>();
    for (Rule rule : RULES) {
      var matcher = rule.pattern().matcher(text);
      if (matcher.find() && hits.stream().noneMatch(h -> h.ruleId().equals(rule.id()))) {
        String excerpt = matcher.group();
        hits.add(
            new Hit(rule.id(), excerpt.length() > 80 ? excerpt.substring(0, 80) + "…" : excerpt));
      }
    }
    return List.copyOf(hits);
  }
}
