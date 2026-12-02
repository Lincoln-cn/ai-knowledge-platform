package cn.lincoln.aiplatform.toolkit;

/**
 * 工具产出的一份文件（{@code 0.10.x} · S5）。
 *
 * <p>★ <strong>为什么字节放在这里、而不是只给路径</strong>：工具跑在一次性容器里，工作目录在调用结束时就删了。 路径出了 {@code invoke} 就失效 ——
 * 上一层（对话层）拿到的必须已经是内容，否则"停止后产物可下载"这条判据 只能靠"容器还在"来满足，而容器是 {@code --rm} 的。
 *
 * <p>★ <strong>上限在执行器里卡</strong>：单文件与总量都有上限（见 {@code PythonToolExecutor}），超限的文件
 * 不进产物表，只留一句说明。产物表里不允许出现"大小未知"的行 —— 下载时才知道太大就晚了。
 *
 * @param name 文件名（不含目录；调用方不许拼路径）
 * @param mediaType MIME 类型（拿不准时 {@code application/octet-stream}）
 * @param content 文件内容
 */
public record Artifact(String name, String mediaType, byte[] content) {

  public Artifact {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("产物必须有文件名");
    }
    if (content == null) {
      throw new IllegalArgumentException("产物内容不能为空（空文件也要给空数组）");
    }
    mediaType = mediaType == null || mediaType.isBlank() ? "application/octet-stream" : mediaType;
  }
}
