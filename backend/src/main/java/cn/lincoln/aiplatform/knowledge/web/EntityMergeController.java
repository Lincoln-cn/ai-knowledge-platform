package cn.lincoln.aiplatform.knowledge.web;

import cn.lincoln.aiplatform.knowledge.application.EntityMergeService;
import cn.lincoln.aiplatform.platform.domain.BusinessException;
import cn.lincoln.aiplatform.platform.domain.ErrorCode;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 实体归并端点（{@code §11.36.1} 的 D 项，0.6.8）。
 *
 * <p>★ 这里只做<strong>第二档</strong>：属性重叠的候选<b>只出清单、不自动合并</b>，由人逐条确认。
 *
 * <p>为什么第二档必须是人工：自动合并会直接改权限归属（两个实体分属不同组织时，并入哪一边就决定了谁能看到）， 而「属性重叠」只是<b>可能</b>相同 —— `{department:
 * 财务}` 的两个实体可以是「财务部」和「财务共享中心」。
 *
 * <p>★ 确认的动作是<b>写一条别名</b>，不是删一行：{@link EntityMergeService#recordAliases} 落 {@code
 * kb_entity_alias}，原实体行<b>保留</b>。合并必须可拆 —— 一旦删了原行，「这个别名是不是当初合并错了」 就无从回答。这条与 {@code
 * ConversationShareService} 的「撤销不删行」同一口径。
 *
 * <p>★ 权限点：{@code GET} ⇒ {@code knowledge:view}（看候选不会改数据）；{@code POST} ⇒ {@code knowledge:manage}
 * （写别名是改数据）。写端点<strong>必须</strong>带 {@code @PreAuthorize} —— {@code AuthorizationDeclarationTest}
 * 构建期检查，漏一个就红。
 *
 * <p>★ 为什么是 {@code knowledge:manage} 而不是 {@code knowledge:edit}：库里根本<b>没有</b>{@code knowledge:edit}
 * 这个权限点（实测 {@code iam_permission} 只有 {@code
 * knowledge:view/create/manage/document:upload/segment:edit/hittest/qa:edit}）， 于是 {@code
 * hasAuthority('knowledge:edit')} 恒假、两个写端点对所有人 403 —— 实测 admin 点「确认合并」返回 {@code 403
 * 无权限}。这类<b>权限点拼错</b>是静默失败：注解写了、测试也绿（没测到真权限），只有真点一次才看得出来。
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases/{kbId}/entity-merge")
public class EntityMergeController {

  private final EntityMergeService mergeService;

  public EntityMergeController(EntityMergeService mergeService) {
    this.mergeService = mergeService;
  }

  /**
   * 第二档候选清单。
   *
   * @return 可能重复的实体对，每条带人可读的 {@code reason}
   */
  @GetMapping("/candidates")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<List<EntityMergeService.Candidate>> candidates(@PathVariable UUID kbId) {
    return ApiResponse.ok(mergeService.candidates(kbId));
  }

  /**
   * 确认一条合并：把 {@code mergeName} 记成 {@code keepId} 的别名。
   *
   * <p>★ 不删 {@code mergeId} 那一行 —— 见类注释。
   *
   * @return 实际新增的别名行数（0 表示这条别名已经记过，不是失败）
   */
  @PostMapping
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<MergeResult> merge(@PathVariable UUID kbId, @RequestBody MergeBody body) {
    int added = mergeService.recordManualAliases(kbId, body.keepId(), List.of(body.mergeName()));
    return ApiResponse.ok(new MergeResult(added));
  }

  /**
   * 判一对实体「完全无关」：以后不再出现在候选里。
   *
   * <p>★ 这是<b>判断</b>不是删除 —— 两个实体都还在，检索、图谱、关系都不受影响，只影响这张候选清单。 没有这个动作，人只能一略而过，每次刷新都从同一批噪声里重新找回上次看到哪儿。
   *
   * @return 真正新增的条数（0 = 这一对之前已经判过，不是失败）
   */
  @PostMapping("/dismiss")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<DismissResult> dismiss(
      @PathVariable UUID kbId, @RequestBody DismissBody body) {
    int added = mergeService.dismiss(kbId, body.a(), body.b());
    return ApiResponse.ok(new DismissResult(added));
  }

  /** 判「完全无关」的请求体：两个 id 不分主次。 */
  public record DismissBody(UUID a, UUID b) {}

  /**
   * 已确认的人工合并（最近的在前）—— 「合错可撤销」的读侧。
   *
   * <p>★ 只列 {@code MANUAL}：{@code IMPORT} 是强键归并的确定性结果，撤销它下次导入会写回来。
   *
   * @param limit 最多几条（1–200，默认 50）
   */
  @GetMapping("/aliases")
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<List<EntityMergeService.MergedAlias>> aliases(
      @PathVariable UUID kbId, @RequestParam(defaultValue = "50") int limit) {
    return ApiResponse.ok(mergeService.manualAliases(kbId, limit));
  }

  /**
   * 撤销一条人工合并：删掉那一行别名。
   *
   * <p>★ 与合并对称：两个实体行、它们的 mention 与 relation 一个都不动，只让「这个名字解析成谁」回到合并前。
   *
   * <p>★ 删除必须带 {@code kbId}：别名 id 是全局 uuid，只按 id 删会跨库误删。
   *
   * @return {@code deleted = 1}；不存在或不属于这个库时 404，而不是静默返回 0 —— 「点了没反应」与「删掉了」在界面上长得一样。
   */
  @DeleteMapping("/aliases/{aliasId}")
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<RevokeResult> revoke(@PathVariable UUID kbId, @PathVariable UUID aliasId) {
    int deleted = mergeService.revokeAlias(kbId, aliasId);
    if (deleted == 0) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "这条合并记录不存在或不属于该知识库", "刷新列表后重试，或确认知识库是否选错");
    }
    return ApiResponse.ok(new RevokeResult(deleted));
  }

  /** 撤销一条合并的结果。 */
  public record RevokeResult(int deleted) {}

  /** 判「完全无关」的结果。 */
  public record DismissResult(int added) {}

  /** 确认合并的请求体。 */
  public record MergeBody(UUID keepId, String mergeName) {}

  /** 确认合并的结果（{@code added} 为 0 是正常的幂等结果）。 */
  public record MergeResult(int added) {}
}
