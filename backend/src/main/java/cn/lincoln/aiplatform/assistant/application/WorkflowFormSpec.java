package cn.lincoln.aiplatform.assistant.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 表单节点在「暂停」那一刻要交给页面的字段说明。
 *
 * <p>★ 为什么单独抽出来：试用面板与真实对话拿到的是同一份暂停快照，两边各解析一遍 {@code formFields} 的话， 字段名/必填/选项迟早分叉 ——
 * 而分叉的表现是「试用能填、对话里少一个字段」这种不会报错的静默差异。
 *
 * <p>★ 只做展示与收集，不做校验：校验仍在恢复端点（那里才知道用户实际提交了什么）。
 */
public record WorkflowFormSpec(
    String nodeId, String contentType, boolean asResult, List<Field> fields) {

  /** 一个字段。{@code type} 取前端已经认识的 text / textarea / number / select / date。 */
  public record Field(
      String key,
      String label,
      String type,
      boolean required,
      String placeholder,
      List<String> options) {}

  /** 从节点配置里读；形状不对时返回空字段表，不抛 —— 表单节点允许只做「一段说明 + 确认」。 */
  public static WorkflowFormSpec of(WorkflowCompiler.PlanStep step) {
    if (step == null) {
      return new WorkflowFormSpec(null, "table", false, List.of());
    }
    Map<String, Object> config = step.config() == null ? Map.of() : step.config();
    List<Field> fields = new ArrayList<>();
    Object raw = config.get(WorkflowNodeKeys.Config.FORM_FIELDS);
    if (raw instanceof List<?> list) {
      for (Object item : list) {
        if (!(item instanceof Map<?, ?> map)) {
          continue;
        }
        String key = text(map.get("key"));
        if (key == null) {
          continue;
        }
        String label = text(map.get("label"));
        fields.add(
            new Field(
                key,
                label == null ? key : label,
                text(map.get("type")) == null ? "text" : text(map.get("type")),
                Boolean.TRUE.equals(map.get("required")),
                text(map.get("placeholder")),
                options(map.get("options"))));
      }
    }
    // ★ QUESTION_NODE 的契约里没有 formFields：它问的是「一句话」，不是一张表。
    //   早期画布把它当普通表单节点生成，于是暂停时字段列表为空 —— 用户只能点「提交并继续」，
    //   交回一个 {}，下游读 query 拿到整串 JSON 或空串。这里补一个与 answerKey 同名的 query 字段。
    String format = text(config.get(WorkflowNodeKeys.Config.CONTENT_FORMAT));
    if ("QUESTION_NODE".equals(step.type()) && fields.isEmpty()) {
      String prompt = text(config.get(WorkflowNodeKeys.Config.REWRITE_PROMPT));
      fields.add(new Field("query", "你的回答", "textarea", true, "请输入补充内容", List.of()));
      if (format == null || format.isBlank()) {
        format = prompt == null || prompt.isBlank() ? "请补充你的问题。" : prompt;
      }
    }
    return new WorkflowFormSpec(
        step.nodeId(),
        format == null ? "table" : format,
        Boolean.TRUE.equals(config.get(WorkflowNodeKeys.Config.AS_RESULT)),
        List.copyOf(fields));
  }

  private static String text(Object value) {
    if (value == null) {
      return null;
    }
    String text = String.valueOf(value).trim();
    return text.isEmpty() ? null : text;
  }

  private static List<String> options(Object value) {
    if (!(value instanceof List<?> list)) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (Object item : list) {
      String text = text(item);
      if (text != null) {
        out.add(text);
      }
    }
    return List.copyOf(out);
  }
}
