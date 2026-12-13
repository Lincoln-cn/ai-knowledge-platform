package cn.lincoln.aiplatform.knowledge.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.knowledge.domain.ParseResult;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/**
 * 结构化表格族 → GFM 表格（0.9.0）。
 *
 * <p>夹具在测试里用 POI <strong>现生成</strong>，不用二进制文件：二进制夹具改不了、看不出改了什么，而这几条断言要看的是 "合并区域铺平后到底是什么文本"。
 */
class SpreadsheetMarkdownParserTest {

  private final SpreadsheetMarkdownParser parser = new SpreadsheetMarkdownParser();

  /**
   * 最基本的形状：表头 + 两行数据，输出必须是 GFM 表格（{@code | a | b |} + 分隔行）。
   *
   * <p>★ 这条同时钉住"表头行只当表头"—— 第一行若又被当成数据行，输出里会出现两次 {@code 部门}。
   */
  @Test
  void xlsxBecomesGfmTable() throws Exception {
    byte[] bytes =
        xlsx(
            wb -> {
              Sheet sheet = wb.createSheet("台账");
              row(sheet, 0, "部门", "人数");
              row(sheet, 1, "技术部", "12");
              row(sheet, 2, "财务部", "5");
            });

    String markdown = parseOk(bytes, "台账.xlsx");

    assertThat(markdown)
        .isEqualTo(
            """
            | 部门 | 人数 |
            | --- | --- |
            | 技术部 | 12 |
            | 财务部 | 5 |
            """);
    assertThat(markdown).containsOnlyOnce("部门");
  }

  /**
   * 合并单元格必须按左上角的值铺平。
   *
   * <p>★ 不铺平的后果不是"少一个词"，是<strong>语义错位</strong>：{@code | 一线城市 | | 500 |} 读起来像"这一列没有值"， 其实它是"同上"。GFM
   * 没有合并单元格语法，只能在生成 Markdown 时补。
   */
  @Test
  void mergedCellsAreFilled() throws Exception {
    byte[] bytes =
        xlsx(
            wb -> {
              Sheet sheet = wb.createSheet("s");
              row(sheet, 0, "城市", "区", "数量");
              row(sheet, 1, "北京", "朝阳", "500");
              row(sheet, 2, "", "海淀", "300");
              sheet.addMergedRegion(new CellRangeAddress(1, 2, 0, 0));
            });

    String markdown = parseOk(bytes, "s.xlsx");

    assertThat(markdown).contains("| 北京 | 朝阳 | 500 |");
    // 第二行的"北京"是合并区域铺下来的，不是空串
    assertThat(markdown).contains("| 北京 | 海淀 | 300 |");
  }

  /** 多 sheet 时每张表带自己的标题 —— 否则"汇总表"与"明细表"会被读成一张表的两半。 */
  @Test
  void multiSheetGetsTitles() throws Exception {
    byte[] bytes =
        xlsx(
            wb -> {
              row(wb.createSheet("汇总"), 0, "合计", "17");
              row(wb.createSheet("明细"), 0, "部门", "人数");
            });

    String markdown = parseOk(bytes, "多表.xlsx");

    assertThat(markdown).contains("## 汇总").contains("## 明细");
  }

  /** 单个 sheet 不再补标题：默认名 {@code Sheet1} 没有信息量，多一段就是噪音。 */
  @Test
  void singleSheetHasNoTitle() throws Exception {
    byte[] bytes =
        xlsx(
            wb -> {
              row(wb.createSheet("Sheet1"), 0, "a", "b");
            });

    String markdown = parseOk(bytes, "单表.xlsx");

    assertThat(markdown).startsWith("| a | b |").doesNotContain("## ");
  }

  /** 单元格里的竖线必须转义 —— 不转义会让整张表的列对齐错位，而渲染器不会报错。 */
  @Test
  void pipeInCellIsEscaped() throws Exception {
    byte[] bytes =
        xlsx(
            wb -> {
              Sheet sheet = wb.createSheet("s");
              row(sheet, 0, "表达式", "说明");
              row(sheet, 1, "a|b", "按位或");
            });

    String markdown = parser.parse(bytes, "s.xlsx").markdown();

    assertThat(markdown).contains("a\\|b");
  }

  /** CSV 走同一条 GFM 生成路径，且表头只出现一次。 */
  @Test
  void csvBecomesGfmTable() {
    String csv = "部门,人数\n技术部,12\n财务部,5\n";
    ParseResult result = parser.parse(csv.getBytes(StandardCharsets.UTF_8), "台账.csv");

    assertThat(result.success()).isTrue();
    assertThat(result.markdown())
        .isEqualTo(
            """
            | 部门 | 人数 |
            | --- | --- |
            | 技术部 | 12 |
            | 财务部 | 5 |
            """);
  }

