package cn.lincoln.aiplatform.knowledge.application;

import cn.lincoln.aiplatform.knowledge.domain.EntityDictionaryPort;
import cn.lincoln.aiplatform.knowledge.domain.EntityRelationRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityRepository.Entity;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 图谱质量扫描：把「抽错了」从感觉变成一张能数的清单。
 *
 * <p>★ 为什么要它。此前每一轮改规则，判断有没有变好靠的是「总量 + 抓几个名字看一眼」—— 而那个信号同时受三件事干扰（改了规则 / 抽取还没跑完 / 上一轮的副作用），所以「提升了」这句话
 * 一直说不实。扫描器把「哪一条不对、为什么不对」摊开，改完前后比同一张清单。
 *
 * <p>★ 判据只认一件事：这条名字**过不过得了抽取自己的判据**。所以 E1/E2/E3 三类直接调 {@link
 * EntityExtractor#tidyOrgName}（那正是抽取时用的函数），不另写一套 —— 两处各写一份是 这个项目反复栽的坑（{@code #40} / {@code #376} /
 * {@code #368} / {@code #378}）。 库里存着一条按现在的规则抽不出来的名字，含义很明确：它是旧规则或旧模型放进来的。
 */
@Component
public class EntityQualityScanner {

  /** 扫一遍最多取这么多条实体（913 条的库全取也够快，这个上限只是防止超大库把内存吃掉）。 */
  private static final int ENTITY_CAP = 20000;

  private final EntityRepository entities;
  private final EntityRelationRepository relations;
  private final EntityDictionaryPort dictionaries;

  public EntityQualityScanner(
      EntityRepository entities,
      EntityRelationRepository relations,
      EntityDictionaryPort dictionaries) {
    this.entities = entities;
    this.relations = relations;
    this.dictionaries = dictionaries;
  }

  /** 一张违规清单。 */
  public Scan scan(UUID kbId) {
    List<Entity> all = new ArrayList<>();
    // ★ pageOf 的单页上限是 500（仓储自己的 MAX_PAGE_SIZE），一次取 ENTITY_CAP 只会拿到前 500 条 ——
    //   那样扫描结论会把"只看了一小半"说成"全库只有这些违规"。
    for (int offset = 0; offset < ENTITY_CAP; offset += 500) {
      List<Entity> page = entities.pageOf(kbId, null, null, offset, 500);
      all.addAll(page);
      if (page.size() < 500) {
        break;
      }
    }
    List<String> suffixes = suffixesOf(kbId);
    Set<String> names = new LinkedHashSet<>();
    Map<String, Entity> first = new LinkedHashMap<>();
    for (Entity entity : all) {
      names.add(entity.name());
      first.putIfAbsent(entity.name(), entity);
    }

    // 已裁决的不再列。★ 少了这一句，「通过」在页面上看不出任何变化（它本来就允许当锚点），
    //   人会以为没生效而反复点 —— 2026-11-29 用户报的"点了没反应"就是这个。
    Set<UUID> reviewed = entities.reviewedIds(kbId);
    List<Issue> issues = new ArrayList<>();
    for (Entity entity : all) {
      if (reviewed.contains(entity.id())) {
        continue;
      }
      String why = whySuspicious(entity, suffixes, names);
      if (why != null) {
        issues.add(new Issue(codeOf(why), why, entity.id(), entity.type(), entity.name()));
      }
    }

    return new Scan(all.size(), relations.countOf(kbId), issues);
  }

  /**
   * 这一条为什么可疑；没问题返回 {@code null}。
   *
   * <p>四类判据，顺序就是严重程度：名字本身就抽错了 > 名字是别人的一部分 > 跨库重复。
   */
  private String whySuspicious(Entity entity, List<String> suffixes, Set<String> names) {
    String name = entity.name();
    if (name.contains("。") || name.contains("；") || name.contains("！") || name.contains("？")) {
      return "名字里有句读 —— 跨句拼接";
    }
    if ("ORG".equals(entity.type())) {
      String tidied = EntityExtractor.tidyOrgName(name, suffixes);
      if (tidied == null) {
        return "过不了当前的机构名判据（长度/首字/词干/全角空格）—— 旧规则或旧模型放进来的";
      }
      if (!tidied.equals(name)) {
        return "能被修剪成「" + tidied + "」，说明入库时没走修剪";
      }
      for (String other : names) {
        // ★ 方向：短的是对的、长的是多的。反过来标会把「财政部」这种正确名字当成违规。
        // ★ 但"长名以短名结尾"本身还不够：`卫生行政部` 比 `行政部` 长，短的那个才是噪声。
        //   所以再看一眼多出来的那截是不是以动词/功能词开头 —— 是的话长名才是被句子截出来的。
        if (!other.equals(name)
            && other.length() < name.length()
            && name.endsWith(other)
            && EntityExtractor.startsWithVerbOrFunctionWord(
                name.substring(0, name.length() - other.length()))) {
          return "比「" + other + "」多了动词前缀 —— 从句子中间截出来的";
        }
      }
    }
    return null;
  }

  /** 违规码（给界面分组用）：四类各一个，够用就行，不追求分类学术语。 */
  private static String codeOf(String why) {
    if (why.contains("句读")) {
      return "E2_SENTENCE";
    }
    if (why.contains("前缀")) {
      return "E4_SUBSTRING";
    }
    return "E1_LONG_PHRASE";
  }

  private List<String> suffixesOf(UUID kbId) {
    EntityExtractor.Dictionary dictionary = dictionaries.dictionaryOf(kbId);
    return dictionary == null || dictionary.orgSuffixes().isEmpty()
        ? List.of("部", "科", "室", "中心", "公司", "集团", "局", "委员会", "领导小组")
        : dictionary.orgSuffixes();
  }

  /**
   * 扫描结果。
   *
   * @param entityCount 扫了多少条实体（判据的分母，"3 条违规"与"3000 条里 3 条"是两件事）
   * @param relationCount 库里多少条关系（本轮不扫关系，先给个数好对齐）
   * @param issues 违规清单
   */
  public record Scan(int entityCount, long relationCount, List<Issue> issues) {}

  /** 一条违规。 */
  public record Issue(String code, String reason, UUID entityId, String type, String name) {}
}
