-- 实体归并：把某一对实体标成「完全无关」，以后不再出现在候选里。
--
-- ★ 为什么按「一对」记，而不是给实体打一个标记：候选是成对判断的 ——
--   「财政部」与「上级财政部」无关，不代表「财政部」跟别的谁无关。
--   给实体打标记会把整行从所有配对里摘掉，那是否定得太多。
--
-- ★ 为什么 left_id < right_id 而不是 keep/merge：这一对没有主次。
--   「合并」有方向（保留哪一边），「无界」没有。规范化成有序对，
--   一次记录同时覆盖 (a,b) 与 (b,a)，不会出现"判了这次还冒出来那一次"。

create table if not exists kb_entity_merge_dismiss (
  id uuid primary key,
  kb_id uuid not null references kb_knowledge_base (id) on delete cascade,
  left_id uuid not null,
  right_id uuid not null,
  created_at timestamptz not null default now(),
  constraint chk_kb_entity_merge_dismiss_order check (left_id < right_id),
  constraint uq_kb_entity_merge_dismiss unique (kb_id, left_id, right_id)
);

create index if not exists idx_kb_entity_merge_dismiss_kb
  on kb_entity_merge_dismiss (kb_id);

comment on table kb_entity_merge_dismiss is
  '被判为「完全无关」的实体对；候选生成时排除。left_id < right_id 保证方向无关。';

comment on column kb_entity_merge_dismiss.left_id is
  '两个 id 里较小的那个（UUID 自然序），不是"要保留的那一边" —— 这一对没有主次。';

comment on column kb_entity_merge_dismiss.right_id is
  '两个 id 里较大的那个。';

comment on column kb_entity_merge_dismiss.created_at is
  '判定的时间。没有记"谁判的"—— 这一版的 actor 只能从请求头推断，留到有审计表时再补。';
