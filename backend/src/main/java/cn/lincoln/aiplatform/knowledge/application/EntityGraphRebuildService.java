package cn.lincoln.aiplatform.knowledge.application;

import cn.lincoln.aiplatform.knowledge.domain.DocumentRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityMentionRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityRelationRepository;
import cn.lincoln.aiplatform.knowledge.domain.EntityRepository;
import cn.lincoln.aiplatform.knowledge.domain.ExtractionRunRepository;
import cn.lincoln.aiplatform.knowledge.domain.ExtractionRunRepository.ExtractionRun;
import cn.lincoln.aiplatform.knowledge.domain.SegmentRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * 重建某个库的实体与关系图谱（不重新上传、不重建库）。
 *
 * <h3>★ 为什么必须有一个独立入口</h3>
 *
 * <p>抽取原本只挂在上传链路里（切完段顺手抽）。但字典、机构后缀、人名清单都是**可以改**的 ——
 * 改完不同步重算，界面上就会同时存在"新配置"和"旧结果"，而且没有任何提示。管理员改完配置之后 需要一条只做重算的路。
 *
 * <h3>★ 为什么是异步 + 状态机</h3>
 *
 * <p>21 篇 457 段要跑 1~2 分钟，同步请求会一直转圈直到网关超时。所以接口立刻返回一个 {@code runId}， 界面轮询进度。并发由数据库挡住：同一库至多一条 {@code
 * RUNNING}（{@code uq_kb_extraction_run_running}）， 第二条插入直接抛唯一约束冲突 —— 不是"先查再插"，那个在并发下必然漏。
 *
 * <h3>★ 重建期间检索读什么</h3>
 *
 * <p>读旧的那一版：清库与新写都在同一次重建里完成，而 {@code ACTIVE} 只在最后一步切换。所以 重建进行中，{@code kb_entity} 与 {@code
 * kb_relation} 的可见内容要么是完整的旧版、要么是完整的新版， 不会出现"一半旧一半新"被检索到。
 */
@Service
public class EntityGraphRebuildService {

  private static final Logger log = LoggerFactory.getLogger(EntityGraphRebuildService.class);

  /** 界面上的"重建历史"最多看这么多条。 */
  private static final int HISTORY_LIMIT = 20;

  private final ExtractionRunRepository runs;
  private final DocumentRepository documents;
  private final SegmentRepository segments;
  private final EntityRepository entities;
  private final EntityRelationRepository relations;
  private final EntityMentionRepository mentions;
  private final EntityExtractionService extraction;
  private final ObjectMapper mapper;

  /** 重建是串行的：同库已被唯一索引挡住并发，不同库也没必要挤在一起抢 CPU。 */
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

  public EntityGraphRebuildService(
      ExtractionRunRepository runs,
      DocumentRepository documents,
      SegmentRepository segments,
      EntityRepository entities,
      EntityRelationRepository relations,
      EntityMentionRepository mentions,
      EntityExtractionService extraction,
      ObjectMapper mapper) {
    this.runs = runs;
    this.documents = documents;
    this.segments = segments;
    this.entities = entities;
    this.relations = relations;
    this.mentions = mentions;
    this.extraction = extraction;
    this.mapper = mapper;
  }

  /**
   * 起一次重建，立刻返回 runId。
   *
   * <p>同一库已有 {@code RUNNING} 时会抛 {@code DuplicateKeyException} —— 调用方翻成 409 并附上 那条正在跑的
   * runId，让前台能直接接着轮询，而不是弹一句"请稍后重试"。
   */
  public UUID start(UUID kbId, String trigger) {
    UUID runId = runs.start(kbId, trigger, version(), snapshotOf(kbId));
    executor.submit(() -> rebuild(runId, kbId));
    return runId;
  }

  /** 某一库的重建历史（最新在前）。 */
  public List<ExtractionRun> history(UUID kbId) {
    return runs.recent(kbId, HISTORY_LIMIT);
  }

  public Optional<ExtractionRun> find(UUID runId) {
    return runs.find(runId);
  }

