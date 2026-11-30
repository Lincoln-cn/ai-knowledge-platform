package cn.lincoln.aiplatform.knowledge.application;

import java.util.List;
import java.util.UUID;

/**
 * 实体合并的三档策略。
 *
 * <p>★ 三档的划分（用户 2026-11-10 拍板，落点 {@code §11.27} 与 {@code §11.35}）：
 *
 * <ol>
 *   <li><b>强键相同</b>（{@code code} 相等）⇒ <b>自动归并</b>。强键是「这个实体在业务系统里的唯一标识」， 两条记录共用一个 {@code code}
 *       就是同一个东西 —— 没有判断余地。
 *   <li><b>属性高度重叠</b> ⇒ 只生成候选、<b>等人确认</b>。会改权限归属，不能自动。
 *   <li><b>只有名字相似</b> ⇒ <b>只标疑似，不合</b>。「财务部」与「财务资产部」是不是同一个，没有数据能判定。
 * </ol>
 *
 * <p>★★ <b>第一档发生在写入之前，不是事后清理</b>。这是 2026-11-11 订正的设计：
 *
 * <p>{@code kb_entity} 上有 {@code unique(kb_id, code) where code is not null}，所以「库里有两行同 code」
 * 这个状态**根本不可能出现** —— 我最初写的「扫全库找同 code 的组再合并」在健康的库上永远扫不到东西， 等于空转。唯一约束是对的，错的是把合并想成"事后"。
 * 正确的形状是：拿到一个实体先按 {@code code} 问库里有没有， 有就<b>不插新行</b>、只记一条别名。
 *
 * <p>★★ <b>合并 = 加别名 + 不插新行，永远不删原行</b>。理由三条：合并要能拆 · {@code kb_entity_mention} 与 {@code kb_relation}
 * 引用的是实体 id（删行等于让这些边失效）· 审计要能回答「谁在什么时候把 A 并进了 B」。
 */
public interface EntityMergeService {

  /**
   * 第一档：按强键决定「这次该插一行」还是「并进已有的那行」。
   *
   * <p>调用方（导入 / 抽取写入方）拿到的实体可能带 {@code code}（结构化导入）或不带（文档抽取）。
   *
   * <ul>
   *   <li>{@code code} 为空 ⇒ 返回 {@link Decision#insert()}，走正常插入（后两档管）。
   *   <li>{@code code} 有值、库里已有同 code 的行 ⇒ 返回 {@link Decision#mergeInto(UUID)}，调用方<b>不该插新行</b>， 并应把
   *       {@code name} 记成那行的别名。
   *   <li>{@code code} 有值、库里没有 ⇒ 返回 {@link Decision#insert()}。
   * </ul>
   *
   * @param kbId 库标识（{@code null} ⇒ 直接 insert，不查库）
   * @param code 强键（{@code null} 或空 ⇒ 直接 insert）
   * @return 决定
   */
  Decision resolve(UUID kbId, String code);

  /**
   * 把 {@code aliases} 记为 {@code entityId} 的别名（第一档归并时调用）。
   *
   * <p>★ 幂等：`unique(kb_id, alias_name)` 兜住，返回值只数<b>真正新增</b>的行。
   *
   * @return 实际新增的别名行数
   */
  int recordAliases(UUID kbId, UUID entityId, List<String> aliases);

  /**
   * 同上，但由人确认（管理界面的第二档）。
   *
   * <p>★ 与 {@link #recordAliases} 的区别只有 {@code source}：那条记 {@code IMPORT}（导入时强键相同， 是确定性判断、置信度
   * 1.0），这条记 {@code MANUAL}（属性重叠是<b>可能</b>相同，人点了确认）。
   *
   * <p>为什么必须分开：事后要能回答「这个别名是机器认的还是人认的」。混成一个值，一旦合并错了， 分不清是规则太松还是人工判断失误。
   *
   * @return 实际新增的别名行数（0 表示已经记过，不是失败）
   */
  int recordManualAliases(UUID kbId, UUID entityId, List<String> aliases);