  /**
   * 引号里的逗号与换行是字段内容，不是分隔符（RFC 4180）。
   *
   * <p>★ 这条防的是"按 {@code split(",")} 切"那种实现：一列里带逗号的备注会把整行切歪。
   */
  @Test
  void quotedFieldKeepsDelimiterAndNewline() {
    String csv = "名称,备注\nA,\"含,逗号\"\nB,\"第一行\n第二行\"\n";
    ParseResult result = parser.parse(csv.getBytes(StandardCharsets.UTF_8), "x.csv");

    assertThat(result.markdown()).contains("| A | 含,逗号 |");
    // 字段内换行被收成一个空格（GFM 单元格不能跨行）
    assertThat(result.markdown()).contains("| B | 第一行 第二行 |");
  }

  /**
   * GB18030 的 CSV 必须按 GB18030 读。
   *
   * <p>★ 读错的形态是最坏的那种：整篇变成替换字符，而解析<strong>成功</strong>、日志一条不报，入库后检索全乱。
   */
  @Test
  void gb18030CsvIsDecoded() {
    Charset gb = Charset.forName("GB18030");
    String csv = "部门,人数\n技术部,12\n";
    ParseResult result = parser.parse(csv.getBytes(gb), "台账.csv");

    assertThat(result.success()).isTrue();
    assertThat(result.markdown()).contains("技术部").doesNotContain("\uFFFD");
  }

  /** TSV 用制表符分隔，不是逗号。 */
  @Test
  void tsvUsesTabDelimiter() {
    String tsv = "部门\t人数\n技术部\t12\n";
    ParseResult result = parser.parse(tsv.getBytes(StandardCharsets.UTF_8), "x.tsv");

    assertThat(result.markdown()).contains("| 技术部 | 12 |");
  }

  /** 空表格给可读原因，不是空串当成功。 */
  @Test
  void emptyTableFails() {
    ParseResult result = parser.parse("\n\n".getBytes(StandardCharsets.UTF_8), "空.csv");

    assertThat(result.success()).isFalse();
    assertThat(result.failReason()).contains("没有可读内容");
  }

  /** 不认识的扩展名不归本类管（由调用方挡在前面）。 */
  @Test
  void unknownExtensionFails() {
    ParseResult result = parser.parse("abc".getBytes(StandardCharsets.UTF_8), "x.docx");

    assertThat(result.success()).isFalse();
    assertThat(result.failReason()).contains("不支持");
  }

  /**
   * 超过单表行数上限时，<strong>截断这件事本身必须能被读到</strong>（{@code #345}）。
   *
   * <p>★ 病根不是"有上限"（5000 行是合理保护），而是"上限生效时没有任何痕迹"：只把 {@code Math.min(...)} 写在循环条件里，日志不报、Markdown 不标注
   * ⇒ 用户看到的是 「解析成功、入库段少一半」，而那正是本项目头号病 silent-failure 的形状。
   *
   * <p>★ 这条断言在哪一刻会红：把 {@code data.truncated()} 那段（日志 + 备注）删掉 ⇒ 立刻红； 把 {@code MAX_ROWS_PER_SHEET} 改成
   * ≥ 6001 ⇒ 「其余 1001 行」不再出现 ⇒ 也红（说明它钉的是真实数值）。
   */
  @Test
  void truncationIsVisibleWhenSheetExceedsTheRowLimit() {
    byte[] bytes =
        xlsx(
            wb -> {
              Sheet sheet = wb.createSheet("台账");
              row(sheet, 0, "编号", "值");
              // 6000 行数据 + 1 行表头 = 6001 行；前 5000 行（含表头）被读，余 1001 行未导入
              for (int r = 1; r <= 6000; r++) {
                row(sheet, r, String.valueOf(r), "v" + r);
              }
            });

    String markdown = parseOk(bytes, "大表.xlsx");

    assertThat(markdown)
        .as("截断必须写进正文，而不是只留在服务端日志里")
        .contains("本表共 6001 行（含表头）")
        .contains("本次只处理了前 5000 行")
        .contains("其余 1001 行未导入");
    assertThat(markdown)
        .as("第 5000 行之后确实没有进正文（备注里的数字不算正文）")
        .contains("| 4999 | v4999 |")
        .doesNotContain("| 5000 | v5000 |");
  }

