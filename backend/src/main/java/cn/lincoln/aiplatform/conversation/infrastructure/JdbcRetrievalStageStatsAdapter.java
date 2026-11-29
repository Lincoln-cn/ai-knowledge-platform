package cn.lincoln.aiplatform.conversation.infrastructure;

import cn.lincoln.aiplatform.conversation.application.RetrievalStageReport.RetrievalStageStats;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 从 {@code cv_message.retrieval_stages} 聚合检索分段耗时。
 *
 * <h3>★ 为什么用 {@code percentile_cont} 而不是平均</h3>
 *
 * <p>用户感受到的"慢"是 p95 那个尾巴，不是平均。平均值还会被大量 0ms 的段（比如没命中的实体扩召回）稀释成很好看的一个数 —— 而那正是要发现的东西。
 *
 * <h3>★ 两个噪音源必须显式排除</h3>
 *
 * <ol>
 *   <li>{@code retrieval_stages is null} 的消息：老版本写的、续写继承来的都不带读数。算进分母会让"平均每轮花多久"看起来特别好。
 *   <li>{@code jsonb_typeof(...) = 'array'} 且长度 &gt; 0：`V127` 的列默认是 {@code '[]'}，空数组不是"测了
 *       0ms"而是"没测"。
 * </ol>
 */
@Repository
public class JdbcRetrievalStageStatsAdapter {

  private final JdbcTemplate jdbc;

  public JdbcRetrievalStageStatsAdapter(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * 窗口内的分段分布。
   *
   * @param days 统计窗口（天），调用方已夹到合理范围
   */
  public List<RetrievalStageStats> stages(int days) {
    String sql =
        """
        select s ->> 'name' as name,
               count(*)::bigint as samples,
               percentile_cont(0.5) within group (order by (s ->> 'ms')::numeric) as p50,
               percentile_cont(0.95) within group (order by (s ->> 'ms')::numeric) as p95,
               max((s ->> 'ms')::int) as max_ms
          from cv_message m
          cross join lateral jsonb_array_elements(m.retrieval_stages) as s
         where m.created_at >= now() - make_interval(days => ?)
           and m.retrieval_stages is not null
           and jsonb_typeof(m.retrieval_stages) = 'array'
         group by 1
         order by 4 desc
        """;
    return jdbc.query(
        sql,
        (rs, i) ->
            new RetrievalStageStats(
                rs.getString("name"),
                rs.getLong("samples"),
                rs.getDouble("p50"),
                rs.getDouble("p95"),
                rs.getInt("max_ms")),
        days);
  }

  /** 窗口内**带读数**的消息条数（分母要说清是什么，不能混进没测的那些）。 */
  public long measuredMessages(int days) {
    Long n =
        jdbc.queryForObject(
            """
            select count(*) from cv_message
             where created_at >= now() - make_interval(days => ?)
               and retrieval_stages is not null
               and jsonb_typeof(retrieval_stages) = 'array'
               and jsonb_array_length(retrieval_stages) > 0
            """,
            Long.class,
            days);
    return n == null ? 0L : n;
  }
}
