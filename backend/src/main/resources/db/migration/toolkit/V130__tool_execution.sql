-- 工具执行（0.10.x · S5）：一次工具调用 + 它产出的文件。
--
-- ★ 为什么"调用"要单独一张表，而不是只写审计日志：
--   一次调用有「发起 → 执行中 → 终态」三段，而 pf_audit_log 是只追加、带 trigger 的不可改记录，
--   状态机放不进去。S5 的判据是「停止后产物仍可下载」—— 那就必须有一个地方记着"这次调用产生了哪些文件"，
--   而审计只回答"谁在什么时候调了什么工具、结果如何"。
--
-- ★ 终态五态与 InvocationResult.Status 一一对应（+ 一个 RUNNING 表示还没结束）：
--   把"超时/取消/起不来"压进 FAILED，前端就只能说"失败了"，用户分不清该不该重试。
create table tk_tool_invocation
(
  id              uuid         not null primary key,
  -- 上游给的 call_id（模型的一轮里唯一；不设全局唯一 —— 不同轮可以重号）
  call_id         varchar(128) not null,
  conversation_id uuid,
  tool_name       varchar(64)  not null,
  -- 参数原文（JSON 字符串）。★ 落库是为了"事后能重放一次调用"，不是给模型看的
  args            text         not null default '',
  status          varchar(16)  not null,
  -- 交给模型的那段结果（可能被截断，原文在工具自己的输出里）
  result_text     text         not null default '',
  error_code      varchar(64),
  duration_ms     integer,
  subject_id      uuid,
  started_at      timestamptz  not null default now(),
  finished_at     timestamptz,
  constraint chk_tk_tool_invocation_status check (status in
          ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED', 'LAUNCH_FAILED'))
);

comment on table tk_tool_invocation is '一次工具调用（状态机）。★ 审计只写终态，过程态留在这张表里';
comment on column tk_tool_invocation.status is
  'RUNNING 只在执行中；其余五态与 InvocationResult.Status 一一对应';
comment on column tk_tool_invocation.result_text is
  '交给模型的结果文本（可能截断）；原始 stdout/stderr 不进这里';

create index idx_tk_tool_invocation_conversation
    on tk_tool_invocation (conversation_id, started_at desc);
create index idx_tk_tool_invocation_subject
    on tk_tool_invocation (subject_id, started_at desc);

-- 产物：工具在容器挂载目录里写出的文件。
--
-- ★ 半步 1 直接落库（bytea），因为这一批只做"能取回来"；对象存储/生命周期在 0.12.x。
--   content 可空 —— 未来外部存储只留指针时这列保留。
create table tk_artifact
(
  id              uuid        not null primary key,
  invocation_id   uuid        not null references tk_tool_invocation (id) on delete cascade,
  conversation_id uuid,
  name            varchar(128) not null,
  media_type      varchar(128) not null default 'text/plain',
  size_bytes      bigint      not null default 0,
  content         bytea,
  created_at      timestamptz not null default now()
);

comment on table tk_artifact is '工具产物（S5 起；生命周期与对象存储见 0.12.x 计划）';

create index idx_tk_artifact_invocation on tk_artifact (invocation_id);
create index idx_tk_artifact_conversation on tk_artifact (conversation_id, created_at desc);
