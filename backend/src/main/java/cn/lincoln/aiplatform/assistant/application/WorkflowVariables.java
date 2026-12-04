package cn.lincoln.aiplatform.assistant.application;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 画布文本里的 {@code ${变量}} 替换。
 *
 * <p>★ 之前没有这一层：{@code REPLY_NODE} 把配置的 {@code content} <strong>原样</strong>写进 {@code reply}， 于是画布上写
 * {@code ${form_data.name}} 的流程，用户拿到的是这串占位符本身 —— 而界面看起来"配置好了"。
 *
 * <p>解析顺序（一条占位符）：
 *
 * <ol>
 *   <li>整键直读：{@code ${query}} ⇒ {@code state.read("query")}；
 *   <li>点号形式：{@code ${form_data.name}} ⇒ 先读平铺键 {@code form_data_name}（续跑写表单时落的就是它）， 再读 {@code
 *       form_data} 的 JSON 按字段取名；
 *   <li>都没有 ⇒ <strong>保留原样</strong>。★ 不替换成空串：那样"配错了变量"与"变量确实是空"读数一样， 用户只能看到一个莫名其妙的空白回复。
 * </ol>
 */
final class WorkflowVariables {

  /** {@code ${...}}：中间不许再出现花括号，避免把跨段文本吞进来。 */
  private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^{}]+)}");

  private static final ObjectMapper JSON = new ObjectMapper();

  private WorkflowVariables() {}

  /** 替换模板里的全部占位符；未命中的保持原样。 */
  static String render(String template, FlowState state) {
    if (template == null || template.isEmpty() || state == null) {
      return template;
    }
    return PLACEHOLDER
        .matcher(template)
        .replaceAll(
            match -> {
              String key = match.group(1).trim();
              String value = resolve(key, state);
              // quoteReplacement：值里可能有 $ 或 \（JSON 里很常见），不转义会让 replaceAll 抛异常
              return Matcher.quoteReplacement(value == null ? match.group() : value);
            });
  }

  /**
   * 解析一个占位符键；解析不到返回 {@code null}（由调用方决定是保留还是报错）。
   *
   * @param key 占位符里的原文（已 trim）
   * @param state 当前流程状态
   */
  static String resolve(String key, FlowState state) {
    if (key.isEmpty()) {
      return null;
    }
    String direct = state.read(key);
    if (direct != null) {
      return direct;
    }
    int dot = key.indexOf('.');
    if (dot <= 0 || dot == key.length() - 1) {
      return null;
    }
    String head = key.substring(0, dot);
    String tail = key.substring(dot + 1);
    String flat = state.read(head + "_" + tail);
    if (flat != null) {
      return flat;
    }
    String json = state.read(head);
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      JsonNode root = JSON.readTree(json);
      if (root == null || !root.isObject() || !root.has(tail)) {
        return null;
      }
      JsonNode field = root.get(tail);
      return field == null || field.isNull() ? null : field.asString();
    } catch (RuntimeException e) {
      // 不是 JSON（用户填的整段文本）⇒ 点号形式解析不了，交给调用方保留原样
      return null;
    }
  }
}
