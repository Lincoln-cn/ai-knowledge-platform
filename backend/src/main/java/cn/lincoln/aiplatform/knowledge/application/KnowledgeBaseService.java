package cn.lincoln.aiplatform.knowledge.application;

import cn.lincoln.aiplatform.knowledge.domain.ImportType;
import cn.lincoln.aiplatform.knowledge.domain.KnowledgeBase;
import cn.lincoln.aiplatform.knowledge.domain.KnowledgeBaseKind;
import cn.lincoln.aiplatform.knowledge.domain.KnowledgeBaseRepository;
import cn.lincoln.aiplatform.platform.access.AccessScopePort;
import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.Grant;
import cn.lincoln.aiplatform.platform.access.ScopeFilter;
import cn.lincoln.aiplatform.platform.access.Subject;
import cn.lincoln.aiplatform.platform.access.SubjectKind;
import cn.lincoln.aiplatform.platform.dictionary.DictionaryKind;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.retrieval.NoRefStrategy;
import cn.lincoln.aiplatform.platform.retrieval.RetrievalMode;
import cn.lincoln.aiplatform.platform.web.PageResult;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 知识库建档（第 5 周 · 0.2.0 批 1）—— 七个端点的用例层。
 *
 * <h3>★ 三条纪律（{@code 08 §4.4}</h3>
 *
 * <ol>
 *   <li><strong>列表按 {@code dataScope} 拼进查询</strong>（仓储的 {@code Specification}），不是查完再筛
 *   <li><strong>看不见的库一律 404 而不是 403</strong> —— 403 等于确认"这个 id 存在"，是可被枚举的信息泄漏
 *   <li><strong>ownerId / visibility 不接受前端传</strong>：创建时 ownerId = JWT 的 {@code sub}，visibility =
 *       {@code PRIVATE}（一律收窄）
 * </ol>
 *
 * <h3>★ 幂等（{@code clientRequestId}）</h3>
 *
 * <p>同一 {@code clientRequestId} 重复创建返回<strong>既有库</strong>，而不是「名称已存在」。 原因：建库成功但后续上传失败后，用户会点「重试」——
 * 若第二次创建被"名称已存在"卡住， 用户既不能继续导入、也找不到刚才那个库；换个名字再建则留下孤儿库。 幂等键的唯一性是 (clientRequestId, ownerId)：
 * 幂等是「同一个调用方的重试」，不是「全平台一个命名空间」。
 */
@Service
public class KnowledgeBaseService {

  private static final int MAX_PAGE_SIZE = 100;

  /** 分类清单的兜底字典（与前端 mock 的四类对齐）。库里的其它分类会追加在后面。 */
  private static final List<String> DEFAULT_CATEGORIES = List.of("制度规范", "产品资料", "行业标准", "其他");

  private final KnowledgeBaseRepository bases;
  private final AccessScopePort accessScope;

  /**
   * ★ 共享主体的存在性校验口（{@code 07 §8.2}）：写错一个 id 的授权 = <strong>静默没共享出去</strong>，
   * 所以写入口必须能问"这个账号/角色/部门真的存在吗"。口径（含"软删账号不算存在""停用部门不接受新共享"） 收在实现里一处，见 {@code GrantSubjectAdapter}。
   */
  private final cn.lincoln.aiplatform.platform.access.GrantSubjectPort grantSubjects;

  /**
   * ★ 库分类的**唯一真源**（第 19 周统一点）：以前这里硬编码一份 {@code DEFAULT_CATEGORIES}、 而建库下拉从字典取 ⇒
   * 两个来源迟早漂（开发库实测：筛选里能看到「合同」、建库时却选不到）。
   */
  private final cn.lincoln.aiplatform.platform.dictionary.DictionaryService dictionaries;

  /** 个人库只问名字，其余走默认：默认向量模型从这里取（端口在 knowledge.domain，实现 JDBC 直查 ai_model）。 */
  private final cn.lincoln.aiplatform.knowledge.domain.ModelCapabilityPort modelCapability;

  public KnowledgeBaseService(
      KnowledgeBaseRepository bases,
      AccessScopePort accessScope,
      cn.lincoln.aiplatform.platform.access.GrantSubjectPort grantSubjects,
      cn.lincoln.aiplatform.platform.dictionary.DictionaryService dictionaries,
      cn.lincoln.aiplatform.knowledge.domain.ModelCapabilityPort modelCapability) {
    this.bases = bases;
    this.accessScope = accessScope;
    this.grantSubjects = grantSubjects;
    this.dictionaries = dictionaries;
    this.modelCapability = modelCapability;
  }

