package cn.lincoln.aiplatform.knowledge.application;

import cn.lincoln.aiplatform.knowledge.domain.EntityDictionaryRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * 抽取字典的配置面。
 *
 * <p>★ 为什么这一层需要"生效说明"：字典只在**下一次抽取**时被读（{@code EntityExtractionService} 每次都重新 构造抽取器，不缓存）。所以保存成功 ≠
 * 结果变了 —— 已经抽好的实体不会自己变。界面必须给出"配置已保存，图谱 未重建"的提示，否则用户会以为保存后没生效、然后反复保存。
 *
 * <p>★ 为什么把内置默认一起返回：页面上"我一条都没配"与"我配了三条"看起来都是空表单，但前者实际在用出厂
 * 后缀表（部/科/室/中心/公司/集团/局/委员会/领导小组）。不把默认摆出来，用户会以为库里"什么后缀都不认"。
 */
@Service
public class EntityDictionaryService {

  /** 一份字典的编辑形状。五个 kind 各自一组，关系标记词多一个"映射到哪种关系"。 */
  public record View(
      List<String> orgSuffixes,
      List<String> orgNames,
      List<String> personTitles,
      List<String> personNames,
      Map<String, String> relationMarks) {}

  /**
   * 保存用的命令。
   *
   * <p>★ 全是"整组替换"：某一组给 {@code null} 表示"这次不动这一组"。加这个语义是因为界面上有五个 tab，用户
   * 可能只改其中一组；如果缺省当"清空"，改机构后缀会顺手把人名清单清掉。
   */
  public record Command(
      List<String> orgSuffixes,
      List<String> orgNames,
      List<String> personTitles,
      List<String> personNames,
      Map<String, String> relationMarks) {}

  private final EntityDictionaryRepository repository;

  public EntityDictionaryService(EntityDictionaryRepository repository) {
    this.repository = repository;
  }

  public View view(UUID kbId) {
    List<EntityDictionaryRepository.DictEntry> rows = repository.listOf(kbId);
    List<String> suffixes = new ArrayList<>();
    List<String> orgNames = new ArrayList<>();
    List<String> personTitles = new ArrayList<>();
    List<String> personNames = new ArrayList<>();
    Map<String, String> marks = new LinkedHashMap<>();
    for (EntityDictionaryRepository.DictEntry row : rows) {
      switch (row.kind()) {
        case "ORG_SUFFIX" -> suffixes.add(row.value());
        case "ORG_NAME" -> orgNames.add(row.value());
        case "PERSON_TITLE" -> personTitles.add(row.value());
        case "PERSON_NAME" -> personNames.add(row.value());
        case "RELATION_MARK" -> marks.put(row.value(), row.relation());
        default -> {
          // 未来新增的 kind 在这一版界面上不展示，也不丢 —— 保存时会按原样带上
        }
      }
    }
    // ★ 出厂默认不在这里回传：它只影响"这个库一条都没配"的情形，而那种情形界面本来就要写一句
    // 「未配置时使用出厂默认（部/科/室/中心/公司/集团/局/委员会/领导小组）」—— 把默认混进表单值里，
    // 用户会以为这些是他自己配的，删掉一条就发现"怎么又回来了"。
    return new View(suffixes, orgNames, personTitles, personNames, marks);
  }

  /**
   * 保存。{@code null} 的组不动，其余组整组替换。
   *
   * @return 保存后的完整视图（前端不用再拉一次）
   */
  public View save(UUID kbId, Command command) {
    List<EntityDictionaryRepository.DictEntry> merged = new ArrayList<>(repository.listOf(kbId));
    if (command.orgSuffixes() != null) {
      merged = replaceKind(merged, "ORG_SUFFIX", command.orgSuffixes(), null);
    }
    if (command.orgNames() != null) {
      merged = replaceKind(merged, "ORG_NAME", command.orgNames(), null);
    }
    if (command.personTitles() != null) {
      merged = replaceKind(merged, "PERSON_TITLE", command.personTitles(), null);
    }
    if (command.personNames() != null) {
      merged = replaceKind(merged, "PERSON_NAME", command.personNames(), null);
    }
    if (command.relationMarks() != null) {
      merged =
          replaceKind(
              merged,
              "RELATION_MARK",
              List.copyOf(command.relationMarks().keySet()),
              command.relationMarks());
    }
    repository.replaceAll(kbId, merged);
    return view(kbId);
  }

  private static List<EntityDictionaryRepository.DictEntry> replaceKind(
      List<EntityDictionaryRepository.DictEntry> rows,
      String kind,
      List<String> values,
      Map<String, String> relations) {
    List<EntityDictionaryRepository.DictEntry> out = new ArrayList<>();
    for (EntityDictionaryRepository.DictEntry row : rows) {
      if (!kind.equals(row.kind())) {
        out.add(row);
      }
    }
    for (String value : values) {
      String trimmed = value == null ? "" : value.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      String relation = relations == null ? null : relations.get(value);
      out.add(new EntityDictionaryRepository.DictEntry(kind, trimmed, relation));
    }
    return out;
  }
}
