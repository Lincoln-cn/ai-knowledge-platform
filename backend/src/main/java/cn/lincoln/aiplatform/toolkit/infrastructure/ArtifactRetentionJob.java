package cn.lincoln.aiplatform.toolkit.infrastructure;

import cn.lincoln.aiplatform.platform.domain.FileStorePort;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 产物保留期清理（{@code 0.12.x} · 配额回收）。
 *
 * <h3>★ 为什么要有这一条</h3>
 *
 * <p>{@code app.toolkit.artifact-quota-bytes} 只挡"新的最多能写到多少"，不解决"已经写下的旧产物" —— 会话配额满了之后，
 * 用户唯一的出路是删会话；而保留期清理让"三个月前的产物"自动消失，配额才有意义。
 *
 * <h3>★ 先删文件、再删行</h3>
 *
 * <p>顺序是刻意的：<strong>行是引用，文件是实体</strong>。先删行会让"文件删不掉"的那一次留下永久孤儿（库里没有引用，
 * 排查时也不知道它属于谁）；先删文件、失败就跳过这一行，下一轮还能重试——最坏的结果是行多留一天。
 *
 * <p>每批 500 行，避免一次长事务把库锁住；跑不完的留给下一轮（cron 每天一次，积压会自己消化）。
 *
 * <h3>★ 默认开着，但只删"过期"的</h3>
 *
 * <p>默认保留 30 天（{@code app.toolkit.artifact-retention-days}），单测与演示环境靠这个值把行为钉住； 要关掉用 {@code
 * app.toolkit.artifact-retention.enabled=false}。
 */
@Component
@ConditionalOnProperty(
    name = "app.toolkit.artifact-retention.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class ArtifactRetentionJob {

  private static final Logger log = LoggerFactory.getLogger(ArtifactRetentionJob.class);

  private final JdbcTemplate jdbc;
  private final FileStorePort files;

  @Value("${app.toolkit.artifact-retention-days:30}")
  private int retentionDays = 30;

  public ArtifactRetentionJob(JdbcTemplate jdbc, FileStorePort files) {
    this.jdbc = jdbc;
    this.files = files;
  }

  /** 每天 03:30 跑一次（避开白天与整点）。 */
  @Scheduled(cron = "${app.toolkit.artifact-retention-cron:0 30 3 * * *}")
  public void purgeExpired() {
    List<Row> rows =
        jdbc.query(
            "select id, storage_key from tk_artifact"
                + " where created_at < now() - make_interval(days => ?)"
                + " order by created_at limit 500",
            (rs, rowNum) -> row(rs),
            retentionDays);
    if (rows.isEmpty()) {
      return;
    }
    int removedFiles = 0;
    for (Row row : rows) {
      if (row.storageKey() == null || row.storageKey().isBlank()) {
        continue;
      }
      try {
        if (files.delete(row.storageKey())) {
          removedFiles++;
        }
      } catch (RuntimeException failed) {
        // 文件删不掉：这一行先留着，下一轮再试（先删行会留下永久孤儿）。
        log.warn("产物文件删除失败，跳过这一行（下轮重试）：{} {}", row.id(), failed.getMessage());
        continue;
      }
    }
    int[] deleted =
        jdbc.batchUpdate(
            "delete from tk_artifact where id = ?",
            rows.stream().map(row -> new Object[] {row.id()}).toList());
    int removed = 0;
    for (int each : deleted) {
      removed += each;
    }
    log.info("产物保留期清理：保留 {} 天，删行 {}、删文件 {}", retentionDays, removed, removedFiles);
  }

  private static Row row(ResultSet rs) throws SQLException {
    return new Row(rs.getObject("id", UUID.class), rs.getString("storage_key"));
  }

  private record Row(UUID id, String storageKey) {}
}
