package cn.lincoln.aiplatform.knowledge.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.lincoln.aiplatform.knowledge.application.EntityExtractor.Candidate;
import cn.lincoln.aiplatform.knowledge.application.EntityExtractor.Dictionary;
import cn.lincoln.aiplatform.knowledge.application.EntityExtractor.Relation;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link EntityExtractor} 的判据（0.6.1）。
 *
 * <p>★ 每条用例都对应一个**已知的失败模式**，不是"跑一下看它出什么"。没有失败模式的 用例只能证明"实现没变"，那种用例在项目里已经出过一次事（`#315` 把粘连抄成期望值）。
 *
 * <p>★ 词表由 {@link #dict()} 传入而不是写在抽取器里 —— 用户 2026-11-11 要求字典可配， 改字典不重启。用例自己造字典，顺带证明"抽取器里没有业务词"。
 */
class EntityExtractorTest {

  private static Dictionary dict() {
    return new Dictionary(
        List.of("部", "局", "处", "科", "室", "中心", "集团", "公司", "委员会", "办公室"),
        List.of("经理", "主任", "部长", "总裁", "总经理", "主管", "专员"),
        Map.of(
            "隶属", "BELONGS_TO",
            "归口", "BELONGS_TO",
            "包括", "CONTAINS",
            "下设", "CONTAINS",
            "负责", "RESPONSIBLE_FOR",
            "主管", "RESPONSIBLE_FOR",
            "是指", "DEFINES"));
  }

  private final EntityExtractor extractor = new EntityExtractor(dict());

  @Test
  @DisplayName("职责是动宾短语的宾语，并且能与机构连成一条边")
  void missionIsTheObjectAfterADutyVerb() {
    String text = "财务资产部负责全面预算管理。";

    List<Candidate> got = extractor.extract(text);

    assertThat(got).contains(new Candidate("MISSION", "全面预算管理"));
    assertThat(extractor.relations(text))
        .contains(new Relation("RESPONSIBLE_FOR", "财务资产部", "全面预算管理"));
  }

  @Test
  @DisplayName("动宾短语的宾语是机构时不算职责 —— 「管理部门根据本法」里的「管理部门」是机构")
  void missionRejectsOrganisationLikeObjects() {
    List<Candidate> got = extractor.extract("管理部门根据本法和有关法律制定细则。");

    // 这句话里"制定细则"是一个真职责，所以不能断言"一条 MISSION 都没有"；
    // 要钉住的是"管理部门"不被当成职责。
    assertThat(got).extracting(Candidate::name).doesNotContain("管理部门");
  }

  @Test
  @DisplayName("泛词不算职责 —— 「承担责任」「履行义务」不是在说这个机构管什么")
  void missionRejectsVagueObjects() {
    List<Candidate> got = extractor.extract("赔偿责任由上市公司承担，并履行相应义务。");

    assertThat(got).extracting(Candidate::name).doesNotContain("责任", "义务");
  }

  @Test
  @DisplayName("机构名按后缀抽出来，且不跨虚词吞并")
  void extractsOrganizationNames() {
    List<Candidate> got = extractor.extract("固定资产的归口管理部门是财务资产部。信息技术中心负责运维。");

    assertThat(got).extracting(Candidate::name).contains("财务资产部", "信息技术中心");
    // ★ 反向：不能把"的/是"当名字的一部分 —— 第一版红在这里（抽出"固定资产的归口管理部"）
    assertThat(got)
        .extracting(Candidate::name)
        .noneMatch(name -> name.contains("的") || name.contains("是"));
  }

  @Test
  @DisplayName("书名号里的制度文书名单独成类，不与机构名混")
  void extractsDocumentNames() {
    List<Candidate> got = extractor.extract("依据《固定资产管理办法》第十七条，本办法自发布之日起施行。");

    assertThat(got)
        .filteredOn(c -> c.type().equals("DOC"))
        .extracting(Candidate::name)
        .containsExactly("固定资产管理办法");
  }

  @Test
  @DisplayName("关系两端都必须是已抽到的实体——右端是动宾短语时不成边")
  void relationNeedsBothEndsToBeEntities() {
    // "负责固定资产的购置" —— 右端是动宾短语，抽不出实体 ⇒ 不该成边
    List<Relation> got = extractor.relations("财务资产部负责固定资产的购置。");

    assertThat(got).isEmpty();
  }

  @Test
  @DisplayName("隶属关系在两端都是机构时成边")
  void relationBetweenTwoOrganizations() {
    List<Relation> good = extractor.relations("综合部隶属财务资产部。");

    assertThat(good)
        .filteredOn(r -> r.type().equals("BELONGS_TO"))
        .anySatisfy(
            r -> {
              assertThat(r.from()).isEqualTo("综合部");
              assertThat(r.to()).isEqualTo("财务资产部");
            });
  }

  @Test
  @DisplayName("别名只做机械变换：去掉机构后缀，且不含原名本身")
  void aliasStripsOrgSuffix() {
    assertThat(extractor.aliasCandidates("财务资产部")).contains("财务资产");
    // ★ 不能把"财务部"这种跨词的相似名字算成别名 —— 那是编辑距离的活，不是机械变换
    assertThat(extractor.aliasCandidates("财务资产部")).doesNotContain("财务部");
    // 原名自己不是自己的别名
    assertThat(extractor.aliasCandidates("财务资产部")).doesNotContain("财务资产部");
  }

  @Test
  @DisplayName("全角字符归一后才参与别名生成")
  void aliasNormalizesFullWidth() {
    List<String> got = extractor.aliasCandidates("ＡＢＣ中心");

    assertThat(got).contains("ABC");
  }

  @Test
  @DisplayName("空文本不抛异常也不造实体")
  void blankInputIsSafe() {
    assertThat(extractor.extract(null)).isEmpty();
    assertThat(extractor.extract("   ")).isEmpty();
    assertThat(extractor.relations(null)).isEmpty();
    assertThat(extractor.aliasCandidates("")).isEmpty();
  }

  // ── 字典相关的两条（用户 2026-11-11 要求的"可配置"） ──────────────────────

  @Test
  @DisplayName("用户加的机构后缀立刻生效——不需要改代码，也不需要重启")
  void customSuffixTakesEffect() {
    Dictionary withCustom =
        new Dictionary(
            List.of("部", "中心", "研究院"), // ★ 自带一个"研究院"
            List.of(),
            Map.of());

    List<String> names =
        new EntityExtractor(withCustom)
            .extract("智能制造研究院下设三个实验室。").stream()
                .map(Candidate::name)
                .filter(n -> n.endsWith("研究院"))
                .toList();

    assertThat(names).contains("智能制造研究院");
    // 反证方向：同一条文本用**不含**"研究院"的字典抽，抽不出来
    assertThat(extractor.extract("智能制造研究院下设三个实验室。"))
        .extracting(Candidate::name)
        .noneMatch(n -> n.endsWith("研究院"));
  }

  @Test
  @DisplayName("字典里机构后缀为空 ⇒ 构造直接失败，不许静默跑出一个空结果")
  void emptySuffixDictionaryFailsFast() {
    Dictionary broken = new Dictionary(List.of(), List.of(), Map.of());

    assertThatThrownBy(() -> new EntityExtractor(broken))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("机构后缀为空");
  }

  /** 七类关系的词表（0.9.9 把受控关系从四类扩到七类，见 V118）。 */
  private static Dictionary dictSeven() {
    return new Dictionary(
        List.of("部", "局", "处", "科", "室", "中心", "集团", "公司", "委员会", "办公室"),
        List.of("经理", "主任", "部长", "总裁", "总经理", "主管", "专员"),
        Map.of(
            "隶属", "BELONGS_TO",
            "包括", "CONTAINS",
            "下属", "CONTAINS",
            "负责", "RESPONSIBLE_FOR",
            "是指", "DEFINES",
            "担任", "WORKS_AT",
            "属于", "PART_OF",
            "依据", "REFERENCES"));
  }

  @Test
  @DisplayName("任职：左端人名必须由 NER 给，规则层自己抽不出真实人名")
  void worksAtNeedsPersonOnTheLeft() {
    List<Relation> got =
        new EntityExtractor(dictSeven()).relations("张三担任信息技术中心主任。", Map.of("张三", "PERSON"));

    assertThat(got).contains(new Relation("WORKS_AT", "张三", "信息技术中心"));
  }

  @Test
  @DisplayName("★ 反证：不给人名时 WORKS_AT 一条都不该有 —— 否则就成了「收下了但没用」")
  void withoutKnownPersonThereIsNoWorksAt() {
    List<Relation> got = new EntityExtractor(dictSeven()).relations("张三担任信息技术中心主任。");

    assertThat(got).extracting(Relation::type).doesNotContain("WORKS_AT");
  }

  @Test
  @DisplayName("属于（PART_OF）：从部分指向整体，与 CONTAINS 方向相反")
  void partOfIsTheReverseOfContains() {
    List<Relation> got = new EntityExtractor(dictSeven()).relations("运维科属于信息技术中心。");

    assertThat(got).contains(new Relation("PART_OF", "运维科", "信息技术中心"));
  }

  @Test
  @DisplayName("依据（REFERENCES）：右端只能是书名号里的文书名")
  void referencesNeedsBookTitledDocument() {
    List<Relation> got = new EntityExtractor(dictSeven()).relations("财务资产部依据《固定资产管理办法》办理。");

    assertThat(got).contains(new Relation("REFERENCES", "财务资产部", "固定资产管理办法"));
  }

  @Test
  @DisplayName("★ #377：「下属」是上级包含下级（CONTAINS），曾经被抽成隶属、方向反了")
  void subordinateIsContainsNotBelongsTo() {
    List<Relation> got = new EntityExtractor(dictSeven()).relations("信息技术中心下属运维科。");

    assertThat(got).contains(new Relation("CONTAINS", "信息技术中心", "运维科"));
    assertThat(got).extracting(Relation::type).doesNotContain("BELONGS_TO");
  }

  @Test
  void ruleOutputAlsoGoesThroughTheStemCheck() {
    EntityExtractor.Dictionary dict =
        new EntityExtractor.Dictionary(List.of("部", "公司", "中心"), List.of(), Map.of());
    List<EntityExtractor.Candidate> out = new EntityExtractor(dict).extract("规范公司负责内部审计。");

    assertThat(out)
        .as(
            "★★ 剥掉后缀只剩一个动词的不是机构名 —— 这条红了就是规则那条路径又漏了词干检查"
                + "（2026-11-29 实测：库里还剩「规范公司」「评估内部」两条，而模型的同名写法已被挡住）")
        .noneMatch(c -> "ORG".equals(c.type()) && "规范公司".equals(c.name()));
  }

  @org.junit.jupiter.api.Test
  void namesStartingWithGuoSurviveUnlessTheyAreFragments() {
    var suffixes = java.util.List.of("部", "科", "室", "中心", "公司", "集团", "局", "委员会", "领导小组");
    // 真机构：国务院/国有/国家 之后跟的是政务词，必须留下
    org.assertj.core.api.Assertions.assertThat(EntityExtractor.tidyOrgName("国有独资公司", suffixes))
        .as("「国有…」是真机构 —— 把「国」当首字黑名单会一次砍掉九条（2026-11-29 黄金集实测 87.1%）")
        .isEqualTo("国有独资公司");
    org.assertj.core.api.Assertions.assertThat(EntityExtractor.tidyOrgName("国务院财政部", suffixes))
        .isEqualTo("国务院财政部");
    // 片段：从「中华人民共和国财政部」中间切出来的，必须丢
    org.assertj.core.api.Assertions.assertThat(EntityExtractor.tidyOrgName("国财政部", suffixes))
        .as("「国财政」不是任何机构 —— 它是长名字被切掉前半的残片")
        .isNull();
  }

  @org.junit.jupiter.api.Test
  void forcedOrganisationNamesAreExtracted() {
    // 用户要的「固定词表」：人事处、法务处这种不带默认后缀的机构。
    // 它们的实现方式是把这个词也喂进 orgSuffixes（抽取器的正则只认"以某后缀结尾"）。
    var dict =
        new EntityExtractor.Dictionary(
            java.util.List.of("部", "科", "室", "中心", "公司"),
            java.util.List.of(),
            java.util.Map.of(),
            java.util.List.of("张三"),
            java.util.List.of("人事处", "法务处"));
    var result = new EntityExtractor(dict).extract("人事处负责员工档案管理。法务处负责合同审核。张三任人事处主任。");

    org.assertj.core.api.Assertions.assertThat(result)
        .extracting(c -> c.type() + ":" + c.name())
        .as("★★ 这条红了就是「界面上配了强制词、抽取根本不认」—— 用户要的第一件事就是这个")
        .contains("ORG:人事处", "ORG:法务处", "PERSON:张三");
  }
}
