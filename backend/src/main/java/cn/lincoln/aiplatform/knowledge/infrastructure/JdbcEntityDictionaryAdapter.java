package cn.lincoln.aiplatform.knowledge.infrastructure;

import cn.lincoln.aiplatform.knowledge.application.EntityExtractor;
import cn.lincoln.aiplatform.knowledge.domain.EntityDictionaryPort;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 从 {@code kb_entity_dict} 读字典，**叠在内置默认字典之上**。
 *
 * <p>一次查询取全部行，在内存里按 {@code kind} 分组 —— 一个库的字典是几十到几百行， 分三次查（后缀 / 具名 / 标记词）只是多两次往返。
 *
 * <p>★ 读不出来（SQL 异常）时**不吞**：字典是抽取的前提，静默返回空字典会让"库里没配" 与"读失败了"看起来一样，而后者该是一次可见的失败。
 *
 * <p>★★ 为什么要有内置默认字典（{@link #builtin()}）：没有它，新建的库在管理员 逐条录入之前**一条关系都抽不出来** —— 关系标记词全来自字典，字典空则 {@code
 * relations()} 直接返回空列表，而"没配"与"抽不出来"读数完全一样，关系表 永远 0 行也不会有人发现。机构后缀同理：空表时抽取器会因为 "后缀表为空"抛错。
 *
 * <p>合并规则：**库里的行覆盖同名的内置项**。内置项是"能跑起来的下限"，不是"推荐的 全部"—— 管理员写了 {@code 归口} → {@code
 * RESPONSIBLE_FOR}，就不该再被内置的默认 映射改回去。
 */
@Component
public class JdbcEntityDictionaryAdapter implements EntityDictionaryPort {

  private final JdbcTemplate jdbc;

