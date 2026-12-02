package cn.lincoln.aiplatform.platform.model;

/**
 * 模型发起的一次工具调用（半成品：只装"要调什么"，不含"结果如何"）。
 *
 * <p>★ 它是 {@code assistant} 那条消息的形状，不是工具本身：模型在回复里说"我要调 {@code id=call_1} 的 {@code calc}，参数是 {@code
 * {"expr":"17*23"}}"，工具执行时依据的正是这四个字段。
 *
 * <p>★ <strong>为什么 {@code arguments} 是字符串而不是已解析的对象</strong>：上游给的就是 JSON 文本 （{@code
 * tool_calls[].function.arguments}），解析失败的 JSON 也必须能被原样记录进审计摘要 —— 提前解析会让"参数不合法"这件事在解析那一刻就丢掉原始字节。
 *
 * <p>★ <strong>不在这里放 {@code result}</strong>：调用与结果分开，是因为流式契约里它们是两个事件 （{@code tool_call} 与 {@code
 * tool_result}），把它们塞进一个类型会让"只发出调用、还没结果"这个状态无法表达。
 *
 * @param id 上游给的调用 id（配对用；同一轮内唯一）
 * @param name 工具名（必须与 {@code ToolProvider.ToolSpec.name()} 逐字相同）
 * @param arguments 参数的 JSON 文本（原样保留，不在这一层解析）
 */
public record ToolCall(String id, String name, String arguments) {

  public ToolCall {
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("工具调用 id 不能为空 —— 它是对账 tool_call 与 tool_result 的唯一钥匙");
    }
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("工具名不能为空");
    }
    if (arguments == null) {
      throw new IllegalArgumentException("参数不能为 null —— 没有参数时上游给的是 \"{}\"，不是 null");
    }
  }
}
