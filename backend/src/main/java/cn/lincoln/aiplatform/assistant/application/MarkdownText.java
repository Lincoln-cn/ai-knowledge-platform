package cn.lincoln.aiplatform.assistant.application;

/**
 * 文档正文的 Markdown 轻量清洗。
 *
 * <p>★ 为什么要有这一层：合成语料/转换器会把标题、表格写成 {@code \#}、{@code \|} 这类 CommonMark 转义，甚至把换行写成字面量 {@code
 * \r\n}。文档抽取节点原样交给下游时，模型看到的是 {@code \# 标题}，Markdown 渲染也会变形。这里只做「还原」不做「重排」——正文顺序、空行、表格内容都不动。
 *
 * <p>★ 代码块内不还原：围栏里的 {@code \#} 可能本来就是示例的一部分，清洗器没有资格猜。
 */
final class MarkdownText {

  private MarkdownText() {}

  static String clean(String raw) {
    if (raw == null || raw.isEmpty()) {
      return raw == null ? "" : raw;
    }
    String normalized =
        raw.replace("\\r\\n", "\n").replace("\\n", "\n").replace("\r\n", "\n").replace('\r', '\n');
    String[] lines = normalized.split("\n", -1);
    boolean fenced = false;
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      if (line.stripLeading().startsWith("```")) {
        fenced = !fenced;
        continue;
      }
      if (!fenced) {
        lines[i] = unescape(line);
      }
    }
    return String.join("\n", lines);
  }

  private static String unescape(String line) {
    // 只还原 CommonMark 的常见行内转义；\\ 放最后，避免把 \\# 先吃成 \# 再被二次处理。
    return line.replaceAll("\\\\([#*|_.\\-])", "$1").replace("\\\\", "\\");
  }
}
