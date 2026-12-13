package cn.lincoln.aiplatform.graph.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * `#390`：只做问答的进程，不该因为「有人读了状态」就把嵌入与 NER 加载起来。
 *
 * <h3>★ 这条测试钉的是哪一条</h3>
 *
 * <p>`#390` 的三条判据里，①（冷启动日志里不出现加载行）与 ③（冷启动 vs 首次检索耗时）都需要起一次进程才能读，
 *
 * <p>而 ② 是**代码形状**：读状态这一步本身不许触发加载。它比 ①③ 更重要 —— 因为 ①③ 只在某个部署形态下可测， 而 ② 一旦破了，任何"打开管理页看一眼"的动作都会把 275MB
 * 的模型拉进内存，而且没人会察觉（页面显示的是"已加载"， 看起来一切正常）。
 *
 * <p>★ 为什么用 `status()` 而不是 `recognize()`：前者是健康端点（`/api/v1/system/onnx-models`）真正调用的东西， 后者会主动加载 —— 用
 * `recognize()` 测就变成"测懒加载是否生效"的反面（它必然加载）。
 */
class OnnxNerLazyLoadTest {

  private static final Path MODEL_DIR = Path.of("models/bert-chinese-ner-onnx");

  @Test
  @DisplayName("#390：构造之后、没做任何抽取之前，status().loaded() 是 false")
  void statusDoesNotLoadTheModel() {
    OnnxNerRecognizer recognizer = new OnnxNerRecognizer(MODEL_DIR, 1);

    assertThat(recognizer.status().loaded()).as("#390 判据 ②：读状态不能把模型加载起来").isFalse();
    assertThat(recognizer.status().loaded()).as("读第二次也不许变成 true —— 否则就是「读状态」这条路径自己在加载").isFalse();
  }

  @Test
  @DisplayName("#390：状态里的说明要写清「第一次使用时加载」，不能只说已加载/未加载")
  void statusExplainsTheLazySemantics() {
    OnnxNerRecognizer recognizer = new OnnxNerRecognizer(MODEL_DIR, 1);

    assertThat(recognizer.status().detail())
        .as("只报 loaded 布尔值的状态页，读的人无法自己判断「什么时候会加载」")
        .contains("第一次");
  }
}
