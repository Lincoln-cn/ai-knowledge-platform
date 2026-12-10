package cn.lincoln.aiplatform.toolkit.function;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * 函数库的一条记录（{@code 0.19.0} · C3）。
 *
 * <p>★ {@code name} 是稳定标识，模型看到的是 {@code fn_<name>}：这样函数库与内置工具、社区工具共处一个 {@code ToolRegistry}
 * 时不会撞名，也能从审计里一眼看出“这是用户脚本”。改显示名不影响已有绑定。
 *
 * <p>★ 没有 workspace 字段是刻意的：函数不能读会话工作区（见 {@code docs/ROADMAP.md §11.59}）。 入参走 stdin，出参走
 * stdout；文件与网络都不在能力面里。
 *
 * @param id 主键
 * @param name 稳定标识（{@code [a-z][a-z0-9_]{1,47}}）
 * @param displayName 管理端显示名
 * @param description 给模型看的一句话说明
 * @param parameters 给模型看的 JSON Schema（根必须是 object）
 * @param code Python 3.12 源码
 * @param timeoutMs 单次执行硬上限（1–30 秒）
 * @param enabled 是否允许注册表放出
 * @param createdAt 创建时间
 * @param updatedAt 最后修改时间
 */
public record FunctionDefinition(
    UUID id,
    String name,
    String displayName,
    String description,
    Map<String, Object> parameters,
    String code,
    int timeoutMs,
    boolean enabled,
    Instant createdAt,
    Instant updatedAt) {

  /** 模型看到的工具名。 */
  public String toolName() {
    return "fn_" + name;
  }
}
