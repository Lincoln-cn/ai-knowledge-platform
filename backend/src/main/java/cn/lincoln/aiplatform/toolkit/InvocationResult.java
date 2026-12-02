package cn.lincoln.aiplatform.toolkit;

import java.util.List;

/**
 * 一次工具调用的结果（只装"跑完是什么状态"，不装"它是谁"）。
 *
 * <p>★ 五态而不是两态：{@link Status#TIMEOUT} 与 {@link Status#CANCELLED} 如果被压进 {@link Status#FAILED}，
 * 前端就只能显示"失败了"，而用户明明看到自己按了停止 —— 这两种"没成功"的处置完全不同 （前者可能重试、后者不该重试）。{@link Status#LAUNCH_FAILED}
 * 同理：容器根本起不来，重试也没用， 它是配置问题不是工具问题。
 *
 * <p>★ {@code text} 只放<strong>给模型看的那一小段</strong>（工具的标准输出摘要）。原始 stdout/stderr 不在这里 ——
 * 它们进审计摘要，不进会话历史（{@code D15}：产物只认挂载目录里的文件）。
 *
 * <p>★ {@code artifacts} 是<strong>产物文件的内容</strong>（不是路径）：容器 {@code --rm}，工作目录在 {@code invoke}
 * 返回时就被删了 —— 上一层拿到路径也读不到东西（见 {@link Artifact} 的注释）。
 *
 * @param status 终态
 * @param text 可交给模型的结果文本（失败时为可读错误，可为空）
 * @param errorCode 机器可读的错误码（成功时为 {@code null}；失败时必须有，否则前端只能显示一句散文）
 * @param durationMs 从开始执行到出结果的毫秒数（超时也是真实耗时，不要填成 0）
 * @param artifacts 这次调用产出的文件（没有就空列表，不是 {@code null}）
 */
public record InvocationResult(
    Status status, String text, String errorCode, long durationMs, List<Artifact> artifacts) {

  /** 工具调用的终态。 */
  public enum Status {
    /** 跑完了，且正常返回。 */
    SUCCEEDED,
    /** 跑完了，但失败了（参数错、退出码非 0、工具自己报错）。 */
    FAILED,
    /** 超过时间预算被终止（★ 不是异常 —— 调用方要能区分"它挂了"与"我们不等了"）。 */
    TIMEOUT,
    /** 被用户/上游取消（★ 停止按钮的语义，已产出的产物仍可下载）。 */
    CANCELLED,
    /** 执行环境根本没起来（容器起不来、镜像缺失）—— 重试没用的那一类。 */
    LAUNCH_FAILED
  }

  /** 兼容四参调用（没有产物）。 */
  public InvocationResult(Status status, String text, String errorCode, long durationMs) {
    this(status, text, errorCode, durationMs, List.of());
  }

  public InvocationResult {
    if (status == null) {
      throw new IllegalArgumentException("status 不能为空 —— '不知道跑成什么样'不该被当成成功");
    }
    if (durationMs < 0) {
      throw new IllegalArgumentException("durationMs 不能为负：" + durationMs);
    }
    if (status != Status.SUCCEEDED && errorCode == null) {
      throw new IllegalArgumentException("失败路径必须有 errorCode —— 否则前端只能显示一句散文，用户没法区分'重试有用'与'重试没用'");
    }
    artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
  }

  /** 成功的最小形状（没有产物）。 */
  public static InvocationResult succeeded(String text, long durationMs) {
    return new InvocationResult(Status.SUCCEEDED, text, null, durationMs, List.of());
  }

  /** 成功且带产物。 */
  public static InvocationResult succeeded(String text, List<Artifact> artifacts, long durationMs) {
    return new InvocationResult(Status.SUCCEEDED, text, null, durationMs, artifacts);
  }

  /**
   * 失败的最小形状。
   *
   * @param errorCode 机器可读的码（如 {@code TOOL_TIMEOUT} / {@code CONTAINER_LAUNCH_FAILED}）
   */
  public static InvocationResult failed(Status status, String text, String errorCode, long ms) {
    return new InvocationResult(status, text, errorCode, ms, List.of());
  }

  /** 失败且带已产出的产物（★ 停止/超时时，已经写进 /work/out 的文件仍然可下载）。 */
  public static InvocationResult failed(
      Status status, String text, String errorCode, long ms, List<Artifact> artifacts) {
    return new InvocationResult(status, text, errorCode, ms, artifacts);
  }
}
