package cn.lincoln.aiplatform.toolkit;

import cn.lincoln.aiplatform.platform.model.ToolProvider.ToolSpec;

/**
 * 单个工具的执行者（{@code ToolProvider} 只回答"能声明哪些"，本接口回答"怎么跑"）。
 *
 * <p>★ <strong>为什么不是一个泛型 {@code ToolExecutor<T>}</strong>：工具之间的差异在"实参 schema" 与"结果如何变成一段文本"，不在 Java
 * 类型 —— 用泛型会强迫注册表按类型分桶，而模型给回来的实参永远是 JSON，运行时才知道该给谁。
 *
 * <p>★ <strong>{@link #invoke} 是同步的。</strong> 调用方在模型线程上等它，超时由执行器自己负责 （返回 {@link
 * InvocationResult.Status#TIMEOUT}，不抛异常）。理由：异步签名会把"超时"变成 {@code CompletableFuture.get(timeout)}
 * 的副作用，而"超时后到底该返回什么"要由工具自己回答 （有的工具超时后仍能给出部分结果）。先例：{@code ChatStreamPort.stream} 也是同步阻塞。
 *
 * @see ToolRegistry
 * @see InvocationRequest
 * @see InvocationResult
 */
public interface ToolExecutor {

  /**
   * 工具名。<strong>必须与 {@link #spec()} 的 {@code name()} 逐字相同</strong>。
   *
   * <p>★ 单独开一个方法而不是让注册表去 {@code spec().name()}：注册表要在"还没调和 schema"时就能建索引， 而 name
   * 是索引的键。两处给名字就要靠这条契约把它们对齐 —— {@code ToolRegistry} 的实现必须拿 {@code name()} 建索引，{@code spec().name()}
   * 只用于给模型声明。
   */
  String name();

  /** 给模型声明的形状（不含执行细节）。 */
  ToolSpec spec();

  /**
   * 跑一次。
   *
   * <p>★ <strong>不抛业务异常</strong>：失败也返回 {@link InvocationResult}（带 {@code FAILED}/{@code TIMEOUT}/
   * {@code CANCELLED}/{@code LAUNCH_FAILED}）。理由：异常会跳过"发 tool_result 事件"这一步， 前端就看不到这次调用失败了 ——
   * 只剩一个突然结束的流。
   *
   * <p>★ 实现必须<strong>幂等补偿</strong>：{@link #cancel} 之后仍可能被调到这里（竞态），此时应直接返回 {@code
   * CANCELLED}，不要再起一次执行。
   */
  InvocationResult invoke(InvocationRequest request);

  /**
   * 取消一次仍在跑的调用（<strong>幂等</strong>：对已结束、不存在的 id 都是 no-op）。
   *
   * <p>★ 取消<strong>不保证</strong>工具立刻停下（容器内的进程可能要等信号）；它保证的是"结果不再被当作成功"。 已经产出的产物仍然可下载（{@code D13}
   * 的停止语义）。
   */
  void cancel(String invocationId);
}