  public JdbcEntityDictionaryAdapter(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public EntityExtractor.Dictionary dictionaryOf(UUID kbId) {
    if (kbId == null) {
      return builtin();
    }
    List<Map<String, Object>> rows =
        jdbc.queryForList("select kind, value, relation from kb_entity_dict where kb_id = ?", kbId);

    EntityExtractor.Dictionary base = builtin();
    LinkedHashSet<String> orgSuffixes = new LinkedHashSet<>(base.orgSuffixes());
    LinkedHashSet<String> orgNames = new LinkedHashSet<>(base.orgNames());
    List<String> personTitles = new ArrayList<>(base.personTitles());
    List<String> personNames = new ArrayList<>(base.personNames());
    Map<String, String> relationMarks = new LinkedHashMap<>(base.relationMarks());

    for (Map<String, Object> row : rows) {
      String kind = (String) row.get("kind");
      String value = (String) row.get("value");
      if (kind == null || value == null) {
        continue;
      }
      switch (kind) {
        // 机构后缀与具名机构都喂给抽取器的 orgSuffixes：抽取器的正则只认"以某后缀结尾"，
        // 而具名机构（财务资产部）本身就是"以部结尾"的，能自然通过。把它们分开会让
        // 抽取器多一条判定路径，收益不抵复杂度。
        case "ORG_SUFFIX" -> orgSuffixes.add(value);
        // ★ 强制词不走后缀推断（2026-11-29）：抽取器的机构正则要求"至少一个字的前缀"，
        //   「人事处负责……」这种句首写法匹配不到；它要的是精确匹配，和人名清单同一套。
        case "ORG_NAME" -> orgNames.add(value);
        // 人名强制词：光秃秃的「张三」「李四」在规则层没有任何依据，只能由人列出来。
        case "PERSON_NAME" -> personNames.add(value);
        case "PERSON_TITLE" -> personTitles.add(value);
        case "RELATION_MARK" -> {
          String relation = (String) row.get("relation");
          // 约束保证 RELATION_MARK 一定带 relation，这里再判一次是防御：
          // 如果约束被绕过，宁可漏一条边，也不要把 null 当关系名写进图里。
          if (relation != null && !relation.isBlank()) {
            relationMarks.put(value, relation);
          }
        }
        // TERM 这一版抽取器不用（术语靠引号抽取），静默跳过是**登记过**的行为，
        // 不是遗漏：等术语要按字典命中再回来加。
        default -> {
          // 无操作
        }
      }
    }
    return new EntityExtractor.Dictionary(
        List.copyOf(orgSuffixes),
        personTitles,
        relationMarks,
        List.copyOf(personNames),
        List.copyOf(orgNames));
  }

  /**
   * 内置默认字典：让一个刚建的库**不配也能抽出东西**。
   *
   * <p>不是"推荐配置"，是"能跑起来的下限"—— 关系标记词只取最常见、歧义最小的几组， 后缀只取"几乎一定是机构"的那些。宁可少抽，不可把普通名词当机构。
   */
  static EntityExtractor.Dictionary builtin() {
    // ★ 2026-11-29 把「处」从默认表拿掉：它在中文里确实能当机构后缀（财务处、人事处），
    //   但「处理 / 处置 / 处罚 / 处分 / 并处 / 无权处 / 作出处」全部命中，
    //   实测 21 篇法规里靠「处」抽出来的机构**一条真的都没有**，反而制造了
    //   `单位可以并处 --负责--> 人员可以处` 这类假知识。要「财务处」的库在
    //   `kb_entity_dict` 里把「处」加回源后缀即可 —— 内置表给的是"能跑起来的**下限**"。
    List<String> orgSuffixes = List.of("部", "科", "室", "中心", "公司", "集团", "局", "委员会", "领导小组");
    List<String> personTitles = List.of();
    Map<String, String> relationMarks = new LinkedHashMap<>();
    relationMarks.put("隶属", "BELONGS_TO");
    // ★ 2026-11-28 修 `#377`：「下属」曾映射成 BELONGS_TO，而抽取方向恒是"标记词左→右"，
    //   于是「信息中心下属运维科」被抽成"信息中心隶属运维科" —— 方向反了。
    //   「下属」的语义是上级包含下级 ⇒ CONTAINS（整体 → 部分），方向正确。
    relationMarks.put("下属", "CONTAINS");
    relationMarks.put("归口", "BELONGS_TO");
    relationMarks.put("下设", "CONTAINS");
    relationMarks.put("包括", "CONTAINS");
    relationMarks.put("负责", "RESPONSIBLE_FOR");
    relationMarks.put("主管", "RESPONSIBLE_FOR");
    relationMarks.put("牵头", "RESPONSIBLE_FOR");
    relationMarks.put("是指", "DEFINES");
    relationMarks.put("简称", "DEFINES");
    // ── 0.9.9 新增三类（受控关系从四类扩到七类，见 V118）──
    // 任职（人 → 组织）：左端要靠 NER 抽到的人名，规则层自己抽不出真实人名。
    relationMarks.put("担任", "WORKS_AT");
    relationMarks.put("任职于", "WORKS_AT");
    relationMarks.put("就职于", "WORKS_AT");
    // ★ 刻意**不**内置单字「任」：它在中文里歧义太大（责任 / 任务 / 任何 / 任期…），
    //   而抽取只要求"两端是实体"这一道门，挡不住「张三负责安全生产，责任到人」这类句子。
    //   需要「张三任信息中心主任」这种写法的库，请在 `kb_entity_dict` 里自己加一条
    //   RELATION_MARK：「任」→ `WORKS_AT` —— 字典本来就是可配的，而内置表给的是
    //   "能跑起来的**下限**"，不是"覆盖所有写法"。
    // 属于（部分 → 整体）：与 CONTAINS 方向相反
    relationMarks.put("属于", "PART_OF");
    // 依据（谁 → 哪份文书）：右端必须是书名号里的文书名
    relationMarks.put("依据", "REFERENCES");
    relationMarks.put("根据", "REFERENCES");
    relationMarks.put("按照", "REFERENCES");
    relationMarks.put("参照", "REFERENCES");
    return new EntityExtractor.Dictionary(
        orgSuffixes, personTitles, relationMarks, List.of(), List.of());
  }
}
