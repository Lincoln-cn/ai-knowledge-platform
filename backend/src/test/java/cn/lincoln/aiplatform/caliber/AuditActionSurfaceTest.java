package cn.lincoln.aiplatform.caliber;

import static org.assertj.core.api.Assertions.assertThat;

import cn.lincoln.aiplatform.platform.domain.AuditAction;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 审计的动作面口径（`13 §7.3` 的「动作覆盖」那格 · 读侧见 §7.4）。
 *
 * <p>这一册反复出现的失效形状是「**声明与实现各写一份**」：§7.3 的表写着"七个"，而枚举里已经是十一个 （`#198` 加 `workflow.publish`
 * 时只改了枚举）；或者检索链路悄悄接上审计而表里没有一个字。两侧都读起来像"已经做了"。
 *
 * <p>于是这里用两条**能红**的断言把两侧咬住：
 *
 * <ol>
 *   <li>枚举里的动作码必须与 §7.3 登记的那份清单**逐个相等** —— 多一个没登记的要红，登记过的消失了也要红；
 *   <li>检索 / 查看 / 引用这三类**读侧**实现类不许依赖 {@code AuditLogPort} —— 接上了就得先改 §7.4。
 * </ol>
 *
 * <p>★ 改动作面时，**两处一起改**：本测试的 {@link #CONNECTED} 与 `13 §7.3` 的表。只改一处就会红， 这是刻意的 ——
 * 上一批欠账（`#40`）正是"同一状态四处各写一份"。
 */
@DisplayName("审计动作面：枚举与 §7.3 的口径必须一致")
class AuditActionSurfaceTest {

  /**
   * `13 §7.3`（「动作覆盖」那格，`13:517`）登记的动作码。改这里必须同时改那一节的行。
   *
   * <p>★ 顺序按**接入批次**排，不按字母序：这个清单读起来应当能回答"哪一批接的"，而字母序把这个信息抹掉了 （`grant.change` 排在 `data.export`
   * 前面就是前者的印证）。比较用的是 {@code TreeSet}，顺序本身不参与断言。
   */
  private static final List<String> CONNECTED =
      List.of(
          "document.delete",
          "document.reclassify",
          "document.relabel",
          "grant.change",
          "data.export",
          "conversation.share",
          "conversation.unshare",
          "document.purge",
          "document.restore",
          "conversation.purge",
          "attachment.purge",
          "audit.purge",
          // ★ 2026-10-31（#198 发布端点）：`workflow.publish` —— 把画布上正在改的图变成"线上正在跑的那一版"，
          //   是一次面向使用者的行为切换。它此前只加在枚举里、没登记到 13，于是这条断言在 CI 上红了 ——
          //   ★ 这正是该测试存在的理由：动作面每加一个码，§7.3 的表就要跟着改，两侧不许各写一份。
          "workflow.publish",
          // ★ 2026-11-16（ROADMAP §11.53 安全围栏）：三条一起加。settings 单独一条的理由是
          //   **关掉围栏**让全平台问答在无检查状态运行，必须能被一条查询单独捞出来；
          //   把它并进 rule.change 就等于"最危险的那次改动只能从一堆规则变更里翻出来"。
          "guard.rule.change",
          "guard.settings.change",
          "guard.block",
          // ★ 2026-12-02（0.10.x · S5）：工具调用只写终态一条。与 `tk_tool_invocation` 的分工是
          //   "状态机记过程、审计记结论" —— 两段都进审计会让同一个 callId 出现两次。
          "tool.invoke",
          // ★ 2026-12-02（0.11.0 · 智能体）：任务也只写终态一条。`tk_task` 是状态机（RUNNING/PAUSED），
          //   审计表是只追加的不可改记录 —— 发起与终态都写，同一个任务会在审计里出现两次，
          //   且"发起"那条永远回答不了"结果如何"。
          "agent.task",
          // ★ 2026-12-03（0.12.x 工程欠账）：产物下载也是一次"内容搬运" —— 定向共享之后被共享者也能下，
          //   没有留痕就答不上"谁把这份文件拿走了"。
          "artifact.download",
          // ★ 2026-12-07（0.16.0 · D5/D4）：PII 掩码与疑似间接注入都只记“发生过”，
          //   不记原值；D4 只记不拦，所以它不是 guard.block。
          "guard.pii.mask",
          "guard.injection.suspicion");

  /** 读侧实现类：它们一旦依赖 `AuditLogPort`，就说明读侧审计已经接了，而 §7.4 说的是没接。 */
  private static final List<String> READ_SIDE_CLASSES =
      List.of(
          "retrieval/application/RetrievalService.java",
          "retrieval/application/HitTestQuery.java",
          "conversation/application/ChatHistoryService.java");

  @Test
  @DisplayName("枚举里的动作码与 §7.3 登记的清单逐个相等")
  void theEnumMatchesTheDocumentedSurface() {
    Set<String> actual = new TreeSet<>();
    Arrays.stream(AuditAction.values()).map(AuditAction::code).forEach(actual::add);

    assertThat(actual)
        .as("★ 动作面改动必须同时改 13 §7.3 的表：多出来的码会让读报表的人以为某类动作已经在记了")
        .isEqualTo(new TreeSet<>(CONNECTED));
  }

  @Test
  @DisplayName("读侧（检索 / 查看 / 引用）还没有依赖审计端口")
  void theReadSideIsStillNotWiredToTheAuditPort() throws IOException {
    List<String> offenders = new ArrayList<>();
    for (String relative : READ_SIDE_CLASSES) {
      Path file = Path.of("src", "main", "java", "cn", "lincoln", "aiplatform").resolve(relative);
      assertThat(Files.exists(file))
          .as("★ 口径扫描的对象不存在了：`%s` —— 改名/搬包之后这条断言会变成永远为真", relative)
          .isTrue();
      String source = Files.readString(file, StandardCharsets.UTF_8);
      if (source.contains("AuditLogPort")) {
        offenders.add(relative);
      }
    }

    assertThat(offenders).as("★ 读侧接了审计就必须改 13 §7.4（那节写的是「不记」，理由与触发条件都在里面）").isEmpty();
  }

  @Test
  @DisplayName("动作码是闭集：没有 SEARCH / VIEW / CITE 这类读侧码")
  void thereIsNoReadSideActionCodeYet() throws IOException {
    try (Stream<Path> files = Files.walk(Path.of("src", "main", "java"))) {
      List<String> hits =
          files
              .filter(p -> p.toString().endsWith(".java"))
              .filter(
                  p -> {
                    try {
                      String s = Files.readString(p, StandardCharsets.UTF_8);
                      return s.contains("\"search\"")
                          || s.contains("\"view\"")
                          || s.contains("\"cite\"");
                    } catch (IOException e) {
                      return false;
                    }
                  })
              .map(Path::toString)
              .toList();
      assertThat(hits).as("★ 出现读侧动作码 ⇒ 先改 13 §7.4 的口径（它今天说的是「不记」，理由：量级与明文查询）").isEmpty();
    }
  }
}
