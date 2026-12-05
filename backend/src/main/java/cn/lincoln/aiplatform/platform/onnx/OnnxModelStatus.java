package cn.lincoln.aiplatform.platform.onnx;

/**
 * 一个本地 ONNX 模型的加载状态（只读读数）。
 *
 * <p>★ 为什么要有这个类型：三个本地模型（重排、实体识别、向量化）都走"首次使用时加载"， 但<b>加载之后占的内存能不能还</b>是三件不同的事 —— 重排与实体识别只有 {@code
 * OrtSession} 这一层可关；向量化的 {@code TransformersEmbeddingModel.close()} 自 ONNX Runtime 1.11 起是
 * no-op，环境与进程同生共死。界面上把"可释放"与"常驻"分开写， 比笼统给一个"释放"按钮诚实。
 *
 * @param id 稳定标识（前端用来排序/断言，不进 UI 文案）
 * @param label 人读的名字
 * @param loaded 本进程里是否已加载（**不触发加载**）
 * @param releasable 能否在不重启的前提下释放
 * @param detail 一句说明（多大、什么时候加载、为什么不可释放）
 */
public record OnnxModelStatus(
    String id, String label, boolean loaded, boolean releasable, String detail) {}