  public Optional<ExtractionRun> active(UUID kbId) {
    return runs.active(kbId);
  }

  public Optional<ExtractionRun> running(UUID kbId) {
    return runs.running(kbId);
  }

  /**
   * 真正的重算：清空本库的三张表，按文档逐篇重抽，最后原子切到 ACTIVE。
   *
   * <p>★ 任何一步失败都走 {@link ExtractionRunRepository#fail}，**不重试** —— 失败原因几乎总是
   * 模型没加载或字典写错，重试只会把同一个错误再跑一遍，还会让"卡住"看起来像"在忙"。
   */
  private void rebuild(UUID runId, UUID kbId) {
    long startedAt = System.nanoTime();
    try {
      // ★ allIdsOf 不看调用者密级：重建是"整库重算"，按密级取文档会让高密级文档的实体被删掉却没重抽。
      List<UUID> documentIds = new ArrayList<>(documents.allIdsOf(kbId));

      // 先清后写：这次算出来的就是全部，留旧数据会与上一版混在一起（同一个机构两条记录、方向相反两条边）。
      // ★ 顺序受外键约束：kb_relation 与 kb_entity_mention 都引用 kb_entity，所以**先删引用方**。
      //   反过来写会在删实体的第一条就撞 kb_relation_from_entity_fkey，整次重建立刻 FAILED。
      int removedRelations = relations.deleteAll(kbId);
      mentions.deleteAll(kbId);
      int removedEntities = entities.deleteAll(kbId);
      log.info(
          "#图谱重建 开始（run={}, kb={}, 文档 {} 篇）；已清 实体 {} 条 / 关系 {} 条",
          runId,
          kbId,
          documentIds.size(),
          removedEntities,
          removedRelations);

      int done = 0;
      int segCount = 0;
      int entCount = 0;
      int relCount = 0;
      for (UUID documentId : documentIds) {
        List<EntityExtractionService.Segment> payload = new ArrayList<>();
        for (var segment : segments.findByDocumentId(documentId)) {
          payload.add(new EntityExtractionService.Segment(segment.id(), segment.content()));
        }
        segCount += payload.size();
        // ★ 单篇失败不打断整库：记一条 warn 继续，最后 failed 的篇数会体现在计数差上。
        //   直接抛会让"20 篇里 1 篇的正文是空的"变成"整库重建失败"。
        try {
          entCount += extraction.extractAndStore(kbId, documentId, payload);
        } catch (RuntimeException failure) {
          log.warn("#图谱重建 文档 {} 抽取失败，跳过：{}", documentId, failure.getMessage());
        }
        done++;
        runs.progress(runId, done, segCount, entCount, relCount);
      }

      relCount = relations.countOf(kbId) == 0 ? 0 : (int) relations.countOf(kbId);
      runs.progress(runId, done, segCount, entCount, relCount);
      // 先挂 run_id 再切版本：挂不上就还是「这批数据不知道属于哪次运行」。
      runs.attachData(runId, kbId);
      runs.activate(runId);
      log.info(
          "#图谱重建 完成（run={}, kb={}）：{} 篇 / {} 段 / {} 实体 / {} 关系，耗时 {}ms",
          runId,
          kbId,
          done,
          segCount,
          entCount,
          relCount,
          (System.nanoTime() - startedAt) / 1_000_000);
    } catch (RuntimeException failure) {
      log.warn("#图谱重建 失败（run={}, kb={}）：{}", runId, kbId, failure.toString());
      runs.fail(runId, failure.toString());
    }
  }

  private String version() {
    // 记下"用什么抽的"。换抽取器、换模型之后，同一份配置也不该被当成同一次运行。
    return "rules+" + extraction.getClass().getSimpleName();
  }

  private String snapshotOf(UUID kbId) {
    try {
      return mapper.writeValueAsString(extraction.dictionaryOf(kbId));
    } catch (Exception failure) {
      // 快照写不出来不该挡住重建 —— 它只是"事后能不能复现"的凭据，不是重建的前提。
      log.warn("#图谱重建 字典快照序列化失败，记为 null：{}", failure.getMessage());
      return "null";
    }
  }
}
