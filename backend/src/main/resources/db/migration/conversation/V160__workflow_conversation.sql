-- 0.19.1 C：真实对话里的工作流执行与「这次暂停属于哪个会话」。
-- 为什么单独一张表：WorkflowPause 在 assistant 模块里，只认执行 id 与应用；
-- 会话归属不能塞进它（那会让 assistant 反过来认识 conversation）。
create table if not exists cv_workflow_execution
(
  execution_id    uuid        primary key,
  conversation_id uuid        not null references cv_conversation (id) on delete cascade,
  assistant_id    uuid        not null,
  owner_id        uuid        not null,
  created_at      timestamptz not null default now()
);
create index if not exists idx_cv_workflow_execution_conversation
    on cv_workflow_execution (conversation_id, created_at desc);
comment on table cv_workflow_execution is '真实对话里跑过的编排执行；只记归属与暂停执行 id，图与暂停状态仍在 as_workflow_pause';
