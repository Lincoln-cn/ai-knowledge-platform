package cn.lincoln.aiplatform.platform.onnx;

/**
 * 本地 ONNX 模型的管理端口：**读状态**（不触发加载）与**手动释放**。
 *
 * <p>★ 放在 {@code platform} 而不是某个实现模块：三个模型分属三个模块（{@code retrieval} 的重排、 {@code graph} 的实体识别、 {@code
 * modelcatalog} 的向量化），控制器是唯一知道"它们是一件事"的地方 —— 跨模块契约放 SPI，实现留在各自模块。
 *
 * <p>★ 释放语义：只关 {@code OrtSession} 这一层（与各实现的 {@code @PreDestroy} 同一段代码）。 不可释放的实现 {@link #release()}
 * 必须是 no-op，并在 {@link #status()} 的 {@code releasable} 上写 {@code false} —— 不要抛异常，否则
 * 一次"全部释放"会被一个常驻模型打断。
 */
public interface OnnxModelAdminPort {

  /** 当前状态（不触发加载）。 */
  OnnxModelStatus status();

  /**
   * 尝试释放。
   *
   * @return 是否真的释放了；不可释放、或释放时仍有在途推理（跳过以免关掉别人正在用的会话）都返回 {@code false}
   */
  boolean release();
}
