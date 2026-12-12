package cn.lincoln.aiplatform.assistant.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("判据 · 文档正文：还原 CommonMark 转义，但不碰代码块")
class MarkdownTextTest {

  @Test
  @DisplayName("标题/表格/加粗的转义被还原，字面量换行变成真换行")
  void unescapesCommonMark() {
    String raw =
        "\\# 费用报销管理办法\r\n\r\n\\*\\*依据\\*\\*\r\n\r\n\\| 项目 \\| 内容 \\|\r\n\\| --- \\| --- \\|";

    assertThat(MarkdownText.clean(raw))
        .isEqualTo("# 费用报销管理办法\n\n**依据**\n\n| 项目 | 内容 |\n| --- | --- |");
  }

  @Test
  @DisplayName("代码块里的反斜杠保持原样：那可能是示例的一部分")
  void keepsFencedCode() {
    String raw = "```\n\\# 这是代码里的井号\n```\n\n\\# 这是标题";

    assertThat(MarkdownText.clean(raw)).isEqualTo("```\n\\# 这是代码里的井号\n```\n\n# 这是标题");
  }

  @Test
  @DisplayName("null / 空串不制造新内容")
  void handlesEmpty() {
    assertThat(MarkdownText.clean(null)).isEmpty();
    assertThat(MarkdownText.clean("")).isEmpty();
  }
}
