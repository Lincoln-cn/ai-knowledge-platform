package cn.lincoln.aiplatform.knowledge.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 一次抽取运行的记录（`V122`）—— 谁在什么时候、用哪版抽取器与哪份字典，把哪个库重算了一遍。
 *
 * <h3>★ 为什么要有 run</h3>
 *
 * <p>「重建图谱」是异步的，而同一个库不允许并发跑两次（两个 run 各自删旧的写新的，结果是"你删我的、 我删你的"，库里剩半套实体，而每个请求都返回
 * 200）。这条约束落在数据库的部分唯一索引上（每库至多 一个 {@code ACTIVE}、至多一个 {@code RUNNING}），本接口只是它的读写面。
 *
 * <p>它同时回答三个此前答不出来的问题：这批实体是哪次跑出来的（{@code run_id} 挂在三张表上）、那次 用的字典是什么（{@code
 * dictionary_snapshot}）、跑完的计数对不对（四个 count 与三张表核对）。
 */
public interface ExtractionRunRepository {

  /** 建一条 {@code RUNNING}。同一库已有 RUNNING 时会抛唯一约束冲突 —— 调用方负责翻成 409。 */
  UUID start(UUID kbId, String trigger, String extractorVersion, String dictionarySnapshot);

  /** 过程中的计数（跑完一半也能看到进展；失败时保留最后一份）。 */
  void progress(UUID runId, int documents, int segments, int entities, int relations);

  /** 失败收口：{@code status = FAILED} 并记下原因。 */
  void fail(UUID runId, String error);

  /**
   * 把这条 run 切成当前版本，同库原来那条 ACTIVE 变 RETIRED。
   *
   * <p>★ 两步必须在**同一个事务**里：只切新不退休旧，就撞上"每库至多一个 ACTIVE"的唯一索引； 先退休旧再不切新，中间那一刻库里没有当前版本，检索读到空。
   */
  void activate(UUID runId);

  /**
   * 把这次运行写出来的实体 / 关系 / 提及挂到这条 run 上（`run_id`）。
   *
   * <p>★ 抽取服务本身不知道「这是第几次运行」，它只负责按文档抽。所以由重建在切换之前统一回填 —— 此刻库里只有本次写的那些行（清空发生在本方法之前），`run_id is null`
   * 就是「本次新写的」。
   *
   * <p>不回填的话 {@code run_id} 恒空，「这批实体是哪次跑出来的」就永远答不出来，而那一列存在的 全部意义就是回答它。
   */
  void attachData(UUID runId, UUID kbId);

  Optional<ExtractionRun> find(UUID runId);

  /** 最近的若干条（界面上的"重建历史"）。 */
  List<ExtractionRun> recent(UUID kbId, int limit);

  /** 当前版本（没有则为空 —— 新库还没抽过）。 */
  Optional<ExtractionRun> active(UUID kbId);

  /** 正在跑的那条（没有则为空）。 */
  Optional<ExtractionRun> running(UUID kbId);

  /** 一条运行记录。 */
  record ExtractionRun(
      UUID id,
      UUID kbId,
      String status,
      String trigger,
      String extractorVersion,
      int documentCount,
      int segmentCount,
      int entityCount,
      int relationCount,
      int issueCount,
      Instant startedAt,
      Instant finishedAt,
      String error) {}
}
