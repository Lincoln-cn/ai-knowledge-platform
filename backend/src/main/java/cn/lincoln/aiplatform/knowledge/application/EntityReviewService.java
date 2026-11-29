package cn.lincoln.aiplatform.knowledge.application;

import cn.lincoln.aiplatform.knowledge.domain.EntityRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 待复核队列的裁决入口。
 *
 * <p>★ 为什么要有这一层：S4 的锚点闸门（{@code kb_entity.anchor_allowed}）只读不写 —— 那一列默认
 * true，没有人工裁决它就永远不变，闸门等于不存在。这一层是它的**唯一写入口**。
 *
 * <p>★ 三个动作语义：
 *
 * <ul>
 *   <li>{@code APPROVED}：这条能当检索锚点（哪怕它的名字过不了自动判据 —— 人看过就够了）
 *   <li>{@code REJECTED}：不许当锚点。检索时按名字命中了也会跳过它，图扩展不从它出发
 *   <li>{@code RENAMED}：改名，并顺带置为可用（人已经把名字改对了，没有理由还拦着）
 * </ul>
 *
 * <p>改名**不新建实体**：新建一条会把分段提及、关系端点全留在旧的那条上，图谱上就变成 "一个改名后的新点 + 一堆指向旧名字的边"。所以这里就地改，并且要求改后的名字在本库里
 * 不与同类型的另一条重名（库里没有 {@code (kb_id,type,name)} 唯一索引，只能在这里挡）。
 */
@Service
public class EntityReviewService {

  /** 一次裁决。 */
  public enum Verdict {
    APPROVED,
    REJECTED,
    RENAMED
  }

  private final EntityRepository entities;

  public EntityReviewService(EntityRepository entities) {
    this.entities = entities;
  }

  /**
   * 裁决一条实体。
   *
   * @param name 仅 {@link Verdict#RENAMED} 时需要（改后的名字）
   * @throws IllegalArgumentException 改名时名字与库里同类型的另一条重名
   */
  @Transactional
  public void review(UUID kbId, UUID entityId, Verdict verdict, String name) {
    switch (verdict) {
      case APPROVED -> {
        entities.setAnchorAllowed(kbId, entityId, true);
        entities.setReviewState(kbId, entityId, "APPROVED");
      }
      case REJECTED -> {
        entities.setAnchorAllowed(kbId, entityId, false);
        entities.setReviewState(kbId, entityId, "REJECTED");
      }
      case RENAMED -> {
        String next = name == null ? "" : name.strip();
        if (next.isEmpty()) {
          throw new IllegalArgumentException("改名要给一个新名字");
        }
        boolean taken =
            entities.listOf(kbId).stream()
                .filter(e -> !e.id().equals(entityId))
                .anyMatch(e -> e.name().equals(next));
        if (taken) {
          // 重名会让两个不同来源的"同一个名字"在图上变成两个点、边各连各的，
          // 与其让人自己发现，不如当场拒掉并说清楚
          throw new IllegalArgumentException("这个库里已经有叫「" + next + "」的实体，改名会撞车");
        }
        if (!entities.rename(kbId, entityId, next)) {
          throw new IllegalArgumentException("这条实体已经不在了（可能被合并或删除）");
        }
        entities.setAnchorAllowed(kbId, entityId, true);
        entities.setReviewState(kbId, entityId, "RENAMED");
      }
    }
  }
}
