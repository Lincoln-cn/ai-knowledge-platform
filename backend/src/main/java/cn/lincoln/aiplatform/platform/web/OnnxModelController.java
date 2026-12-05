package cn.lincoln.aiplatform.platform.web;

import cn.lincoln.aiplatform.platform.onnx.OnnxModelAdminPort;
import cn.lincoln.aiplatform.platform.onnx.OnnxModelStatus;
import java.util.Comparator;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 本地 ONNX 模型的状态与释放（管理面）。
 *
 * <p>★ 为什么是"读状态 + 手动释放"而不是"加载/卸载"：三个模型都是懒加载（首次使用时自行加载）， 而"卸载"只对其中两个成立 —— 向量化的 {@code
 * TransformersEmbeddingModel.close()} 自 ONNX Runtime 1.11 起是 no-op。 界面上把"可释放"与"常驻"分开写，比给一个
 * 点了没用的按钮诚实（判据见 {@link OnnxModelStatus#releasable()}）。
 *
 * <p>★ 不提供"手动加载"：加载是检索/抽取的自然结果，硬加一个"预热"只会造第二条入口； 向量化侧已有单独的预热（`/settings` 的向量化卡片）， 这里不重复。
 */
@RestController
@RequestMapping("/api/v1/system/onnx-models")
public class OnnxModelController {

  private final List<OnnxModelAdminPort> models;

  public OnnxModelController(List<OnnxModelAdminPort> models) {
    this.models = models;
  }

  /** 三个模型的状态（顺序固定：embedding → ner → rerank，便于前端与断言按位核对）。 */
  @GetMapping
  @PreAuthorize("hasAuthority('system:manage')")
  public ApiResponse<List<OnnxModelStatus>> status() {
    return ApiResponse.ok(statuses());
  }

  /**
   * 释放所有**可释放**的模型；常驻的跳过。
   *
   * <p>★ 为什么不是"一个模型一个端点"：懒加载下"释放"是运维动作（腾内存），用法是"都放掉"， 逐个放会把一次动作拆成三次点击；单个模型的状态已经由 GET 给出，够定位。
   */
  @PostMapping("/release")
  @PreAuthorize("hasAuthority('system:manage')")
  public ApiResponse<ReleaseResult> release() {
    int released = 0;
    int skipped = 0;
    for (OnnxModelAdminPort model : models) {
      OnnxModelStatus before = model.status();
      if (!before.releasable() || !before.loaded()) {
        continue;
      }
      if (model.release()) {
        released++;
      } else {
        skipped++;
      }
    }
    return ApiResponse.ok(new ReleaseResult(released, skipped, statuses()));
  }

  private List<OnnxModelStatus> statuses() {
    return models.stream()
        .map(OnnxModelAdminPort::status)
        .sorted(Comparator.comparing(OnnxModelStatus::id))
        .toList();
  }

  /**
   * 释放结果。
   *
   * @param released 真正释放了几个（0 = 要么都没加载，要么都不可释放，要么都在忙）
   * @param skipped 想释放但**刚好有在途推理**而跳过的个数（不是失败，是一次"下次再来"）
   * @param models 释放后的全量状态
   */
  public record ReleaseResult(int released, int skipped, List<OnnxModelStatus> models) {}
}