  /**
   * 老格式 {@code .xls}（HSSF）走的是同一条铺平逻辑（{@code #345} 判据 2）。
   *
   * <p>★ 为什么值得单列一条：{@code .xls} 与 {@code .xlsx} 是两套 POI 实现（HSSF / XSSF）， 合并区域、{@code
   * getLastRowNum()} 的边界行为都可能不同。只测 {@code .xlsx} 就宣布"支持 xls"， 等于把"读不了"包装成"支持"——
   * 用户上传老格式台账会得到一张缺了合并单元格的表。
   */
  @Test
  void legacyXlsMergedCellsAreFilled() {
    byte[] bytes =
        xls(
            wb -> {
              Sheet sheet = wb.createSheet("台账");
              row(sheet, 0, "部门", "区域", "人数");
              row(sheet, 1, "北京", "海淀", "300");
              row(sheet, 2, "", "朝阳", "200");
              sheet.addMergedRegion(new CellRangeAddress(1, 2, 0, 0));
            });

    String markdown = parseOk(bytes, "老格式.xls");

    assertThat(markdown)
        .as(".xls 的合并区域也要铺平（HSSF 与 XSSF 各走一遍）")
        .contains("| 北京 | 海淀 | 300 |")
        .contains("| 北京 | 朝阳 | 200 |");
  }

  // ────────────────────── `#345` 判据 5 / 判据 4 ──────────────────────

  @Test
  void largeSheetParsesWithoutBlowingUp() {
    byte[] bytes = bigXlsx(8_000, 10);

    long started = System.nanoTime();
    String markdown = parseOk(bytes, "大表.xlsx");
    long seconds = (System.nanoTime() - started) / 1_000_000_000L;

    assertThat(markdown).as("大表要能解析出表头与首行").contains("| 列1 |").contains("| r1c1 |");
    // ★ 判据 5 的原文是"上传大表不能 OOM 也不能卡死 30s"。8 千行 × 10 列 ≈ 8 万单元格，
    //   在本机是 1 秒级；15 秒是"卡死"的判据线上限（CI 慢机留 10 倍余量），
    //   不写 30 秒是因为那等于"卡死"本身、断言不到任何东西。
    assertThat(seconds).as("8 千行 × 10 列应在 15 秒内解析完（实际 %d 秒）", seconds).isLessThan(15);
  }

  @Test
  void entirelyEmptySheetIsSkippedInsteadOfWritingEmptyMarkdown() {
    byte[] bytes =
        xlsx(
            wb -> {
              Sheet sheet = wb.createSheet("空表");
              row(sheet, 0, "", "", "");
              row(sheet, 1, "", "", "");
            });

    ParseResult result = parser.parse(bytes, "空表.xlsx");

    // ★ 判据 4：空表要"跳过"，不许写出一份空 markdown —— 那会在知识库里留下一份
    //   "有分段、但每个分段都是空行"的文档，检索时既命不中也删不掉（`#345` 原文）。
    assertThat(result.success()).as("全空的表应判定为解析失败（跳过），而不是成功产出空内容").isFalse();
    assertThat(result.failReason()).contains("没有可读内容");
  }

  // ────────────────────────── 夹具 ──────────────────────────

  private String parseOk(byte[] bytes, String filename) {
    ParseResult result = parser.parse(bytes, filename);
    assertThat(result.success()).as("解析应成功：%s", result.failReason()).isTrue();
    return result.markdown();
  }

  private static byte[] xlsx(Consumer<XSSFWorkbook> filler) {
    try (XSSFWorkbook workbook = new XSSFWorkbook();
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      filler.accept(workbook);
      workbook.write(out);
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 写一张大表：用 {@link SXSSFWorkbook}（POI 的唯一流式写 API，内存里只留 100 行窗口）。
   *
   * <p>★ 读侧仍走 {@code XSSFWorkbook}（生产就是这么读的）—— 所以这条测试真正量的是"解析器读 一张大表时会不会被撑爆/拖死"，不是"写得多快"。
   */
  private static byte[] bigXlsx(int rows, int columns) {
    try (SXSSFWorkbook workbook = new SXSSFWorkbook(100);
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      Sheet sheet = workbook.createSheet("大表");
      Row header = sheet.createRow(0);
      for (int c = 0; c < columns; c++) {
        header.createCell(c).setCellValue("列" + (c + 1));
      }
      for (int r = 1; r <= rows; r++) {
        Row body = sheet.createRow(r);
        for (int c = 0; c < columns; c++) {
          body.createCell(c).setCellValue("r" + r + "c" + (c + 1));
        }
      }
      workbook.write(out);
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** 老格式 {@code .xls} 的夹具（HSSF）。与 {@link #xlsx} 分开，是因为两者是两套独立实现。 */
  private static byte[] xls(Consumer<HSSFWorkbook> filler) {
    try (HSSFWorkbook workbook = new HSSFWorkbook();
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      filler.accept(workbook);
      workbook.write(out);
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static void row(Sheet sheet, int index, String... values) {
    Row row = sheet.getRow(index);
    if (row == null) {
      row = sheet.createRow(index);
    }
    for (int c = 0; c < values.length; c++) {
      row.createCell(c).setCellValue(values[c]);
    }
  }
}
