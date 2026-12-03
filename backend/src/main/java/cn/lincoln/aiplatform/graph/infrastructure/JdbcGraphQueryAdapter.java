package cn.lincoln.aiplatform.graph.infrastructure;

import cn.lincoln.aiplatform.platform.graph.GraphQueryPort;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 图谱邻居查询（{@code GraphQueryPort} 的 JDBC 实现）。
 *
 * <p>★ 为什么用 BFS 两层而不是一条递归 CTE：工具的输出要带"这条关系是什么"，而递归 CTE 在第二跳之后 拿不到"链上每一步的关系"（只能给出"到达了哪个实体"）。BFS
 * 每层各查一次，depth=1 时一次查询、depth=2 时 多一次，代价可以接受，换来的是每条结果都能说清"经由哪条关系"。
 *
 * <p>★ 关系是<strong>无向</strong>读的：`gr_relation` 存的是抽取时的方向，但"张伟 是 李娜 的上级"与"李娜
 * 的上级是张伟"对查邻居是同一件事。方向只影响展示（"A --关系--> B"），不影响可达性。
 */
@Repository
public class JdbcGraphQueryAdapter implements GraphQueryPort {

  private static final int MAX_HOPS = 2;

  private final JdbcTemplate jdbc;

  public JdbcGraphQueryAdapter(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public List<Neighbor> neighbors(UUID kbId, String entityName, int depth, int limit) {
    if (kbId == null || entityName == null || entityName.isBlank()) {
      return List.of();
    }
    int hops = Math.max(1, Math.min(MAX_HOPS, depth));
    int cap = Math.max(1, Math.min(50, limit));

    List<Seed> seeds =
        jdbc.query(
            "select id, name from gr_entity where kb_id = ? and name = ? limit 1",
            (rs, rowNum) -> new Seed(rs.getObject("id", UUID.class), rs.getString("name")),
            kbId,
            entityName.trim());
    if (seeds.isEmpty()) {
      return List.of();
    }

    List<Neighbor> result = new ArrayList<>();
    Set<UUID> visited = new HashSet<>();
    Set<UUID> frontier = new LinkedHashSet<>();
    for (Seed seed : seeds) {
      visited.add(seed.id());
      frontier.add(seed.id());
    }

    for (int hop = 1; hop <= hops && !frontier.isEmpty() && result.size() < cap; hop++) {
      final int currentHop = hop;
      Set<UUID> next = new LinkedHashSet<>();
      for (UUID from : frontier) {
        if (result.size() >= cap) {
          break;
        }
        // for-each 的循环变量不是 effectively final，lambda 里不能引用它 ⇒ 复制一份
        final UUID fromEntity = from;
        List<Neighbor> rows =
            jdbc.query(
                """
                select r.type as relation,
                       e.id as neighbor_id,
                       e.name as neighbor_name
                  from gr_relation r
                  join gr_entity e
                    on e.id = case when r.from_entity = ? then r.to_entity else r.from_entity end
                 where r.kb_id = ?
                   and (r.from_entity = ? or r.to_entity = ?)
                 limit ?
                """,
                (rs, rowNum) ->
                    new Neighbor(
                        kbId,
                        fromEntity,
                        entityNameOf(seeds, fromEntity),
                        rs.getString("relation"),
                        rs.getObject("neighbor_id", UUID.class),
                        rs.getString("neighbor_name"),
                        currentHop),
                fromEntity,
                kbId,
                fromEntity,
                fromEntity,
                cap - result.size());
        for (Neighbor row : rows) {
          if (visited.add(row.neighborId())) {
            result.add(row);
            next.add(row.neighborId());
          }
        }
      }
      frontier = next;
    }
    return result;
  }

  /** 起点实体名：种子实体的名字；第二跳起用邻居自己的名字（展示"经由谁"时够用）。 */
  private static String entityNameOf(List<Seed> seeds, UUID id) {
    for (Seed seed : seeds) {
      if (seed.id().equals(id)) {
        return seed.name();
      }
    }
    return "";
  }

  private record Seed(UUID id, String name) {}
}
