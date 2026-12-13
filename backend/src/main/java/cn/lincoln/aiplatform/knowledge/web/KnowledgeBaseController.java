package cn.lincoln.aiplatform.knowledge.web;

import cn.lincoln.aiplatform.knowledge.application.KnowledgeBaseService;
import cn.lincoln.aiplatform.knowledge.application.KnowledgeBaseView;
import cn.lincoln.aiplatform.knowledge.application.KnowledgeCategoryView;
import cn.lincoln.aiplatform.knowledge.domain.ImportType;
import cn.lincoln.aiplatform.platform.access.ClassificationLevel;
import cn.lincoln.aiplatform.platform.access.Grant;
import cn.lincoln.aiplatform.platform.access.Subject;
import cn.lincoln.aiplatform.platform.access.SubjectKind;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import cn.lincoln.aiplatform.platform.web.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 知识库端点（契约 {@code frontend/src/api/knowledge.ts} 的 7 个端点）。
 *
 * <p>★ 权限点（{@code 07 §4.1}）：
 *
 * <ul>
 *   <li>{@code GET} ⇒ {@code knowledge:view}
 *   <li>{@code POST} ⇒ {@code knowledge:create}
 *   <li>{@code PUT} / {@code DELETE} / {@code PATCH} ⇒ {@code knowledge:manage}
 * </ul>
 *
 * <p>★ 这些写端点<strong>必须</strong>带 {@code @PreAuthorize}：{@code AuthorizationDeclarationTest}
 * 会在构建期检查，漏一个就红。
 *
 * <p>★ {@code ownerId} / {@code visibility} <strong>不在请求体里</strong>： 创建时 ownerId = JWT 的 {@code
 * sub}、visibility = {@code PRIVATE}（{@code 08 §4.4.4} 一律收窄）。 请求体里多余的同名字段被忽略（契约里本就没有这些请求字段）。
 *
 * <p>★ 路径上 {@code /categories} 必须声明在 {@code /{id}} 之前可读性更好； Spring MVC
 * 的路径匹配会优先选字面量更具体的模式，所以顺序不影响正确性， 但写在一起是为了让"这两条会抢路径"这件事在代码里可见。
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases")
public class KnowledgeBaseController {

  private final KnowledgeBaseService knowledgeBaseService;

