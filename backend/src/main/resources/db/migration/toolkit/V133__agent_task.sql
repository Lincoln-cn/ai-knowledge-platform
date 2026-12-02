-- 0.11.0 · A2：智能体任务与任务工作区
--
-- 背景：0.10.x 的工具调用是"一次请求内的往返"，没有"任务"这个概念 —— 一次对话轮结束，
--   过程记录散在 tk_tool_invocation 里，回答完就没有可追溯的单元。
--   0.11.0 的 AGENT 要给一个目标、跑多步，需要一个"任务"当状态机与归属单位。
--
-- ★ 为什么一张 tk_task 就够、不建 tk_task_step：
--   每一步的工具调用在 tk_tool_invocation 里已经是一行（含 call_id / 状态 / 耗时 / 结果），
--   再建一张步骤表只会让"这一步到底成没成"有两处真相，迟早对不上。
--   任务表只记"这个任务有几个步骤、现在到哪、最终状态"，步骤细节按时间序从 tool_invocation 读。
--
-- ★ 状态只有五种：RUNNING / PAUSED / SUCCEEDED / FAILED / CANCELLED。
--   没有 PENDING —— 任务是"发起即跑"，不存在排队态；没有 QUEUED（无队列）。
--
-- ★ 工作区在本版的形状：tk_task_artifact 把任务与产物关联起来（跨步骤可见），
--   产物字节仍在 tk_artifact.content。不建目录树、不引文件系统 ——
--   真正的可写工作区（配额、清理、权限）属 0.12.x，这一版只证明"多步之间能复用产物"。
--
-- ★ 迁移号接 V132（全局唯一；locations: classpath:db/migration 是同一目录树）。

create table tk_task
(
  id              uuid        not null,
  conversation_id uuid        not null references cv_conversation (id) on delete cascade,
  assistant_id    uuid,
  goal            text        not null,
  -- 五态：RUNNING / PAUSED / SUCCEEDED / FAILED / CANCELLED
  status          varchar(16) not null,
  -- 已执行的工具步数（含失败步）。界面的「第 3/8 步」读它
  step_count      int         not null default 0,
  -- 模型给出的步骤计划（纯文本，一行一步）。为空 = 这次没有拆出计划（降级为单步）
  plan_text       text,
  result_text     text,
  error_code      varchar(64),
  -- 发起任务的人（JWT sub）。审计与越权判定用
  subject_id      uuid,
  created_at      timestamptz not null default now(),
  updated_at      timestamptz not null default now(),
  finished_at     timestamptz,
  constraint pk_tk_task primary key (id),
  constraint chk_tk_task_status check (status in ('RUNNING', 'PAUSED', 'SUCCEEDED', 'FAILED', 'CANCELLED'))
);

comment on table tk_task is
  '智能体任务。一次 AGENT 对话轮 = 一个任务；步骤细节在 tk_tool_invocation，不另建步骤表';
comment on column tk_task.step_count is '已执行的工具步数（含失败步），用于预算与界面进度';

create index idx_tk_task_conversation on tk_task (conversation_id, created_at desc);
create index idx_tk_task_status on tk_task (status);

-- 产物挂到任务上：同一次任务的多步之间可复用（工作区雏形）
alter table tk_artifact add column if not exists task_id uuid;
alter table tk_artifact drop constraint if exists fk_tk_artifact_task;
alter table tk_artifact
  add constraint fk_tk_artifact_task foreign key (task_id) references tk_task (id) on delete set null;

create table tk_task_artifact
(
  task_id     uuid not null references tk_task (id) on delete cascade,
  artifact_id uuid not null references tk_artifact (id) on delete cascade,
  primary key (task_id, artifact_id)
);

comment on table tk_task_artifact is
  '任务工作区：任务与产物的关联（跨步骤复用）。不建目录树——可写工作区属 0.12.x';
