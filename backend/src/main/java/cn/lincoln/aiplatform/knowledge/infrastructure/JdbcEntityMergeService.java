package cn.lincoln.aiplatform.knowledge.infrastructure;

import cn.lincoln.aiplatform.knowledge.application.EntityMergeService;
import cn.lincoln.aiplatform.knowledge.domain.EntityAliasRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * {@link EntityMergeService} 的 JDBC 实现。
 *
 * <p>★ 第一档为什么做成「写入前问一句」而不是「扫描后清理」：{@code kb_entity} 上有 {@code unique(kb_id, code) where code is not
 * null}，库里<b>不可能</b>存在两行同 code。 事后扫描在健康的库上永远扫不到东西 —— 那不是一个可以空转的功能，是一个被约束堵死的状态。
 * 唯一约束是对的，合并的位置应该提前到插入之前。
 */
@Service
public class JdbcEntityMergeService implements EntityMergeService {

  private static final Logger log = LoggerFactory.getLogger(JdbcEntityMergeService.class);

  private final JdbcTemplate jdbc;
  private final EntityAliasRepository aliasRepository;

  public JdbcEntityMergeService(JdbcTemplate jdbc, EntityAliasRepository aliasRepository) {
    this.jdbc = jdbc;
    this.aliasRepository = aliasRepository;
  }

  @Override
  public Decision resolve(UUID kbId, String code) {
    if (kbId == null || code == null || code.isBlank()) {
      return Decision.insert();
    }
    List<UUID> found =
        jdbc.query(
            """
            select id from kb_entity
             where kb_id = ? and code = ? and deleted_at is null
             limit 1
            """,
            (rs, i) -> rs.getObject(1, UUID.class),
            kbId,
            code);
    if (found.isEmpty()) {
      return Decision.insert();
    }
    UUID existing = found.get(0);
    log.info("#实体归并 强键 {} 已在库里（{}），本次不插新行、只记别名（kb={}）", code, existing, kbId);
    return Decision.mergeInto(existing, code);
  }

  @Override
  public int recordManualAliases(UUID kbId, UUID entityId, List<String> aliases) {
    return recordWithSource(kbId, entityId, aliases, "MANUAL");
  }

  private int recordWithSource(UUID kbId, UUID entityId, List<String> aliases, String source) {
    if (kbId == null || entityId == null || aliases == null || aliases.isEmpty()) {
      return 0;
    }
    List<EntityAliasRepository.Alias> rows = new ArrayList<>();
    for (String a : aliases) {
      if (a == null || a.isBlank()) {
        continue;
      }
      // ★ 置信度 1.0：人工确认同样是确定性判断，不是启发式。
      rows.add(new EntityAliasRepository.Alias(entityId, a, source, 1.0));
    }
    if (rows.isEmpty()) {
      return 0;
    }
    return aliasRepository.insertAll(kbId, rows);
  }

  @Override
  public int recordAliases(UUID kbId, UUID entityId, List<String> aliases) {
    return recordWithSource(kbId, entityId, aliases, "IMPORT");
  }

