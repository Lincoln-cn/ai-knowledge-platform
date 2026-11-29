-- 人工裁决的结果。
--
-- 为什么要有这一列：在此之前，「通过」只是把 anchor_allowed 置回 true ——
-- 而它本来就是 true，于是页面刷新后那条违规原样还在，人以为没生效，会反复点。
-- 有了它，「疑似抽错」清单才是一个**会做完的清单**：裁决过的就消失。
--
-- 三个取值与 anchor_allowed 的关系：
--   APPROVED / RENAMED ⇒ anchor_allowed = true，且不再出现在清单里
--   REJECTED           ⇒ anchor_allowed = false，同样不再出现在清单里
-- 若之后重建图谱，新抽出来的实体没有 review_state（未裁决），会重新进清单 —— 这是对的：
-- 重建之后名字可能又变了，旧裁决不该自动套到新结果上。

alter table kb_entity add column review_state varchar(16);

alter table kb_entity
  add constraint kb_entity_review_state_check
  check (review_state is null or review_state in ('APPROVED', 'REJECTED', 'RENAMED'));

comment on column kb_entity.review_state is
  '人工裁决：空 = 未裁决（会出现在「疑似抽错」清单里）；非空 = 已裁决（清单不再列它）';

create index idx_kb_entity_reviewed on kb_entity (kb_id) where review_state is not null;