  // ────────────────────────── 查询 ──────────────────────────

  @Transactional(readOnly = true)
  public PageResult<KnowledgeBaseView> list(
      String category, Boolean enabled, Boolean mine, String keyword, Integer page, Integer size) {
    // ★ 空串等同不筛选（真前端会传 ?keyword=&page=1）—— 归一成 null，仓储侧不拼谓词
    String safeKeyword = (keyword == null || keyword.isBlank()) ? null : keyword.trim();
    String safeCategory = (category == null || category.isBlank()) ? null : category.trim();
    int safeSize = size == null ? 20 : Math.min(Math.max(1, size), MAX_PAGE_SIZE);
    int safePage = page == null ? 1 : Math.max(1, page);
    boolean safeMine = mine != null && mine;

    ScopeFilter scope = accessScope.currentScope();
    List<KnowledgeBase> found =
        bases.search(
            scope,
            safeCategory,
            enabled,
            safeMine,
            safeKeyword,
            (safePage - 1) * safeSize,
            safeSize);
    // ★ countSearch 与 search 共用同一份谓词 —— total 必须是过滤之后的数
    long total = bases.countSearch(scope, safeCategory, enabled, safeMine, safeKeyword);
    return PageResult.of(found.stream().map(this::toView).toList(), total, safePage, safeSize);
  }

  /**
   * 单条详情。★ <strong>看不见 ⇒ 404</strong>（而不是 403）： 返 403 等于确认"这个 id 存在但你没权限"，那是可被枚举的信息泄漏（{@code 08
   * §4.4.3} 纪律 2）。
   */
  @Transactional(readOnly = true)
  public KnowledgeBaseView get(UUID id) {
    return toView(requireVisible(id));
  }

  /**
   * 我的个人库（{@code 13 §11.2}）。没有就返回 null —— 前端据此显示「创建我的知识库」。
   *
   * <p>★ 它是独立入口，<b>不在</b>共享列表里：个人库顺着列表/选择器/分享面对外长出去时，三处都不会报错。
   */
  @Transactional(readOnly = true)
  public KnowledgeBaseView personal(UUID currentUserId) {
    return bases.findPersonal(currentUserId).map(this::toView).orElse(null);
  }

