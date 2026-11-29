package cn.lincoln.aiplatform.knowledge.domain;

import java.util.List;
import java.util.UUID;

/**
 * 抽取字典的读写仓储（对应表 {@code kb_entity_dict}）。
 *
 * <p>★ 为什么读面与写面分两个接口：{@link EntityDictionaryPort#dictionaryOf} 返回的是**抽取器要的形状**（ 把 {@code
 * ORG_SUFFIX} 与 {@code ORG_NAME} 合并成一个后缀表），那个形状写不回去 —— 合并之后已经分不清某一 条是从哪个 kind
 * 来的。所以这里按行读写，界面才能做"这一条是强制词、那一条是后缀"。
 *
 * <p>★ 保存是**整库全量替换**而不是逐条增删：界面上一屏就是全部内容，用户点保存时看到的那五组就是他要的 五组。逐条增删会让"我在页面上删掉的那条为什么还在"变成一个要查日志的问题。
 */
public interface EntityDictionaryRepository {

  /** 字典里的一行。{@code relation} 只有关系标记词会用到（标记词 → 关系类型）。 */
  record DictEntry(String kind, String value, String relation) {}

  /** 某个库的全部字典行，按 kind、value 排序（同一屏的内容顺序稳定，翻两次看到的一样）。 */
  List<DictEntry> listOf(UUID kbId);

  /**
   * 用给定的这组行**替换**该库的全部字典。
   *
   * <p>★ 一条都不给就是清空 —— 清空之后抽取器退回到内置默认（{@code JdbcEntityDictionaryAdapter.builtin()}
   * 那一套）。这个语义要写清楚：用户以为"清空 = 什么都不抽"，实际是"清空 = 用出厂设置"。
   */
  void replaceAll(UUID kbId, List<DictEntry> entries);
}