  public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService) {
    this.knowledgeBaseService = knowledgeBaseService;
  }

  // ────────────────────────── 查询 ──────────────────────────

  /**
   * 分页列表。★ 范围（{@code dataScope}）与筛选<strong>拼进查询</strong>，不是查完再筛 —— {@code total} 与页内条数同口径。
   *
   * @param mine 只看自己名下的（契约 {@code KnowledgeBaseQuery.mine}）；不传 = 按数据范围给全部可见的
   */
  @GetMapping
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<PageResult<KnowledgeBaseView>> list(
      @RequestParam(required = false) String category,
      @RequestParam(required = false) Boolean enabled,
      @RequestParam(required = false) Boolean mine,
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    return ApiResponse.ok(knowledgeBaseService.list(category, enabled, mine, keyword, page, size));
  }

  /** 分类清单（含每个分类下的可见库数）。 */
  @GetMapping("/categories")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<List<KnowledgeCategoryView>> categories() {
    return ApiResponse.ok(knowledgeBaseService.categories());
  }

  /**
   * 我的个人库（{@code 13 §11.2}）：独立入口，<b>不是</b>共享列表里的一张卡。
   *
   * <p>★ 没有就返回 {@code data: null}，不自动建 —— 建库是用户的动作（只问名字），不是 GET 的副作用。
   */
  @GetMapping("/personal")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<KnowledgeBaseView> personal(@AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(knowledgeBaseService.personal(UUID.fromString(jwt.getSubject())));
  }

  /** 单条详情。★ 看不见的库返 <strong>404</strong> 而不是 403。 */
  @GetMapping("/{id}")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<KnowledgeBaseView> get(@PathVariable UUID id) {
    return ApiResponse.ok(knowledgeBaseService.get(id));
  }

  // ────────────────────────── 写 ──────────────────────────

  /**
   * 创建我的个人库：只问名字，其余默认。重复调用返回既有那一行。
   *
   * <p>★ 门禁是 {@code knowledge:create-personal}（{@code #391}）：普通用户能建自己的库， 但不能借这个点建共享库 —— 后者仍要 {@code
   * knowledge:create}（见 {@link #create}）。
   */
  @PostMapping("/personal")
  @PreAuthorize("hasAuthority('knowledge:create-personal')")
  public ApiResponse<KnowledgeBaseView> createPersonal(
      @Valid @RequestBody PersonalKnowledgeBaseBody body, @AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(
        knowledgeBaseService.createPersonal(body.name(), UUID.fromString(jwt.getSubject())));
  }

  /**
   * 建库。★ 幂等：同一 {@code clientRequestId} 重复创建返回既有库（见 {@code KnowledgeBaseService} 类注释）。
   *
   * <p>★ {@code maxClassification}（ceiling）<strong>必填</strong>： 缺失 ⇒ 400「库的密级上限必填」（{@code 13 §6}）。
   */
  @PostMapping
  @PreAuthorize("hasAuthority('knowledge:create')")
  public ApiResponse<KnowledgeBaseView> create(
      @Valid @RequestBody CreateKnowledgeBaseBody body, @AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(
        knowledgeBaseService.create(
            body.name(),
            body.category(),
            body.description(),
            body.icon(),
            body.importType(),
            parseUuid(body.embeddingModelId(), "向量模型"),
            body.maxClassification(),
            body.clientRequestId(),
            UUID.fromString(jwt.getSubject())));
  }

  /** 改库。★ ownerId 不可改 —— 转让是显式动作，不是改个字段。 */
  @PutMapping("/{id}")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<KnowledgeBaseView> update(
      @PathVariable UUID id,
      @RequestBody UpdateKnowledgeBaseBody body,
      @AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(
        knowledgeBaseService.update(
            id,
            body.name(),
            body.category(),
            body.description(),
            body.icon(),
            body.maxClassification(),
            UUID.fromString(jwt.getSubject())));
  }

  /** 启用/停用。停用后不参与检索，数据保留。 */
  @PatchMapping("/{id}/enabled")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<KnowledgeBaseView> setEnabled(
      @PathVariable UUID id, @RequestBody EnabledBody body, @AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(
        knowledgeBaseService.setEnabled(id, body.enabled(), UUID.fromString(jwt.getSubject())));
  }

  /** 删除。★ 连同文档与分段一并移除是后续段的职责；本段先落聚合根软删。 */
  @DeleteMapping("/{id}")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<Void> delete(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
    knowledgeBaseService.delete(id, UUID.fromString(jwt.getSubject()));
    return ApiResponse.ok();
  }

  /**
   * 覆盖式写入共享授权（契约 {@code setKnowledgeBaseGrants} / {@code 07 §8.1}）。
   *
   * <p>★ <strong>共享给部门</strong>走的就是这条：{@code subject.kind = ORG}、{@code subject.id} = 部门 id。
   * 判定侧"含下级"由 {@code ScopeFilter} 的祖先链负责（{@code 07 §11.3}），写入口不必知道这件事。
   *
   * <p>★ 空数组 = 收回全部共享（库回到 {@code private}）—— 与助手的 {@code PUT /assistants/:id/grants} 同形状，
   * 前端可以用同一套对话框逻辑。
   */
  @PutMapping("/{id}/grants")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<KnowledgeBaseView> replaceGrants(
      @PathVariable UUID id, @RequestBody GrantsBody body, @AuthenticationPrincipal Jwt jwt) {
    return ApiResponse.ok(
        knowledgeBaseService.replaceGrants(id, toGrants(body), UUID.fromString(jwt.getSubject())));
  }

  /** 把契约形状（{@code { grants: [{ subject, actions, expiresAt, canDelegate }] }}）翻成平台值对象。 */
  private static List<Grant> toGrants(GrantsBody body) {
    if (body == null || body.grants() == null) {
      return List.of();
    }
    List<Grant> grants = new ArrayList<>();
    for (GrantBody raw : body.grants()) {
      if (raw == null || raw.subject() == null) {
        throw new BusinessException(
            ErrorCode.BAD_REQUEST, "每条共享授权都要有主体", "选择共享给谁（账号 / 角色 / 部门）再保存");
      }
      grants.add(
          new Grant(
              new Subject(parseSubjectKind(raw.subject().kind()), raw.subject().id()),
              raw.actions() == null ? Set.of() : Set.copyOf(raw.actions()),
              raw.expiresAt(),
              Boolean.TRUE.equals(raw.canDelegate())));
    }
    return grants;
  }

  /**
   * 契约里的 {@code kind} 是字符串，必须是枚举里的机器码。
   *
   * <p>★ 不合法 ⇒ <strong>400 + 可读原因</strong>（列出合法取值）：静默忽略等于"共享没生效而界面显示成功"。
   */
  private static SubjectKind parseSubjectKind(String raw) {
    try {
      return SubjectKind.valueOf(raw);
    } catch (IllegalArgumentException | NullPointerException e) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "共享主体种类只支持 USER / ROLE / ORG，收到：" + raw);
    }
  }

  // ────────────────────────── 请求体 ──────────────────────────

  /**
   * 建库请求体（契约 {@code CreateKnowledgeBaseBody}）。
   *
   * <p>★ <b>没有 ownerId / visibility</b>：它们由后端写入（{@code 08 §4.4.4}）。 请求体里多余的同名 JSON 字段被 Jackson 忽略
   * —— 关键是服务端写入的值不被覆盖。
   *
   * @param maxClassification ceiling（{@code 13 §6}）。★ <b>必填</b> —— 服务层再校验一次，错误文案说清「库的密级上限必填」
   * @param clientRequestId 幂等键；同一键重复创建返回既有库
   */
  record CreateKnowledgeBaseBody(
      @NotBlank String name,
      // ★ 这三个字段 DB 层是 not null，而 API 层原先没有校验 ⇒ 缺一个就是
      //   `violates not-null constraint` 的 500（#327）。校验放在这里，报错才是 400 + 字段名。
      @NotBlank(message = "库分类必填") String category,
      String description,
      String icon,
      @NotNull(message = "导入方式必填") ImportType importType,
      @NotBlank(message = "向量模型必填") String embeddingModelId,
      @NotNull(message = "库的密级上限必填") ClassificationLevel maxClassification,
      String clientRequestId) {}

  /**
   * 改库请求体（契约 {@code Partial<CreateKnowledgeBaseBody>}）—— 全字段可选，只改传了的那些。
   *
   * <p>★ 不含 {@code importType}（BR-03-01：创建时选定后不可更改）与 {@code clientRequestId}（幂等键属于创建）。
   */
  record UpdateKnowledgeBaseBody(
      String name,
      String category,
      String description,
      String icon,
      ClassificationLevel maxClassification) {}

  /** 个人库请求体：只问名字（其余由服务端取默认）。 */
  record PersonalKnowledgeBaseBody(@NotBlank(message = "个人知识库名称必填") String name) {}

  /** 启用位请求体（契约 {@code setKnowledgeBaseEnabled} 的 body）。 */
  record EnabledBody(boolean enabled) {}

  /** 共享授权请求体（契约 {@code setKnowledgeBaseGrants}）：{@code { grants: [...] }}，**覆盖式**。 */
  record GrantsBody(List<GrantBody> grants) {}

  /** 一条授权（契约 {@code Grant}）。{@code expiresAt} / {@code canDelegate} 是形状口子，缺省即"永久、不可转授"。 */
  record GrantBody(
      SubjectBody subject, List<String> actions, Instant expiresAt, Boolean canDelegate) {}

  /** 共享主体（契约 {@code Subject}）：{@code kind} 是机器码，{@code id} 对 USER/ORG 是 uuid、对 ROLE 是角色 code。 */
  record SubjectBody(String kind, String id) {}

  /**
   * 把契约里的字符串 id 转成 UUID。
   *
   * <p>★ 契约把 id 声明为 {@code string}，而"不是合法 UUID"的输入必须变成 <strong>400</strong> 而不是 500 ——
   * 前者是"你传错了"（调用方自己能修），后者是"我崩了"（得来找我）。
   */
  private static UUID parseUuid(String raw, String field) {
    if (raw == null || raw.isBlank()) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, field + " 不能为空");
    }
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException e) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, field + " 不是合法的 id：" + raw);
    }
  }
}