  /**
   * 惰性创建「我的资料」个人库。
   *
   * <p>★ 建库只问名字：分类留空、导入类型本地上传、密级上限 INTERNAL、向量模型取一个已启用的 EMBEDDING 模型。 没有可用向量模型时明确
   * 400（而不是建出一个永远不能向量化的库）。
   *
   * <p>★ 并发首次上传可能同时建：库层 {@code uq_kb_personal_owner} 兜底，撞唯一键就重查并返回既有那行。
   */
  @Transactional
  public KnowledgeBaseView createPersonal(String name, UUID currentUserId) {
    var existing = bases.findPersonal(currentUserId);
    if (existing.isPresent()) {
      return toView(existing.get());
    }
    if (name == null || name.isBlank() || name.length() > 30) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "个人知识库名称必须是 1–30 字");
    }
    UUID embeddingModelId = modelCapability.defaultEmbeddingModelId();
    if (embeddingModelId == null) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "还没有可用的向量模型", "先在「模型」页登记并启用一个 EMBEDDING 模型，个人资料才能向量化并参与检索");
    }
    try {
      KnowledgeBase base =
          KnowledgeBase.personal(
              UUID.randomUUID(), name.trim(), currentUserId, embeddingModelId, currentUserId);
      return toView(bases.save(base));
    } catch (DataIntegrityViolationException e) {
      return bases.findPersonal(currentUserId).map(this::toView).orElseThrow(() -> e);
    }
  }

  /** 分类清单（含每个分类下当前用户可见的库数）。★ 选项来自**字典**，计数来自库。 */
  @Transactional(readOnly = true)
  public List<KnowledgeCategoryView> categories() {
    ScopeFilter scope = accessScope.currentScope();
    var counts = bases.countByCategory(scope);
    java.util.Map<String, Long> byName = new java.util.LinkedHashMap<>();
    for (Object[] row : counts) {
      byName.put((String) row[0], (Long) row[1]);
    }
    List<KnowledgeCategoryView> result = new java.util.ArrayList<>();
    java.util.Set<String> seen = new java.util.LinkedHashSet<>();
    // ① 先按字典的清单（= 建库下拉的那一份）出选项，计数从库里的分组来（该分类暂无库就显示 0）
    for (var item : dictionaries.items(DictionaryKind.KB_CATEGORY, false)) {
      result.add(
          new KnowledgeCategoryView(
              item.code(), item.label(), byName.getOrDefault(item.code(), 0L)));
      seen.add(item.code());
    }
    // ② 再补上"库里有、字典里没有"的取值 —— ★ 必须补，否则那些库在筛选器里**消失**（静默藏数据）。
    //    它们的出现本身是个信号：说明有取值没进字典（历史数据，或有人绕过了建库接口）。
    byName.forEach(
        (name, count) -> {
          if (!seen.contains(name)) {
            result.add(new KnowledgeCategoryView(name, name, count));
          }
        });
    return result;
  }

  // ────────────────────────── 创建 ──────────────────────────

  /**
   * 建库。
   *
   * <p>★ {@code ownerId} 只能是当前用户（从 JWT 的 {@code sub} 取），<em>不接受前端传</em>； {@code visibility} 一律
   * {@code PRIVATE}。
   *
   * <p>★ {@code maxClassification}（ceiling）<strong>必填</strong>：缺了它「文档密级 ≤ ceiling」的入库校验就没有依据（{@code
   * 13 §6}）。
   *
   * <p>★ 幂等：同一 {@code clientRequestId} 重复创建返回既有库。为什么见类注释。
   */
  @Transactional
  public KnowledgeBaseView create(
      String name,
      String category,
      String description,
      String icon,
      ImportType importType,
      UUID embeddingModelId,
      ClassificationLevel maxClassification,
      String clientRequestId,
      UUID currentUserId) {
    if (maxClassification == null) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "库的密级上限必填", "为这个知识库选择允许装入的最高密级（公开/内部/秘密/机密）—— 它是入库校验的依据（13 §6）");
    }
    if (name == null || name.isBlank() || name.length() > 30) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "知识库名称必须是 1–30 字");
    }
    if (description != null && description.length() > 200) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "知识库描述不能超过 200 字");
    }

    // ★ 幂等重放：先查既有库，命中就直接返回 —— 不是「名称已存在」
    if (clientRequestId != null && !clientRequestId.isBlank()) {
      var existing = bases.findByClientRequestIdAndOwnerId(clientRequestId.trim(), currentUserId);
      if (existing.isPresent()) {
        return toView(existing.get());
      }
    }

    KnowledgeBase base;
    try {
      base =
          new KnowledgeBase(
              UUID.randomUUID(),
              name,
              category,
              description,
              icon,
              importType,
              embeddingModelId,
              maxClassification,
              currentUserId,
              clientRequestId == null || clientRequestId.isBlank() ? null : clientRequestId.trim(),
              currentUserId);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, e.getMessage());
    }
    return toView(bases.save(base));
  }

  // ────────────────────────── 更新 ──────────────────────────

  /** 改库。★ 看不见的库返 404（同 {@link #get}）。 ownerId 不可改 —— 转让是显式动作，不是改个字段。 */
  @Transactional
  public KnowledgeBaseView update(
      UUID id,
      String name,
      String category,
      String description,
      String icon,
      ClassificationLevel maxClassification,
      UUID currentUserId) {
    KnowledgeBase base = requireVisible(id);
    try {
      if (name != null) {
        base.rename(name);
      }
      if (category != null) {
        base.changeCategory(category);
      }
      if (description != null) {
        base.changeDescription(description);
      }
      if (icon != null) {
        base.changeIcon(icon);
      }
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, e.getMessage());
    }
    // ceiling 可改（尚无文档时改是安全的）；有文档后的收紧/放宽校验随文档段补
    if (maxClassification != null) {
      base.changeMaxClassification(maxClassification);
    }
    base.setUpdatedBy(currentUserId);
    return toView(bases.save(base));
  }

  /** 启用/停用。★ 看不见的库返 404。 */
  @Transactional
  public KnowledgeBaseView setEnabled(UUID id, boolean enabled, UUID currentUserId) {
    KnowledgeBase base = requireVisible(id);
    if (enabled) {
      base.enable();
    } else {
      base.disable();
    }
    base.setUpdatedBy(currentUserId);
    return toView(bases.save(base));
  }

  /** 删除（软删）。★ 看不见的库返 404。 文档与分段的连带删除随文档段落地；本段只落聚合根的软删（{@code 02 §5.1}：软删仅聚合根）。 */
  @Transactional
  public void delete(UUID id, UUID currentUserId) {
    KnowledgeBase base = requireVisible(id);
    base.markDeleted(Instant.now(), currentUserId);
    bases.save(base);
  }

  // ────────────────────────── 共享授权（T302）──────────────────────────

  /**
   * 覆盖式写入共享授权（{@code PUT /knowledge-bases/:id/grants}）。
   *
   * <p>★ 两道校验都必须在这里、而且必须给<strong>可读原因</strong>：
   *
   * <ol>
   *   <li><strong>主体必须真实存在</strong>（{@code GrantSubjectPort}）：写错一个 id 的授权 = 静默没共享出去 ——
   *       对方看不到，写的人以为共享了，症状与"没共享过"一模一样。
   *   <li><strong>每条授权至少要有一个动作</strong>：动作回答"能拿它做什么"，空动作的授权谁也不满足， 只会让界面显示"已共享"。
   * </ol>
   *
   * <p>★ 看不见的库返 404（与其它写端点同口径）：403 等于确认这个 id 存在。
   */
  @Transactional
  public KnowledgeBaseView replaceGrants(UUID id, List<Grant> grants, UUID currentUserId) {
    KnowledgeBase base = requireVisible(id);
    List<Grant> incoming = grants == null ? List.of() : List.copyOf(grants);
    for (Grant grant : incoming) {
      requireShareableSubject(grant);
      if (grant.actions() == null || grant.actions().isEmpty()) {
        throw new BusinessException(
            ErrorCode.BAD_REQUEST, "每条共享授权至少要有一个动作", "给这个主体选一个动作（例如「可以查看」）再保存");
      }
    }
    base.replaceGrants(incoming);
    base.setUpdatedBy(currentUserId);
    return toView(bases.save(base));
  }

  /** 主体不存在（或已软删 / 部门已停用）⇒ 400 + 可读原因。★ 错误消息里用中文类别名，不把机器码甩给用户。 */
  private void requireShareableSubject(Grant grant) {
    Subject subject = grant.subject();
    if (subject != null && grantSubjects.exists(subject.kind(), subject.id())) {
      return;
    }
    String what = subject == null ? "（未指定主体）" : kindLabel(subject.kind()) + " " + subject.id();
    throw new BusinessException(
        ErrorCode.BAD_REQUEST,
        "共享主体不存在：" + what,
        "重新选择一个主体再保存。★ 写错 id 的授权不会报错，但对方永远看不到这个库；已停用的部门也不能接受新的共享");
  }

  private static String kindLabel(SubjectKind kind) {
    if (kind == null) {
      return "主体";
    }
    return switch (kind) {
      case USER -> "账号";
      case ROLE -> "角色";
      case ORG -> "部门";
      case GROUP, LINK -> "主体";
    };
  }

  // ────────────────────────── 检索参数（第 10 周 · 0.3.2）──────────────────────────

  /**
   * 读检索参数（{@code GET /knowledge-bases/:id/retrieval}）。
   *
   * <p>★ 新库回的是<strong>默认值</strong>而不是 404（mock 的注释写明了这条：否则设置面板刚建好的库会弹"不存在"）。
   * 而"回默认值"这件事是<strong>库自己给的</strong> —— 四列 {@code not null default}（{@code V20}），
   * 不需要应用层兜底；应用层兜底反而会掩盖"列没建上"。
   */
  @Transactional(readOnly = true)
  public RetrievalParamsView retrievalParams(UUID id) {
    return toRetrievalParamsView(requireVisible(id));
  }

  /**
   * 改检索参数（{@code PUT /knowledge-bases/:id/retrieval}，契约是 Partial）。
   *
   * <p>★ 与其它写端点同口径：看不见的库返 404（不返 403 —— 403 等于确认 id 存在）。
   */
  @Transactional
  public RetrievalParamsView updateRetrievalParams(
      UUID id,
      String mode,
      Double threshold,
      Integer topN,
      String noRefStrategy,
      Integer queryCount,
      Boolean decomposeEnabled,
      Integer maxSubQuestions,
      Boolean multiHopEnabled,
      Integer maxHops,
      UUID currentUserId) {
    KnowledgeBase base = requireVisible(id);
    try {
      base.changeRetrievalParams(
          parseRetrievalMode(mode),
          threshold,
          topN,
          parseNoRefStrategy(noRefStrategy),
          queryCount,
          decomposeEnabled,
          maxSubQuestions,
          multiHopEnabled,
          maxHops);
    } catch (IllegalArgumentException e) {
      // 领域层抛的是"范围不对"这类可读原因，这里统一翻成 400（与知识库其它字段同口径）
      throw new BusinessException(ErrorCode.BAD_REQUEST, e.getMessage());
    }
    base.setUpdatedBy(currentUserId);
    return toRetrievalParamsView(bases.save(base));
  }

  private static RetrievalParamsView toRetrievalParamsView(KnowledgeBase base) {
    return new RetrievalParamsView(
        base.retrievalMode(),
        base.retrievalThreshold(),
        base.retrievalTopN(),
        base.retrievalNoRefStrategy(),
        base.retrievalQueryCount(),
        base.retrievalDecomposeEnabled(),
        base.retrievalMaxSubQuestions(),
        base.retrievalMultiHopEnabled(),
        base.retrievalMaxHops());
  }

  /**
   * ★ 空值要原样返回 null（= "这次不改这个字段"），不能回落到默认值 —— 否则 Partial 更新会把没传的字段全部重置成默认（用户改一个 TopN 就把模式打回 HYBRID）。
   */
  private static RetrievalMode parseRetrievalMode(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return RetrievalMode.parse(raw);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, e.getMessage());
    }
  }

  private static NoRefStrategy parseNoRefStrategy(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return NoRefStrategy.parse(raw);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, e.getMessage());
    }
  }

  // ────────────────────────── 内部 ──────────────────────────

  /**
   * 按 id 取库，并做可见性判定。★ 不可见与不存在<strong>同一个</strong> {@link ErrorCode#NOT_FOUND}。
   *
   * <p>★ 用 {@link AccessScopePort#canSee} 而不是自己再写一遍"看 ownerId、再看 visibility、再看 grants" —— 那正是
   * {@code OwnedResource} 要消灭的复制（{@code 07 §3.3}）。
   */
  private KnowledgeBase requireVisible(UUID id) {
    KnowledgeBase base =
        bases
            .findById(id)
            .orElseThrow(
                () -> new BusinessException(ErrorCode.NOT_FOUND, "知识库不存在", "它可能已被删除，或你没有访问权限"));
    // ★ 个人库的可见性不受数据范围影响：连 ALL（管理员）也只能看自己的那一行。
    //   否则“仅自己可见”会被“管理员本来就能看全部”悄悄放大，而列表侧又是恒 SHARED，两处口径对不上。
    if (base.kind() == KnowledgeBaseKind.PERSONAL) {
      UUID me = accessScope.currentScope().me();
      if (me == null || !me.equals(base.ownerId())) {
        throw new BusinessException(ErrorCode.NOT_FOUND, "知识库不存在", "它可能已被删除，或你没有访问权限");
      }
    }
    if (!accessScope.canSee(base)) {
      // ★ 404 而不是 403：区分"看不见"与"不存在"等于告诉越权者这个 ID 真实存在
      throw new BusinessException(ErrorCode.NOT_FOUND, "知识库不存在", "它可能已被删除，或你没有访问权限");
    }
    return base;
  }

  private KnowledgeBaseView toView(KnowledgeBase base) {
    // ★ embeddingModelName 暂回空串：向量模型的显示名属于 modelcatalog，
    //   而它的 domain 类型是模块内部 API（Modulith 会拦）。等模型引用/展示
    //   随文档段一起落地时，走 application 层的公开 API 填这个字段。
    // ★ 计数**实时从库算**（#35）：实体上那四个冗余列从来没被写过 ⇒ 卡片永远显示 0 且不报错。
    //   一条小聚合 SQL（都走索引）换"不可能漂"，这笔账在本项目是划算的（同"进度读数来自库"）。
    return KnowledgeBaseView.from(base, "", bases.countsFor(base.id()));
  }
}
