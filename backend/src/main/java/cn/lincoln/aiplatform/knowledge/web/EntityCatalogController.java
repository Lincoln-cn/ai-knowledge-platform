package cn.lincoln.aiplatform.knowledge.web;

import cn.lincoln.aiplatform.knowledge.application.EntityCatalogService;
import cn.lincoln.aiplatform.knowledge.application.EntityExtractionService;
import cn.lincoln.aiplatform.knowledge.application.EntityGraphRebuildService;
import cn.lincoln.aiplatform.knowledge.application.EntityQualityScanner;
import cn.lincoln.aiplatform.knowledge.application.EntityReviewService;
import cn.lincoln.aiplatform.knowledge.domain.ExtractionRunRepository.ExtractionRun;
import cn.lincoln.aiplatform.knowledge.domain.SegmentRepository;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 实体与关系的只读端点（0.9.8 ④⑤⑥，{@code #370}；0.9.10 拆成三个）。
 *
 * <p>★ 2026-11-29 拆开：以前一个端点出三样（实体 / 关系 / 图谱），理由是"三个视图共用一份快照，
 * 分成三个请求会有三次往返，并且关系里可能出现指向不在列表里的实体的边"。那个理由在 <b>1400 实体</b>的真实库里不再成立 ——
 * 一次取齐意味着要么截断（用户看到"图里没有不代表库里没有" 这种只能靠文案补的缺口）、要么把几 MB 塞给浏览器。
 *
 * <p>现在的分工：{@code /entity-graph} 只给图谱（节点 = 出现在关系里的实体，天然有界且每条边都在图上）， {@code /entities} 与 {@code
 * /relations} 给表格（库里分页）。三个请求换来的是"每一屏都在它自己的尺度上 取数"，而不是给所有人看同一份被截断的快照。
 *
 * <p>★ 权限点 {@code knowledge:view}：这一页只是"看清库里抽到了什么"，不改任何数据。 与 {@code EntityMergeController} 同口径 ——
 * 那个的 GET 用的是同一个权限点。
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases/{kbId}")
public class EntityCatalogController {

  private final EntityCatalogService catalog;
  private final EntityGraphRebuildService rebuilds;
  private final EntityExtractionService extractions;
  private final SegmentRepository segments;
  private final EntityQualityScanner scanner;
  private final EntityReviewService reviews;

  public EntityCatalogController(
      EntityCatalogService catalog,
      EntityGraphRebuildService rebuilds,
      EntityExtractionService extractions,
      SegmentRepository segments,
      EntityQualityScanner scanner,
      EntityReviewService reviews) {
    this.catalog = catalog;
    this.rebuilds = rebuilds;
    this.extractions = extractions;
    this.segments = segments;
    this.scanner = scanner;
    this.reviews = reviews;
  }

  /**
   * 图谱：节点只含出现在关系里的实体，边取全量（有上限）。
   *
   * @param relationLimit 关系上限（默认 2000）
   */
  @GetMapping("/entity-graph")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<EntityCatalogService.GraphView> graph(
      @PathVariable UUID kbId, @RequestParam(defaultValue = "2000") int relationLimit) {
    return ApiResponse.ok(catalog.graph(kbId, relationLimit));
  }

  /**
   * 实体表格的一页。
   *
   * @param type 只看某一类（组织 / 人名 / 职责 / 文书 / 术语）
   * @param keyword 名字包含
   * @param page 页码，从 1 开始
   * @param size 每页条数（默认 50，最多 500）
   */
  @GetMapping("/entities")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<EntityCatalogService.PageView<EntityCatalogService.NodeView>> entities(
      @PathVariable UUID kbId,
      @RequestParam(required = false) String type,
      @RequestParam(required = false) String keyword,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "50") int size) {
    return ApiResponse.ok(catalog.entities(kbId, type, keyword, page, size));
  }

  /**
   * 关系表格的一页。
   *
   * @param page 页码，从 1 开始
   * @param size 每页条数（默认 50，最多 500）
   */
  @GetMapping("/relations")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<EntityCatalogService.PageView<EntityCatalogService.RelationRowView>> relations(
      @PathVariable UUID kbId,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "50") int size) {
    return ApiResponse.ok(catalog.relations(kbId, page, size));
  }

  /**
   * 起一次图谱重建（不重新上传、不重建库）。
   *
   * <p>改完字典/后缀/人名清单之后必须调它 —— 否则界面上会同时存在"新配置"和"旧结果"。
   *
   * <p>★ 立刻返回 {@code runId} 而不是等它跑完：21 篇 457 段要 1~2 分钟，同步请求会一直转圈到网关 超时。前台拿 {@code runId} 去轮询 {@code
   * /entity-graph/rebuild/{runId}}。
   *
   * <p>★ 同一库已有重建在跑 ⇒ <b>409</b> 并带上那条 runId（前台可以直接接着轮询，而不是弹一句 "请稍后重试"）。挡住并发的是数据库的部分唯一索引，不是这里的判断。
   */
  @PostMapping("/entity-graph/rebuild")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<RebuildStarted> rebuild(@PathVariable UUID kbId) {
    try {
      return ApiResponse.ok(new RebuildStarted(rebuilds.start(kbId, "REBUILD")));
    } catch (DuplicateKeyException busy) {
      throw new BusinessException(
          ErrorCode.CONFLICT,
          "这个知识库正在重建图谱，不能重复发起",
          rebuilds
              .running(kbId)
              .map(run -> "正在跑的那一次是 " + run.id() + "，已处理 " + run.documentCount() + " 篇")
              .orElse("请稍候再试"));
    }
  }

  /** 一次重建的进度。跑完且已切换时 {@code status} 会是 {@code ACTIVE}。 */
  @GetMapping("/entity-graph/rebuild/{runId}")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<ExtractionRun> rebuildStatus(
      @PathVariable UUID kbId, @PathVariable UUID runId) {
    return ApiResponse.ok(
        rebuilds
            .find(runId)
            .filter(run -> run.kbId().equals(kbId))
            .orElseThrow(
                () -> new BusinessException(ErrorCode.NOT_FOUND, "找不到这次重建", "它可能来自别的知识库，或者已经被清理")));
  }

  /** 重建历史（最新在前），界面上的「上次重建于」用它。 */
  /**
   * 试抽：按当前配置跑一遍抽取，**不写库**。
   *
   * <p>两种输入：贴一段文本（{@code text}），或指定库里的一篇文档（{@code documentId}，取它的全部分段）。 后者更接近真实效果 —— 真实抽取就是按分段跑的。
   *
   * <p>★ 权限点 {@code knowledge:view}：它不改任何数据，与"看重抽结果"是同一件事。
   */
  @PostMapping("/entity-graph/preview")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<EntityExtractionService.Preview> preview(
      @PathVariable UUID kbId, @RequestBody PreviewBody body) {
    String text = body.text();
    if (body.documentId() != null) {
      text =
          segments.findByDocumentId(body.documentId()).stream()
              .map(segment -> segment.content())
              .collect(Collectors.joining("\n"));
    }
    return ApiResponse.ok(extractions.preview(kbId, text));
  }

  /** 试抽的入参：两者给一个即可，都给了以 {@code documentId} 为准。 */
  public record PreviewBody(UUID documentId, String text) {}

  /**
   * 违规清单：库里哪些实体看起来是抽错的，以及为什么。
   *
   * <p>★ 它不改任何东西，也不做人工复核 —— 只把"哪一条不对"摊开。改完规则前后比同一张清单， "提升了"才有据可依。
   */
  @GetMapping("/entity-graph/issues")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<EntityQualityScanner.Scan> issues(@PathVariable UUID kbId) {
    return ApiResponse.ok(scanner.scan(kbId));
  }

  @GetMapping("/entity-graph/runs")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<List<ExtractionRun>> runs(@PathVariable UUID kbId) {
    return ApiResponse.ok(rebuilds.history(kbId));
  }

  /**
   * 人工裁决一条实体。
   *
   * <p>★ 这是 `anchor_allowed` 的唯一写入口 —— 没有它，S4 那道锚点闸门只是一列永远为 true 的字段。
   *
   * <p>三个动作：`APPROVED` 放行（人看过就够了，哪怕自动判据判它坏）、`REJECTED` 拦下 （检索按名字命中也跳过它）、`RENAMED` 改名并放行。
   */
  @PostMapping("/entities/{entityId}/review")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<Void> review(
      @PathVariable UUID kbId, @PathVariable UUID entityId, @RequestBody ReviewBody body) {
    EntityReviewService.Verdict verdict;
    try {
      verdict = EntityReviewService.Verdict.valueOf(body.verdict() == null ? "" : body.verdict());
    } catch (IllegalArgumentException e) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "review 要给出 APPROVED / REJECTED / RENAMED", null);
    }
    try {
      reviews.review(kbId, entityId, verdict, body.name());
    } catch (IllegalArgumentException e) {
      // 重名、名字为空、实体已不存在 —— 都是调用方能改的，用 400 带出去
      throw new BusinessException(ErrorCode.BAD_REQUEST, e.getMessage(), null);
    }
    return ApiResponse.ok(null);
  }

  /** 一次裁决。`name` 仅 `RENAMED` 时需要。 */
  public record ReviewBody(String verdict, String name) {}

  /** 刚起的那次重建。 */
  public record RebuildStarted(UUID runId) {}
}
