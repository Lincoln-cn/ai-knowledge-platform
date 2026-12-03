package cn.lincoln.aiplatform;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

/**
 * 模块边界闸门（{@code ROADMAP §4.7.1} 的"架构测试"道 + "越界依赖"金丝雀）。
 *
 * <p>它做两件不同的事，两者都必须有：
 *
 * <ol>
 *   <li><strong>闸门</strong>：{@link ApplicationModules#verify()} 校验模块依赖无环、无越界访问、
 *       无未声明依赖。这是"把架构约定变成构建失败"的主机制。
 *   <li><strong>金丝雀</strong>：证明上面那条闸门<em>真的在检查</em>。
 * </ol>
 *
 * <p>★ 金丝雀的写法值得说明 —— 它<strong>不需要手动改代码让构建变红</strong>：同一个 {@link #l3MustNotDependOnL4(String)}
 * 生成同一条规则，对<em>干净的应用代码</em>断言"必须通过"， 对 {@code canaryfixture} 里的<em>故意越界样本</em>断言"必须失败"。
 * 于是"规则写反了、包名打错了、断言方向颠倒了"这三种最常见的失效方式， 都会让<em>金丝雀</em>这一条红 —— 而不是让一个永远为真的测试静静地绿下去。
 * 这正是本项目最怕的那类问题："报红会有人修，'少了一条'没人会注意到"。
 */
class ModuleBoundaryTest {

  private static final ApplicationModules MODULES =
      ApplicationModules.of(AiPlatformApplication.class);

  private static final JavaClasses APP_CLASSES =
      new ClassFileImporter().importPackages("cn.lincoln.aiplatform");

  /** 金丝雀样本所在的命名空间，与应用包刻意分开（见 ConversationInternal 的说明）。 */
  private static final JavaClasses CANARY_CLASSES =
      new ClassFileImporter().importPackages("canaryfixture");

  @Test
  void 模块边界必须合法_无环且无越界依赖() {
    MODULES.verify();
  }

  /**
   * ★ 只调 {@code verify()} 是不够的：它只校验<strong>已识别</strong>的模块。 若有模块的 {@code package-info.java} 写错包名或漏写
   * {@code @ApplicationModule}， 那个包会从模块视图里消失，{@code verify()} 反而更容易通过。 这条断言把"12 个模块一个都不少"摆到明面上。
   */
  @Test
  void 十四个模块必须全部被识别() {
    assertThat(MODULES.stream()).as("模块数不对 ⇒ 有 package-info 没被识别成模块，此时 verify() 的绿是假绿").hasSize(14);

    List.of(
            "platform",
            "identity",
            "modelcatalog",
            "vectorindex",
            "knowledge",
            "graph",
            "ingestion",
            "retrieval",
            "assistant",
            "conversation",
            "toolkit",
            "feedback",
            "analytics",
            "workflow")
        .forEach(
            name ->
                assertThat(MODULES.getModuleByName(name))
                    .as("模块 %s 没被识别 —— 它的 package-info 包名或注解有问题", name)
                    .isPresent());
  }

  @Test
  void 闸门_检索不得依赖问答() {
    l3MustNotDependOnL4("cn.lincoln.aiplatform").check(APP_CLASSES);
  }

  /**
   * 知识库不得依赖图谱（2026-12-03 拍板：图谱独立成模块，方向只能是 graph → knowledge）。
   *
   * <p>图谱与知识库的联动走 {@code platform} 里的端口：入库后触发抽取用 {@code GraphIndexPort}，扩召回用 {@code
   * EntityRecallPort}/{@code RelationRecallPort}。knowledge 若直接 import graph 的类，说明这条"端口中转" 被绕开了 ——
   * 下次图谱再改内部实现就会牵动知识库。
   */
  @Test
  void 闸门_知识库不得依赖图谱() {
    ArchRule rule =
        noClasses()
            .that()
            .resideInAPackage("cn.lincoln.aiplatform.knowledge..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("cn.lincoln.aiplatform.graph..");
    rule.check(APP_CLASSES);
  }

  @Test
  void 金丝雀_同一闸门必须抓到故意越界的样本() {
    assertThatThrownBy(() -> l3MustNotDependOnL4("canaryfixture").check(CANARY_CLASSES))
        .as("坏样本没被拦下 ⇒ 闸门本身已失效。这时主代码的绿说明不了任何事")
        .isInstanceOf(AssertionError.class);
  }

  /**
   * 工具执行（toolkit）不得依赖三条业务模块：问答 / 助手 / 模型目录。
   *
   * <p>★ 方向来自 {@code 01 §三.1}：{@code toolkit} 是"被问答调用"的一侧（{@code conversation → toolkit}），
   * 反向依赖意味着分层塌了。它与 {@code modelcatalog} 之间也必须单向 —— 转换器在 {@code modelcatalog}， 它只依赖 {@code platform}
   * 的 {@code ToolSpec}，不需要反过来让 {@code toolkit} 看见模型目录的内部类型。
   */
  @Test
  void 闸门_工具执行不得依赖问答或助手() {
    toolkitMustNotDependOnBusinessModules("cn.lincoln.aiplatform").check(APP_CLASSES);
  }

  @Test
  void 金丝雀_工具闸门必须抓到故意越界的样本() {
    assertThatThrownBy(
            () -> toolkitMustNotDependOnBusinessModules("canaryfixture").check(CANARY_CLASSES))
        .as("坏样本没被拦下 ⇒ 工具侧闸门已失效。这时 toolkit 的绿说明不了任何事")
        .isInstanceOf(AssertionError.class);
  }

  /**
   * L3（检索）不得依赖 L4（问答）。方向来自 {@code 01 §三.1} 的分层图， 被依赖的是"调用者"—— 反向依赖意味着分层塌了。
   *
   * @param basePackage 命名空间前缀。同一个规则跑在两个空间上：应用代码必须过，样本必须不过。
   */
  private static ArchRule l3MustNotDependOnL4(String basePackage) {
    return noClasses()
        .that()
        .resideInAPackage(basePackage + ".retrieval..")
        .should()
        .dependOnClassesThat()
        .resideInAPackage(basePackage + ".conversation..");
  }

  /**
   * 工具执行（toolkit）不得依赖业务模块。三条边一起钉：问答（调用者）、助手（应用定义）、模型目录（上游实现）。
   *
   * @param basePackage 命名空间前缀。同一个规则跑在两个空间上：应用代码必须过，样本必须不过。
   */
  private static ArchRule toolkitMustNotDependOnBusinessModules(String basePackage) {
    return noClasses()
        .that()
        .resideInAPackage(basePackage + ".toolkit..")
        .should()
        .dependOnClassesThat()
        .resideInAnyPackage(
            basePackage + ".conversation..",
            basePackage + ".assistant..",
            basePackage + ".modelcatalog..");
  }
}
