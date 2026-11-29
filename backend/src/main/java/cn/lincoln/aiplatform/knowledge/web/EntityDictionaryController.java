package cn.lincoln.aiplatform.knowledge.web;

import cn.lincoln.aiplatform.knowledge.application.EntityDictionaryService;
import cn.lincoln.aiplatform.platform.web.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 抽取字典的配置端点。
 *
 * <p>★ 为什么读要 {@code knowledge:view}、写要 {@code knowledge:manage}：字典决定"什么算机构"，改错了会让整库 的实体全变样 ——
 * 只读权限的人应该能看见（否则他不知道为什么"人事处"没被抽出来），但不该能改。
 *
 * <p>★ 保存成功后界面必须提示"图谱未重建"：这里不做自动重建。重建是分钟级动作，混进一个 PUT 里会让一次保存 变成一次可能失败的长请求。
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases/{kbId}/entity-dictionary")
public class EntityDictionaryController {

  public record SaveBody(
      List<String> orgSuffixes,
      List<String> orgNames,
      List<String> personTitles,
      List<String> personNames,
      Map<String, String> relationMarks) {}

  private final EntityDictionaryService service;

  public EntityDictionaryController(EntityDictionaryService service) {
    this.service = service;
  }

  @GetMapping
  @PreAuthorize("hasAuthority('knowledge:view')")
  public ApiResponse<EntityDictionaryService.View> view(@PathVariable UUID kbId) {
    return ApiResponse.ok(service.view(kbId));
  }

  @PutMapping
  @PreAuthorize("hasAuthority('knowledge:manage')")
  public ApiResponse<EntityDictionaryService.View> save(
      @PathVariable UUID kbId, @RequestBody SaveBody body) {
    return ApiResponse.ok(
        service.save(
            kbId,
            new EntityDictionaryService.Command(
                body.orgSuffixes(),
                body.orgNames(),
                body.personTitles(),
                body.personNames(),
                body.relationMarks())));
  }
}