  @Override
  public List<Candidate> candidates(UUID kbId) {
    if (kbId == null) {
      return List.of();
    }
    // ★ 这一档只生成候选，**不写任何东西**。
    //   判据：两个实体的属性里至少有一对同名的键，且值完全相同。
    //   不给分数 —— 让确认的人看到"共同点是什么"，比给一个 0.87 更有用。
    List<Attr> rows =
        jdbc.query(
            """
            select id, name, attributes
              from kb_entity
             where kb_id = ?
               and deleted_at is null
               and merged_into is null
               and attributes is not null
             order by created_at, id
            """,
            (rs, i) ->
                new Attr(
                    rs.getObject("id", UUID.class),
                    rs.getString("name"),
                    rs.getString("attributes")),
            kbId);
    List<Candidate> out = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      for (int j = i + 1; j < rows.size(); j++) {
        String shared = sharedAttribute(rows.get(i).attributes(), rows.get(j).attributes());
        if (shared != null) {
          out.add(
              new Candidate(
                  rows.get(i).id(),
                  rows.get(i).name(),
                  rows.get(j).id(),
                  rows.get(j).name(),
                  "共同属性 " + shared));
        }
      }
    }
    out.addAll(candidatesByName(kbId));
    // ★ 人判过「完全无关」的对不再出现：一张要逐条看的清单，最怕的是每次刷新都从同一批噪声里重找。
    return dropDismissed(kbId, out);
  }

  /**
   * 名字互为包含的候选（长短并存）。
   *
   * <p>★ 为什么要这一类：{@code {@code candidatesByAttributes()} 要求两个实体都有 attributes 且有一对键值相同， 而真实抽取出来的 attributes
   * 几乎都是空的 —— 实测 675 个实体 0 条候选，页面只能空着。 真正该合并的恰恰是名字层面：`财政部` 与 `中华人民共和国财政部`、`国务院财政部` 与 `财政部`。
   *
   * <p>★ 保留哪一边不由这里定：调用方拿到的是 (merge, keep) 一对，界面上让人点。 这里只挑「短名是长名一部分、同类型、长度差 ≥ 2」这种最保守的形状， 判不准的不报 ——
   * 一份要人工逐条看的清单，误报的代价是整份被跳过。
   */
  private List<Candidate> candidatesByName(UUID kbId) {
    List<Named> rows =
        jdbc.query(
            "select id, name, type from kb_entity"
                + " where kb_id = ? and deleted_at is null and merged_into is null"
                + " and type in ('ORG', 'PERSON', 'MISSION', 'DOC', 'TERM')"
                // 短名必须自己站得住：被切碎的残片（行政部、门内部）通常只在一段里出现一次，
                // 拿它当「保留哪一边」的候选，等于把 183 条噪声摆给人逐条否决。
                + " and (select count(distinct m.segment_id) from kb_entity_mention m"
                + " where m.entity_id = kb_entity.id) >= 2"
                + " order by length(name), created_at, id",
            (rs, i) ->
                new Named(
                    rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("type")),
            kbId);
    List<Candidate> out = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      for (int j = i + 1; j < rows.size(); j++) {
        if (!rows.get(i).type().equals(rows.get(j).type())) {
          continue;
        }
        String shortName = rows.get(i).name();
        String longName = rows.get(j).name();
        if (shortName == null || longName == null || shortName.equals(longName)) {
          continue;
        }
        if (longName.length() - shortName.length() < 2) {
          continue;
        }
        if (!longName.contains(shortName)) {
          continue;
        }
        out.add(
            new Candidate(
                rows.get(i).id(),
                shortName,
                rows.get(j).id(),
                longName,
                "名字包含：" + shortName + " ⊂ " + longName));
      }
    }
    return out;
  }

  /**
   * 一对实体的共同属性；没有人可读的返回 {@code null}。
   *
   * <p>★ 不用 Jackson 反序列化再比：{@code attributes} 是自由形状的 jsonb，转成 Map 再比会有类型差异 （数字 vs
   * 字符串）。这里只做<b>最保守</b>的判定 —— 描出 {@code "key": "value"} 这种字符串形态、且键值都相同。 判不准的那部分不报，比报错一堆让人跳过整份清单要好。
   */
  public static String sharedAttribute(String a, String b) {
    if (a == null || b == null || a.isBlank() || b.isBlank()) {
      return null;
    }
    for (Map.Entry<String, String> ea : pairs(a).entrySet()) {
      String vb = pairs(b).get(ea.getKey());
      if (vb != null && vb.equals(ea.getValue())) {
        return ea.getKey() + "=" + ea.getValue();
      }
    }
    return null;
  }

  /** 从 jsonb 文本里描出所有 {@code "key": "value"} 对（只认双引号字符串值）。 */
  private static Map<String, String> pairs(String json) {
    Map<String, String> out = new LinkedHashMap<>();
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
    while (m.find()) {
      out.put(m.group(1), m.group(2));
    }
    return out;
  }

  private record Attr(UUID id, String name, String attributes) {}

  private List<Candidate> dropDismissed(UUID kbId, List<Candidate> all) {
    if (all.isEmpty()) {
      return all;
    }
    Map<String, Boolean> seen = new HashMap<>();
    List<Candidate> kept = new ArrayList<>(all.size());
    for (Candidate c : all) {
      String key = pairKey(c.keepId(), c.mergeId());
      boolean gone =
          seen.computeIfAbsent(
              key,
              k ->
                  jdbc.queryForObject(
                          "select count(*) from kb_entity_merge_dismiss"
                              + " where kb_id = ? and left_id = ? and right_id = ?",
                          Integer.class,
                          kbId,
                          minId(c.keepId(), c.mergeId()),
                          maxId(c.keepId(), c.mergeId()))
                      > 0);
      if (!gone) {
        kept.add(c);
      }
    }
    return kept;
  }

  private static String pairKey(UUID a, UUID b) {
    return minId(a, b) + "|" + maxId(a, b);
  }

  /**
   * 有序对的左边（较小的那个）。
   *
   * <p>★ 必须按<b>字符串</b>比，不能用 {@link UUID#compareTo}：后者比的是有符号的 {@code mostSigBits}， 而 Postgres 的 uuid
   * 比较是<b>按字节无符号</b>。两者不一致时，Java 认为 {@code a < b}、库里却认为相反， {@code
   * chk_kb_entity_merge_dismiss_order} 会直接拒绝（实测踩过一次）。 UUID 的 canonical 字符串是定长十六进制，字典序与无符号字节序一致。
   */
  private static UUID minId(UUID a, UUID b) {
    return a.toString().compareTo(b.toString()) <= 0 ? a : b;
  }

  private static UUID maxId(UUID a, UUID b) {
    return a.toString().compareTo(b.toString()) <= 0 ? b : a;
  }

  @Override
  public List<MergedAlias> manualAliases(UUID kbId, int limit) {
    if (kbId == null) {
      return List.of();
    }
    int capped = Math.max(1, Math.min(limit, 200));
    return jdbc.query(
        """
        select a.id, a.entity_id, e.name as entity_name, a.alias_name,
               to_char(a.created_at at time zone 'Asia/Shanghai', 'YYYY-MM-DD HH24:MI') as created_at
          from kb_entity_alias a
          join kb_entity e on e.id = a.entity_id
         where a.kb_id = ? and a.source = 'MANUAL'
         order by a.created_at desc, a.id
         limit ?
        """,
        (rs, i) ->
            new MergedAlias(
                rs.getObject("id", UUID.class),
                rs.getObject("entity_id", UUID.class),
                rs.getString("entity_name"),
                rs.getString("alias_name"),
                rs.getString("created_at")),
        kbId,
        capped);
  }

  @Override
  public int revokeAlias(UUID kbId, UUID aliasId) {
    if (kbId == null || aliasId == null) {
      return 0;
    }
    // ★ 必须带 kb_id：别名 id 是全局 uuid，只按 id 删会跨库误删。
    return jdbc.update("delete from kb_entity_alias where id = ? and kb_id = ?", aliasId, kbId);
  }

  @Override
  public int dismiss(UUID kbId, UUID a, UUID b) {
    if (kbId == null || a == null || b == null || a.equals(b)) {
      return 0;
    }
    // ★ 有序对：一次记录同时覆盖 (a,b) 与 (b,a)。
    UUID left = minId(a, b);
    UUID right = maxId(a, b);
    int inserted =
        jdbc.update(
            "insert into kb_entity_merge_dismiss (id, kb_id, left_id, right_id)"
                + " values (?, ?, ?, ?) on conflict (kb_id, left_id, right_id) do nothing",
            UUID.randomUUID(),
            kbId,
            left,
            right);
    if (inserted > 0) {
      log.info("#实体归并 判为完全无关 left={} right={}（kb={}）", left, right, kbId);
    }
    return inserted;
  }

  /** 名字包含的候选用的行：多一个 type，用来挡住跨类型配对。 */
  private record Named(UUID id, String name, String type) {}
}