  /**
   * 第二档：属性重叠的候选（<b>不自动执行</b>，供管理界面等人确认）。
   *
   * <p>{@code reason} 写清为什么认为它们可能相同（共有的属性名与值）—— 确认的人需要依据， 只给一个分数等于让他盲选。
   */
  List<Candidate> candidates(UUID kbId);

  /**
   * 把一对实体标成<b>完全无关</b>：以后不再出现在候选里。
   *
   * <p>★ 为什么需要这一档：候选清单要人逐条看，而"这两条明显不是一回事"是最常见的判断。 没有这个动作，人只能一略而过 —— 每次刷新都从同一批噪声里重新找回上次看到哪儿。
   *
   * <p>★ 为什么按「一对」记而不是给实体打标记：候选是成对判断的 —— {@code 财政部} 与 {@code 上级财政部} 无关，不代表 {@code 财政部}
   * 跟别的谁无关。给实体打标记会把它从所有配对里摘掉，否定得太多。
   *
   * <p>★ 方向无关：内部按 UUID 自然序把两个 id 排成 {@code left < right} 再入库，一次记录同时覆盖 {@code (a,b)} 与 {@code (b,a)}
   * —— 否则会出现"判了这次、下次换个顺序又冒出来"。
   *
   * <p>★ 这是<b>配置/判断</b>，不是删除：两个实体都还在，检索、图谱、关系都不受影响。 它只影响这一张候选清单。
   *
   * @param kbId 库标识
   * @param a 一对中的任意一边
   * @param b 另一侧
   * @return 真正新增的条数（0 = 这一对之前已经判过，不是失败）
   */
  int dismiss(UUID kbId, UUID a, UUID b);

  /**
   * 本库<strong>人工确认过</strong>的合并（最近的在前），供界面撤销。
   *
   * <p>★ 只列 {@code source = 'MANUAL'}：{@code IMPORT} 那条是「强键相同」的确定性归并， 撤销它不会让文档变对，只会让下一次导入重新写回来 ——
   * 那种"撤销"是假动作。
   *
   * <p>★ 这是「合错可撤销」的读侧。合并本来就不删行，所以撤销 = 删掉那一条别名， 两个实体行、它们的 mention 与 relation 一个都不动。
   *
   * @param kbId 库标识
   * @param limit 最多返回多少条（1–200）
   * @return 人工合并的别名行
   */
  List<MergedAlias> manualAliases(UUID kbId, int limit);

  /**
   * 撤销一条人工合并：删掉那一行别名。
   *
   * <p>★ 只删别名、不动实体行 —— 与合并本身对称（见类注释「合并 = 加别名 + 不插新行」）。 别名参与检索召回（{@code
   * EntityAliasRepository#canonicalIds}），所以撤销会立刻改变 「问题里的这个名字解析成谁」，这正是撤销要的效果。
   *
   * <p>★ 不带 {@code kb_id} 的删除会误删别的库的行：别名表按库分区，主键是全局 uuid。
   *
   * @return 真正删除的行数（0 = 不存在，或不属于这个库）
   */
  int revokeAlias(UUID kbId, UUID aliasId);

  /**
   * 一条人工确认过的合并（撤销列表的一行）。
   *
   * @param id 别名行 id（撤销时用它）
   * @param entityId 规范实体 id（别名指向的那个）
   * @param entityName 规范实体名（界面上「并入谁」）
   * @param aliasName 被记成别名的名字（界面上「合进来的是谁」）
   * @param createdAt 记录时间（东八区 {@code yyyy-MM-dd HH:mm}）
   */
  record MergedAlias(
      UUID id, UUID entityId, String entityName, String aliasName, String createdAt) {}

  /** 一次 {@link #resolve} 的决定。 */
  record Decision(boolean insertNew, UUID mergeInto, String matchedCode) {

    public static Decision insert() {
      return new Decision(true, null, null);
    }

    public static Decision mergeInto(UUID entityId, String code) {
      return new Decision(false, entityId, code);
    }
  }

  /**
   * 一条待确认的合并候选。
   *
   * @param keepId 建议保留的实体（较早创建的那个，界面允许改）
   * @param mergeId 建议并入的实体
   * @param reason 人可读的依据（例如「共同属性 department=财务」）
   */
  record Candidate(UUID keepId, String keepName, UUID mergeId, String mergeName, String reason) {}
}
