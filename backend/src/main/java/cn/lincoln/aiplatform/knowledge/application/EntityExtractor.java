package cn.lincoln.aiplatform.knowledge.application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 从中文制度文本里按**规则**抽取实体与受控关系（0.6.1）。
 *
 * <h2>为什么是规则不是 LLM</h2>
 *
 * <p>项目里 87849 个分段，逐段打一次模型是几十小时与一笔不小的 token；而收益只是 "查询里的实体名能扩召回"。更关键的是**可解释**：规则抽出来的每一条都能指着正则说
 * "它为什么在这里"，模型抽出来的不能。
 *
 * <h2>★ 词表全部由外部传入（{@link Dictionary}），这个类里没有一处业务词</h2>
 *
 * <p>用户 2026-11-11 的要求：「实体抽取的字典最好的话是可以配置的」「字典放到数据库里， 不是必须要重启才能生效的」。所以：
 *
 * <ul>
 *   <li>机构后缀、虚词排除表、关系标记词**都来自 {@link Dictionary}**，构造时传入。
 *   <li>字典来自数据库（`kb_entity_dict`），**按知识库配** —— "固定资产部"是某家公司的， "风险管理委员会"是另一家的，全局配置表做不到这件事。
 *   <li>改字典不需要重启：调用方每次按 `kbId` 取字典再构造本类。本类本身**无状态**。
 * </ul>
 *
 * <h2>精度从哪来</h2>
 *
 * <p>不是靠正则更聪明，是靠**两端都要在实体表里**才允许成边（见 {@link #relations}）。 中文里"把普通名词当实体"是最主要的误抽来源，实体表一旦限定范围，关系抽取的精度
 * 会从六成涨到八成以上 —— 这条是设计前提，不是实现细节。
 *
 * <h2>我不做的那两件事（写在这里，免得后来人以为漏了）</h2>
 *
 * <ol>
 *   <li><b>不抽编号列表的层级</b>（"一、总则"）。那是<b>排版层级</b>不是语义关系， 分段与标题层级已经处理了它；把它当关系会把目录结构写进图里。
 *   <li><b>不把动宾短语当实体</b>。"负责固定资产的购置"里的"购置"不是实体，右端是 动宾短语时只记日志不入库。这条是误抽率最高的地方。
 * </ol>
 *
 * <p>★ 这一版**不写库、不接检索**：它只回答"这段文本里有哪些实体、它们之间有什么 关系"。落库与扩召回在后续小节分别做，各自有各自的判据。
 */
public final class EntityExtractor {

  /**
   * 中文虚词：机构名的前缀**不能**包含它们。
   *
   * <p>★ 它们不是可配置项，是**语言的常量**。不排除会跨词吞并： {@code 固定资产的归口管理部门是财务资产部} 会被抽成 {@code 固定资产的归口管理部} 与 {@code
   * 门是财务资产部} —— 两个都不对， 而且它们都会进实体表，后面的关系抽取就整条错位。 这是实测踩出来的（{@code EntityExtractorTest} 第一版两条用例红在这里）。
   */
  private static final String VIRTUAL_WORDS = "的了是在和与及或对为把被将由按据";

  private static final String HEAD_CHARS = "[^\\s，。；：、（）()《》\\u201c\\u201d" + VIRTUAL_WORDS + "]";

  /** 制度文书名（书名号包着的）。★ 书名号本身是常量，不是词表。 */
  /**
   * 标记词两侧各看多远找机构名。
   *
   * <p>取 20 个字符：制度文档里「综合部隶属财务资产部」这类紧邻句远短于它，而 拉太宽会把上一句话的机构捞进来（「财务部负责…。综合部隶属财务资产部。」里 前者不该是 from）。20
   * 是一个够用又不越句的量。
   */
  private static final int RELATION_WINDOW = 20;

  /**
   * 窗口的**句读边界** —— 关系的两端必须在同一句里。
   *
   * <p>★ 为什么要有它（2026-11-29 第 2 步）：旧的 20 字窗口不看标点， 「财务资产部负责全面预算管理。预算科负责年度预算编制。」里 「财务资产部 负责」的右侧 20
   * 字内含「预算科」⇒ 抽出一条 `财务资产部 --负责--> 预算科`，语义完全反了，而且它**看起来和正确边一模一样** （同样带原文出处、同样有置信度）。实测同一批 21
   * 篇里这类错边占坏边的一半。
   */
  private static final String SENTENCE_STOPS = "。；！？\n";

  /**
   * 受控关系的**两端类型约束**（2026-11-28 加）。
   *
   * <p>★ 加一类关系，必须同时说清"两端各是什么"。只有标记词、没有端类型，等于允许 「负责固定资产的购置」这种动宾短语当右端 —— 那是规则抽取最容易出错的地方。
   *
   * <p>七类里：`BELONGS_TO` / `CONTAINS` / `PART_OF` 是组织间；`WORKS_AT` 是人与组织 （人 →
   * 组织，方向与句子里的"张三任信息中心主任"一致）；`REFERENCES` 是"谁依据了哪份文书" （文书必须带书名号，那是 {@link #DOC} 抽出来的）。
   */
  private record Shape(Set<String> fromTypes, Set<String> toTypes) {}

  private static final Shape ORG_TO_ORG = new Shape(Set.of("ORG"), Set.of("ORG"));

  /**
   * 职责：动宾短语里的宾语（"财政部主管全国企业会计工作" ⇒ "全国企业会计工作"）。
   *
   * <p>★ 为什么要把职责立成一类实体，而不是让关系右端直接吃动宾短语：{@link #relations} 的右端必须是 {@link #extract}
   * 认得出来的实体，否则「负责固定资产的购置」这种整句都会被当成右端 —— 那是规则抽取 最容易出的错（见类注释第 2 条）。先立成实体，关系引擎一行都不用改，而且职责本身也是知识库里要能查到的
   * 东西（"这个部门都管哪些事"就是这个查询）。
   *
   * <p>★ 真实语料读数（20 篇法规、17.6 万字）：机构名后面跟的绝大多数是「应当 / 可以」（66 / 10 次）， 「负责」只有 5 次 ——
   * 法规是义务规范，不是组织关系网。所以要能从这类材料里抽出东西，靠的是 「机构 + 动词 + 宾语」这一侧，而不是给标记词表加词。
   */
  private static final String MISSION = "MISSION";

  private static final Map<String, Shape> SHAPES =
      Map.of(
          "BELONGS_TO",
          ORG_TO_ORG,
          "CONTAINS",
          ORG_TO_ORG,
          "PART_OF",
          ORG_TO_ORG,
          "RESPONSIBLE_FOR",
          new Shape(Set.of("ORG", "PERSON"), Set.of("ORG", "PERSON", MISSION)),
          "DEFINES",
          new Shape(Set.of("ORG", "TERM"), Set.of("TERM")),
          "WORKS_AT",
          new Shape(Set.of("PERSON"), Set.of("ORG")),
          "REFERENCES",
          new Shape(Set.of("ORG", "DOC"), Set.of("DOC")));

  private static final Pattern DOC = Pattern.compile("《([^《》]{2,40})》");

  /** 人员：职务词在名字后面（"张伟经理"这种中式写法）。★ 职务词可配（见字典的 `PERSON_TITLE`）。 */
  private static final Pattern PERSON_TAIL = Pattern.compile("([\\u4e00-\\u9fa5]{2,4}(%s))");

  /** 职责动词 → 抽它后面的宾语。这套词表来自真实语料的动词分布（管理 419 / 监督 230 / 组织 158 / 履行 139 / 负责 134 / 制定 130 …）。 */
  private static final Pattern MISSION_TAIL =
      Pattern.compile(
          "(?:负责|主管|管理|监督|指导|组织|实施|审批|审核|备案|制定|发布|执行|承担|履行|领导|统筹|协调|检查|考核|认定|处理)"
              + "([\\u4e00-\\u9fa5]{2,20})");

  /** 宾语在句读处收住 —— 这样断开的是完整的宾语（"负责安全生产工作。其他" ⇒ "安全生产工作"）。 */
  private static final String MISSION_HARD_STOP = "，。；：、（）()";

  /** 在虚词处断开说明后面还有中心词，取到的只是定语（"负责固定资产的购置" ⇒ "固定资产" 是定语， 真正的事是"购置"）。这类直接跳过 —— 宁可少一条，不要拿一个定语当职责。 */
  private static final String MISSION_SOFT_STOP = "的了和与或等";

  /** 宾语里出现这些词 ⇒ 它是机构不是职责（"管理部门根据本法…" 里的"管理部门"）。 */
  private static final Set<String> MISSION_ORG_WORDS =
      Set.of("部门", "机关", "单位", "委员会", "机构", "政府", "公司", "中心", "办公室", "管理局", "法院", "检察院");

  /** 这些泛词单独成词时不是职责（"承担责任" / "履行义务" / "负责工作"）。 */
  private static final Set<String> MISSION_VAGUE =
      Set.of(
          "责任", "机制", "行为", "作用", "职责", "义务", "权利", "规定", "办法", "制度", "标准", "工作", "法定职责", "法定权限",
          "有关工作", "相关工作");

  /**
   * 以这些词**收尾**的宾语是泛词，不是一条能执行的职责。
   *
   * <p>★ 为什么不并进 {@link #MISSION_VAGUE}（整词相等）：`检查结论`、`处理情况` 这类是 「修饰语 + 泛词」的组合，整词表永远列不完；而只判结尾又太狠 ——
   * `全国企业会计信息化工作` 以「工作」结尾，可它是一条真职责。两件事分开做才都不误伤。
   */
  private static final Set<String> MISSION_VAGUE_TAIL =
      Set.of("结论", "情况", "事项", "问题", "水平", "能力", "意见", "因素");

  /**
   * 宾语**不许以**这些动词开头。尾字黑名单管的是「抓住动词本身」， 这张表管的是「抓住动词 + 它的宾语」——`拟定董事`、`组织农村生活废弃物的处置工作`
   * 都是把动词当成了职责名的一部分（2026-11-29 第 3 步）。
   */
  private static final Set<String> MISSION_HEAD_VERB =
      Set.of(
          "拟定", "组织", "实施", "开展", "推动", "加强", "建立", "完善", "保障", "促进", "推进", "落实", "承担", "履行", "执行",
          "监督", "检查", "管理", "负责", "统筹", "协调", "指导", "处理", "审核", "审批", "认定", "考核", "主持", "参加", "报告",
          "解释", "发布", "制定", "规范", "维护");

  /**
   * 宾语**不许以**这些字开头 —— 它们是功能词，跟在动词后面说明抓到的不是名词短语。
   *
   * <p>实测坏样本（2026-11-29，21 篇法规 17 条机构→职责边里有 12 条是这类）： 「财政部 负责 **人**报告」「考核委员会 负责 **人**员」「门内部 负责
   * **人**负直接领导责任」 —— 规则把「对/由/将」后面的第一个字一起吃进来了。
   */
  private static final String MISSION_HEAD_STOP = "人的了在对由将被经按以于与和或等其该本各并就则不没有把将";

  /** 宾语**不许以**这些动词收尾 —— 那样抓住的是动词本身，不是它支配的职责。 */
  private static final Set<String> MISSION_TAIL_VERB =
      Set.of(
          "制定", "检查", "解释", "审批", "审核", "处理", "监督", "执行", "负责", "组织", "实施", "报告", "主持", "参加", "承担",
          "履行", "指导", "协调", "考核", "认定");

  /** 术语：带引号的专有说法（"三重一大"）。 */
  private static final Pattern TERM = Pattern.compile("[\"\\u201c]([^\"\\u201d]{2,16})[\"\\u201d]");

  /** 机构名正则：{@code HEAD_CHARS{2,12}} + 任一后缀。后缀表可配。 */
  private final Pattern org;

  /** 职务词 → 用于 {@link #PERSON_TAIL}。 */
  private final Pattern person;

  /** 标记词 → 受控关系名。可配（`kb_entity_dict` 的 `RELATION_MARK` 行）。 */
  private final Map<String, String> relationMarks;

  /** 要去掉的机构后缀（别名归一用）。默认取 {@link Dictionary#orgSuffixes()}。 */
  private final List<String> strippableSuffixes;

  /** 机构强制词：精确匹配，不经后缀推断。 */
  private final List<String> forcedOrgs;

  /**
   * 人名强制词表（{@code kb_entity_dict.kind = 'PERSON_NAME'}）。
   *
   * <p>★ 它和 {@code personTitles}（头衔）是两件事：头衔靠「张伟经理」这种结构认出名字， 而「张三」「李四」光秃秃地出现在正文里时，规则层没有任何依据 ——
   * 只能由人明确列出来。 用户 2026-11-29 的原话：「人名增加 张三 李四这样的，完整词表」。
   */
  private final List<String> forcedPersons;

  public EntityExtractor(Dictionary dictionary) {
    if (dictionary.orgSuffixes().isEmpty()) {
      throw new IllegalArgumentException("字典里机构后缀为空：抽取器会一个实体都抽不出来");
    }
    this.forcedPersons = List.copyOf(dictionary.personNames());
    String suffixAlt =
        dictionary.orgSuffixes().stream()
            // 长的排前面：`办公室` 必须先于 `室` 匹配，否则会先吃掉 `室`
            .sorted((a, b) -> Integer.compare(b.length(), a.length()))
            .map(Pattern::quote)
            .collect(Collectors.joining("|"));
    // ★ 关系标记词的首字必须从机构名的字符集里排掉。
    //
    // 反例（这个测试就是被它弄红的）：`综合部隶属财务资产部` 里「隶」是一个合法汉字，
    // 而「隶属财务资产部」以「部」结尾 ⇒ 整段被抽成一个机构名，于是 `relations` 里
    // "两端都必须已在实体表里"的门永远等不到 `财务资产部`，一条边都产不出来。
    //
    // 这是"词表驱动"该付的代价：字符集放宽能多抽到真机构，但会把标记词也吃进去。
    // 处置不是把字符集收窄回白名单（那会漏掉大量真机构），而是**只排掉我们已知的
    // 标记词首字** —— 它们本来就只作连接词用，不可能是机构名的第一个字。
    String headChars = HEAD_CHARS;
    if (!dictionary.relationMarks().isEmpty()) {
      // HEAD_CHARS 是 `[^…]` 形状（以 `]` 收尾）⇒ 把字面字符直接插在 `]` 之前即可。
      // ★ 不能在这里用 Pattern.quote：字符类里塞 `\Q…\E` 会让整类失效（实测抽到 0 个实体）。
      StringBuilder excluded = new StringBuilder();
      for (String mark : dictionary.relationMarks().keySet()) {
        // ★ 排掉整条标记词的**每一个字**，不只是首字。
        // 只排首字时 `隶属财务资产部` 会退化成 `属财务资产部`（"属"仍被当机构名开头），
        // 于是 `relations` 还是等不到 `财务资产部`。
        for (char c : mark.toCharArray()) {
          excluded.append(c);
        }
      }
      if (excluded.length() > 0) {
        int close = headChars.lastIndexOf(']');
        headChars = headChars.substring(0, close) + excluded + headChars.substring(close);
      }
    }
    this.org = Pattern.compile("(" + headChars + "{2,12}?(?:" + suffixAlt + "))");

    if (dictionary.personTitles().isEmpty()) {
      this.person = null;
    } else {
      String titleAlt =
          dictionary.personTitles().stream()
              .sorted((a, b) -> Integer.compare(b.length(), a.length()))
              .map(Pattern::quote)
              .collect(Collectors.joining("|"));
      this.person = Pattern.compile(String.format(PERSON_TAIL.pattern(), titleAlt));
    }

    this.relationMarks = Map.copyOf(dictionary.relationMarks());
    this.strippableSuffixes = List.copyOf(dictionary.orgSuffixes());
    this.forcedOrgs =
        dictionary.orgNames() == null ? List.of() : List.copyOf(dictionary.orgNames());
  }

  /**
   * 从一段正文里抽实体。
   *
   * <p>返出去重后的列表，顺序按首次出现 —— 调用方要按出现顺序落库（时间戳同批）。
   *
   * <p>★ 只做**抽取**，不做消歧：同一个"财务部"在本文里出现三次，这里给三条， 归并是别名表的事（`kb_entity_alias` 的 `unique(kb_id,
   * alias_name)`）。
   */
  public List<Candidate> extract(String text) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    Set<String> seen = new LinkedHashSet<>();
    List<Candidate> result = new ArrayList<>();
    collect(org, "ORG", text, seen, result);
    collect(DOC, "DOC", text, seen, result);
    if (person != null) {
      collect(person, "PERSON", text, seen, result);
    }
    // ★ 机构强制词也走精确匹配（2026-11-29）：正则要求至少一个字前缀，
    //   "人事处负责…" 这种句首写法匹配不到，塞进 orgSuffixes 是不行的。
    collectNamed(text, "ORG", forcedOrgs, seen, result);
    collectNamed(text, "PERSON", forcedPersons, seen, result);
    collect(TERM, "TERM", text, seen, result);
    collectMission(text, seen, result);
    return List.copyOf(result);
  }

  /**
   * 机构名**不许以**这些字开头 —— 它们出现在机构名前面说明抓到的是句子的连接词。
   *
   * <p>实测坏样本（2026-11-29）：`不能处`（原文「不能处…」）、`可以并处`（「可以并处罚款」）、 `法给予处`（「依法给予处分」被截）。这三个词连「是机构吗」都算不上，却因为后缀
   * 「处」被机构正则收下，进了库还会被当成关系的一端。
   */
  /** 以「国」开头时，第二字必须是这些才算机构名（国务院 / 国有 / 国家 / 国民 / 国土 / 国防 / 国税 / 国资）。 */
  private static final String ORG_GUO_TAILS = "务有家民土防税资";

  private static final String ORG_HEAD_STOP = "不没可应并且或及的了在对由将被经按以于与和等其该本各就则有把将门确范估明地者立时理法期易报";

  /**
   * 机构名清洗：全角空格之后的才是真名字，首尾标点去掉。
   *
   * <p>`二条**　国务院有关部`（原文「第二条 …　国务院有关部门」）就是这样：NER 把前一句的 「二条」连同两个星号与一个全角空格一起圈了进来。
   */
  /**
   * 词干（去掉机构后缀后的部分）以这些二元组开头的，不是机构名。
   *
   * <p>2026-11-29 用 21 篇真实法规回测出来的：NER 的机构名边界会把左边的动词圈进来 ——
   * 「明确了公司……」切出「明确公司」、「规范公司治理」切出「规范公司」、「评估内部控制」切出 「评估内部」。这三条都以正确的机构后缀收尾、长度也够，只看后缀或只看长度都放它们过；
   * 唯一共同的破口是**剥掉后缀之后剩下的是一个动词**。
   */
  private static final java.util.Set<String> ORG_STEM_STOPS =
      java.util.Set.of(
          "明确", "规范", "评估", "拟定", "组织", "管理", "实施", "建立", "完善", "加强", "保障", "促进", "推进", "落实", "监督",
          "检查", "审批", "审核", "认定", "处理", "执行", "制定", "解释", "维护", "开展", "推动", "指导", "协调", "考核", "主持",
          "参加", "报告", "负责", "有关", "相关", "上述", "修改", "鼓励", "发行", "复制", "代表", "清理", "提升", "收到", "要求",
          "违反", "扩大", "变更", "损害", "决定", "同意", "制订", "报经", "组成", "发生", "年度", "县级以上", "行政法", "法律规",
          "公司法", "公司董", "独立董", "股东要", "股东共", "二十日", "健全完", "还应当", "企业应", "国有企业", "董事因", "非财务",
          "业病");

  /** 机构名的最大长度。超过这个长度几乎一定是两三个名字被 NER 拼在了一起。 */
  private static final int ORG_MAX_LENGTH = 12;

  /**
   * 修剪并校验一个机构名：返回 {@code null} 表示这个名字不该当机构名用。
   *
   * <p>★ 它同时作用于**模型产出**与**规则产出**。此前只有规则那一侧做过边界清理（{@link #tidyOrg}），模型给出的名字原样入库 ——
   * 于是「门内部」「明确公司」「评估内部」这些 半截词成了图里的点，还带着正确的后缀与出处，看起来和真的机构一模一样。
   *
   * @param suffixes 该库配置的机构后缀（{@code kb_entity_dict}），用来剥出词干
   */
  /**
   * 这个名字是不是以「动词 / 功能词」开头 —— 也就是它更像是从一句话里截出来的，而不是一个机构名。
   *
   * <p>★ 存在的理由：{@code EntityQualityScanner} 要判断「长短两种写法里哪个是多的」。 光看"长名以短名结尾"不够 —— `卫生行政部` 比 `行政部`
   * 长，但**短的那个才是噪声**。 所以再看一眼长名多出来的那截是不是以动词开头（`鼓励上市公司`、`立股份有限公司`、`修改公司`）。
   *
   * <p>★ 表与 {@link #ORG_STEM_STOPS} / 抽取时的判据同源：不另立一份，否则又会分叉。
   */
  public static boolean startsWithVerbOrFunctionWord(String name) {
    if (name == null || name.length() < 2) {
      return false;
    }
    if (ORG_HEAD_STOP.indexOf(name.charAt(0)) >= 0) {
      return true;
    }
    String head = name.substring(0, Math.min(2, name.length()));
    return MISSION_HEAD_VERB.contains(head)
        || ORG_STEM_STOPS.contains(head)
        || "县级以上".startsWith(head)
        || "者".equals(head.substring(0, 1))
        || "地".equals(head.substring(0, 1))
        || "时".equals(head.substring(0, 1));
  }

  public static String tidyOrgName(String name, java.util.List<String> suffixes) {
    if (name == null) {
      return null;
    }
    String tidied = tidyOrg(name);
    if (tidied.length() < 3 || tidied.length() > ORG_MAX_LENGTH) {
      return null;
    }
    if (ORG_HEAD_STOP.indexOf(tidied.charAt(0)) >= 0) {
      return null;
    }

    // ★ 「国」这个首字单独处理（2026-11-29 黄金集实测）：`国财政部` 是从「中华人民共和国财政部」
    //   中间切出来的，而「国务院 / 国有 / 国家」都是真机构的开头 —— 一刀切会砍掉九条真的（存活率 87.1%）。
    if (tidied.charAt(0) == '国' && ORG_GUO_TAILS.indexOf(tidied.charAt(1)) < 0) {
      return null;
    }
    String stem = tidied;
    for (String suffix : suffixes) {
      if (!suffix.isEmpty() && tidied.endsWith(suffix) && tidied.length() > suffix.length()) {
        stem = tidied.substring(0, tidied.length() - suffix.length());
        break;
      }
    }
    if (stem.length() >= 2 && ORG_STEM_STOPS.contains(stem.substring(0, 2))) {
      return null;
    }
    return tidied;
  }

  private static String tidyOrg(String name) {
    int gap = name.lastIndexOf('\u3000');
    String trimmed = gap >= 0 ? name.substring(gap + 1) : name;
    int from = 0;
    int to = trimmed.length();
    while (from < to && !Character.isLetter(trimmed.charAt(from))) {
      from++;
    }
    while (to > from && !Character.isLetter(trimmed.charAt(to - 1))) {
      to--;
    }
    return trimmed.substring(from, to).strip();
  }

  /**
   * 强制词表：文本里出现就算，不看后缀、不看头衔、不看上下文。
   *
   * <p>这是"人说了算"的那一层 —— 前面所有判据（后缀 / 词干 / 长度 / 头衔）都是**猜**， 而这一层是**告知**。它排在最前，于是同一个名字既被猜中又被列出时，`seen`
   * 只留一条。
   */
  private void collectNamed(
      String text, String type, List<String> names, Set<String> seen, List<Candidate> out) {
    for (String name : names) {
      if (name == null || name.isEmpty() || !text.contains(name)) {
        continue;
      }
      if (seen.add(type + ":" + name)) {
        out.add(new Candidate(type, name));
      }
    }
  }

  private void collect(
      Pattern pattern, String type, String text, Set<String> seen, List<Candidate> out) {
    Matcher matcher = pattern.matcher(text);
    while (matcher.find()) {
      String name = matcher.group(1).strip();
      if (name.isEmpty()) {
        continue;
      }
      if ("ORG".equals(type)) {
        // ★ 规则产出与模型产出走同一条边界判据。此前这里只有 tidyOrg + 首字黑名单，
        //   于是「规范公司」「评估内部」这类"剥掉后缀剩一个动词"的名字照样入库
        //   （2026-11-29 实测：还剩这两个，而模型的同名写法已被 tidyOrgName 挡住）。
        String tidy = tidyOrgName(name, strippableSuffixes);
        if (tidy == null) {
          continue;
        }
        name = tidy;
      }
      // 去重键带类型：同名既可能是机构也可能是术语，混在一起会把两类合成一条
      if (seen.add(type + ":" + name)) {
        out.add(new Candidate(type, name));
      }
    }
  }

  /**
   * 抽职责：动宾短语里的宾语，切成实体。
   *
   * <p>三道过滤都来自真实语料的读数：① 宾语里带机构词的是机构（"管理部门"）② 泛词不是职责 （"承担责任"）③ 切完不足 2 个字或超过 18 个字的不当成词（那是半句话）。
   */
  private void collectMission(String text, Set<String> seen, List<Candidate> out) {
    Matcher matcher = MISSION_TAIL.matcher(text);
    while (matcher.find()) {
      String tail = matcher.group(1);
      int cut = tail.length();
      boolean truncated = false;
      for (int i = 0; i < tail.length(); i++) {
        char c = tail.charAt(i);
        if (MISSION_HARD_STOP.indexOf(c) >= 0) {
          cut = i;
          break;
        }
        if (MISSION_SOFT_STOP.indexOf(c) >= 0) {
          // ★ `cut = i` 这一行原来漏了：软停只设了 truncated、没设截断位置，
          //   于是 `substring(0, cut)` 取到的仍是整段 —— 「截断」这件事从来没发生，
          //   注释写着截断而代码在用整段（2026-11-29 修判据时才发现）。
          truncated = true;
          cut = i;
          break;
        }
      }
      // ★ 软停改成"在这里截断"而不是"整条丢掉"：`全面预算管理**与**资金调度` 的前半段
      //   「全面预算管理」本来是一条完整职责，旧写法把整条扔了（2026-11-29 修的第二个观感问题）。
      if (truncated && cut < tail.length() && tail.charAt(cut) == '的') {
        // ★ 截在「的」上说明后面还有中心词：`固定资产的购置` 里「固定资产」是定语，
        //   把它当职责写进库里就是一句假知识（2026-11-29 的回归判据抓到的）。
        continue;
      }
      String name = tail.substring(0, cut).strip();
      if (name.length() < 3 || name.length() > 18) {
        continue;
      }
      if (MISSION_HEAD_STOP.indexOf(name.charAt(0)) >= 0) {
        continue;
      }
      if (MISSION_TAIL_VERB.contains(name.substring(name.length() - 2))) {
        continue;
      }
      if (MISSION_HEAD_VERB.contains(name.substring(0, 2))) {
        continue;
      }
      if (MISSION_VAGUE.contains(name)) {
        continue;
      }
      if (MISSION_VAGUE_TAIL.stream().anyMatch(name::endsWith)) {
        continue;
      }
      if (MISSION_VAGUE.contains(name)) {
        continue;
      }
      if (MISSION_ORG_WORDS.stream().anyMatch(name::contains)) {
        continue;
      }
      if (seen.add(MISSION + ":" + name)) {
        out.add(new Candidate(MISSION, name));
      }
    }
  }

  /**
   * 从一段正文里抽受控关系。
   *
   * <p>★ 右端如果是**动宾短语**（"负责固定资产的购置"），这条边不入库 —— 见类注释 第 2 条。判断方式是"右端抽不出实体"：它不在 {@link #extract}
   * 的结果里，就不成边。
   *
   * <p>所以这个方法内部先跑一次 {@code extract}，用它的名字集合过滤两端。**过滤不是 可选项**：不过滤就是把"负责"后面任何一段字都当尾实体，那是规则抽取最常见的坑。
   *
   * <p>★ 标记词来自字典：用户加一个词，必须同时说清它映射到哪个受控关系 （`kb_entity_dict.relation` 非空即 {@code
   * RELATION_MARK}），否则"加了词但不知道 加成了什么"，比不让他加更糟。
   */
  public List<Relation> relations(String text) {
    return relations(text, Map.of());
  }

  /**
   * 用**外部给的实体集合**抽关系（2026-11-28 加，为 `WORKS_AT` 与 `REFERENCES` 铺路）。
   *
   * <p>★ 为什么需要这个重载：本类自己 {@link #extract} 抽得出 ORG / DOC / TERM，但**抽不出真实人名** ——
   * 它只认「张伟经理」这种职务词在名字后面的写法（`PERSON_TAIL`），而制度文里更常见的是 「张三任信息中心主任」。人名要靠 NER 模型给（`OnnxNerRecognizer` 的
   * `PERSON`，实测 F1 98.7%）。
   *
   * <p>不传这份集合的后果不是"少抽几条"，而是 `WORKS_AT`（人 → 组织）**一条都抽不到**： 左端在人名上永远找不到符合类型的实体。那正是"收下了但没用"的形态 ——
   * 标记词加了、 约束放了，读数还是 0，而且没有任何报错。
   *
   * @param knownTypes 外部识别出来的「实体名 → 类型」；与规则自己抽到的合并，同名的类型取并集
   */
  public List<Relation> relations(String text, Map<String, String> knownTypes) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    // 名字 → 它可能是哪些类型（同名既可能是机构也可能是术语，见 extract 的去重键）
    Map<String, Set<String>> typesByName = new LinkedHashMap<>();
    // 先放外部给的（NER 的模型置信度高于规则），再补规则自己抽到的（书名号文书名等）
    knownTypes.forEach(
        (name, type) -> {
          if (name != null && !name.isBlank() && type != null) {
            typesByName.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(type);
          }
        });
    for (Candidate candidate : extract(text)) {
      typesByName
          .computeIfAbsent(candidate.name(), k -> new LinkedHashSet<>())
          .add(candidate.type());
    }
    List<Relation> result = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (Map.Entry<String, String> mark : relationMarks.entrySet()) {
      Shape shape = SHAPES.getOrDefault(mark.getValue(), ORG_TO_ORG);
      // ★ 不能用一个"(实体)(标记词)(实体)"的正则整体匹配：那种写法把"哪一部分是实体"
      // 交给正则去猜，而标记词的位置其实是确定的。改成**先定位标记词，再在它左右的
      // 窗口里各找最近的一个实体名**，并且按关系类型分别限定两端允许的类型。
      int at = text.indexOf(mark.getKey());
      while (at >= 0) {
        int toStart = at + mark.getKey().length();
        String from = nearestNameBefore(text, at, typesByName, shape.fromTypes());
        String to = nearestNameAfter(text, toStart, typesByName, shape.toTypes());
        if (from != null
            && to != null
            && !from.equals(to)
            && seen.add(mark.getValue() + "|" + from + "|" + to)) {
          result.add(new Relation(mark.getValue(), from, to));
        }
        at = text.indexOf(mark.getKey(), toStart);
      }
    }
    return List.copyOf(result);
  }

  private static int lastSentenceStop(String window) {
    for (int i = window.length() - 1; i >= 0; i--) {
      if (SENTENCE_STOPS.indexOf(window.charAt(i)) >= 0) {
        return i;
      }
    }
    return -1;
  }

  private static int firstSentenceStop(String window) {
    for (int i = 0; i < window.length(); i++) {
      if (SENTENCE_STOPS.indexOf(window.charAt(i)) >= 0) {
        return i;
      }
    }
    return -1;
  }

  /**
   * 标记词左侧窗口里**最靠右**的、类型在 {@code allowed} 里的实体名。
   *
   * <p>用的是"候选名在窗口里最后出现的位置"，不是再跑一遍正则 —— 这样"哪个名字算实体"与 {@link #extract} 完全一致，不会出现"抽取认为它是实体、关系这边不认"的分裂。
   */
  private String nearestNameBefore(
      String text, int markStart, Map<String, Set<String>> typesByName, Set<String> allowed) {
    int from = Math.max(0, markStart - RELATION_WINDOW);
    String window = text.substring(from, markStart);
    // 只看同一句里的字：窗口里若还有句读，从最后一个句读之后开始看
    int lastStop = lastSentenceStop(window);
    if (lastStop >= 0) {
      window = window.substring(lastStop + 1);
    }
    String best = null;
    int bestAt = -1;
    for (Map.Entry<String, Set<String>> entry : typesByName.entrySet()) {
      if (entry.getValue().stream().noneMatch(allowed::contains)) {
        continue;
      }
      int at = window.lastIndexOf(entry.getKey());
      if (at < 0) {
        continue;
      }
      // 位置更靠右的优先；同一位置取更长的名字（"财务资产部"优先于"资产部"）
      if (at > bestAt
          || (at == bestAt && best != null && entry.getKey().length() > best.length())) {
        best = entry.getKey();
        bestAt = at;
      }
    }
    return best;
  }

  /** 标记词右侧窗口里**最靠左**的、类型在 {@code allowed} 里的实体名。 */
  private String nearestNameAfter(
      String text, int markEnd, Map<String, Set<String>> typesByName, Set<String> allowed) {
    int to = Math.min(text.length(), markEnd + RELATION_WINDOW);
    String window = text.substring(markEnd, to);
    // 同上：右侧窗口在第一个句读处收住，别把下一句的主语抓成宾语
    int firstStop = firstSentenceStop(window);
    if (firstStop >= 0) {
      window = window.substring(0, firstStop);
    }
    String best = null;
    int bestAt = Integer.MAX_VALUE;
    for (Map.Entry<String, Set<String>> entry : typesByName.entrySet()) {
      if (entry.getValue().stream().noneMatch(allowed::contains)) {
        continue;
      }
      int at = window.indexOf(entry.getKey());
      if (at < 0) {
        continue;
      }
      if (at < bestAt
          || (at == bestAt && best != null && entry.getKey().length() > best.length())) {
        best = entry.getKey();
        bestAt = at;
      }
    }
    return best;
  }

  private String suffixAlt() {
    return strippableSuffixes.stream()
        .sorted((a, b) -> Integer.compare(b.length(), a.length()))
        .map(Pattern::quote)
        .collect(Collectors.joining("|"));
  }

  /**
   * 生成一个名字的别名候选（不含原名本身）。
   *
   * <p>★ 只做**机械变换**：去机构后缀、全半角归一、去空格。**不做编辑距离**—— "财务部"与"财务资产部"差三个字，靠距离判它们是不是同一个实体，误合并率太高，
   * 而那类合并会直接改变权限归属（`kb_entity` 带 `kb_id`）。编辑距离那条路留给 "只标疑似、不合"，且必须有人确认。
   */
  public List<String> aliasCandidates(String name) {
    if (name == null || name.isBlank()) {
      return List.of();
    }
    String normalized = normalize(name);
    Set<String> out = new LinkedHashSet<>();
    for (String suffix : strippableSuffixes) {
      if (normalized.length() > suffix.length() + 1 && normalized.endsWith(suffix)) {
        out.add(normalized.substring(0, normalized.length() - suffix.length()));
      }
    }
    out.remove(normalized);
    return List.copyOf(out);
  }

  /** 全半角与空白的归一。★ 不做繁简转换：那是另一件事，且要词表。 */
  private String normalize(String raw) {
    String s = raw.strip().replace("　", "").replace(" ", "");
    StringBuilder sb = new StringBuilder(s.length());
    for (char c : s.toCharArray()) {
      // 全角 ASCII（！到 ～）压回半角；中文标点不在这个区间，不受影响
      if (c >= '\uFF01' && c <= '\uFF5E') {
        sb.append((char) (c - 0xFEE0));
      } else {
        sb.append(c);
      }
    }
    return sb.toString().toUpperCase(Locale.ROOT);
  }

  /**
   * 抽取用的词表。**来自数据库**（`kb_entity_dict`），按知识库取。
   *
   * <p>★ 三个字段都可配，且都不需要重启：调用方每次按 {@code kbId} 取一份新的来构造 {@link EntityExtractor}。
   *
   * @param orgSuffixes 机构后缀（部 / 局 / 中心 …）。为空时构造直接抛错 —— 没有后缀 就一个机构名都抽不出来，那是配置错误，不该静默跑出一个空结果
   * @param personTitles 职务词（经理 / 主任 …）。空表示这个库不抽人员
   * @param relationMarks 标记词 → 受控关系名（七类，见 {@link #SHAPES}：`BELONGS_TO` / `CONTAINS` / `PART_OF` /
   *     `RESPONSIBLE_FOR` / `DEFINES` / `WORKS_AT` / `REFERENCES`）
   */
  public record Dictionary(
      List<String> orgSuffixes,
      List<String> personTitles,
      Map<String, String> relationMarks,
      List<String> personNames,
      List<String> orgNames) {

    /** 兼容构造器：不配人名清单时一切照旧（含所有既有测试与内置字典）。 */
    public Dictionary(
        List<String> orgSuffixes, List<String> personTitles, Map<String, String> relationMarks) {
      this(orgSuffixes, personTitles, relationMarks, List.of(), List.of());
    }

    /** 兼容构造器：不配机构强制词时交给后缀推断。 */
    public Dictionary(
        List<String> orgSuffixes,
        List<String> personTitles,
        Map<String, String> relationMarks,
        List<String> personNames) {
      this(orgSuffixes, personTitles, relationMarks, personNames, List.of());
    }

    public Dictionary {
      orgSuffixes = List.copyOf(orgSuffixes);
      personTitles = List.copyOf(personTitles);
      relationMarks = Map.copyOf(relationMarks);
      personNames = List.copyOf(personNames);
    }
  }

  /** 抽出来的实体候选。{@code type} 取 {@code ORG|PERSON|DOC|TERM|OTHER}。 */
  public record Candidate(String type, String name) {}

  /**
   * 一条受控关系。{@code type} 取 {@code
   * BELONGS_TO|CONTAINS|PART_OF|RESPONSIBLE_FOR|DEFINES|WORKS_AT|REFERENCES}。
   */
  public record Relation(String type, String from, String to) {}
}
