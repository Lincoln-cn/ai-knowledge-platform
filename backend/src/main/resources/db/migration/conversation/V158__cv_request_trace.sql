-- C6：一次问答请求的链路账（0.17.0）
--
-- 为什么单独两张表而不是往 cv_message 上再挂一列 JSON：
--   ① 一次请求的段数是可变的（检索可能多跳、工具可能多次、模型可能多轮）；
--   ② 管理页要按 traceId / 会话 / 时间查“单段”，列存 JSON 只能整条取出再在内存里筛；
--   ③ 段是追加写，消息是终态写 —— 两种写入节奏不同，混在一张表会让消息行被频繁更新。
--
-- 保留期：默认 30 天由 JdbcTraceStore 定时清理；trace 不是审计凭证（审计在 as_audit_log），
--   它回答“这次为什么慢/为什么没引用”，过期就该消失，避免把用户问句无限期留在库里。

create table if not exists cv_trace
(
  trace_id        varchar(80) primary key,
  conversation_id uuid,
  app_id          uuid,
  message_id      uuid,
  question        text,
  status          varchar(16) not null default 'RUNNING',
  total_ms        bigint,
  prompt_tokens   integer,
  completion_tokens integer,
  started_at      timestamptz not null default now(),
  finished_at     timestamptz
);

comment on table cv_trace is
  '一次问答请求的链路头（C6）：traceId 与 SSE meta.traceId 同源；status = RUNNING/DONE/STOPPED/FAILED';
comment on column cv_trace.question is
  '本轮用户问句（最多 2000 字）；权限是 audit:view —— 它不是给普通用户看的侧门';

create index if not exists idx_cv_trace_started
  on cv_trace (started_at desc);

create index if not exists idx_cv_trace_conversation
  on cv_trace (conversation_id, started_at desc);

create table if not exists cv_trace_span
(
  id          bigserial primary key,
  trace_id    varchar(80) not null references cv_trace (trace_id) on delete cascade,
  seq         integer not null,
  kind        varchar(24) not null,
  name        varchar(120) not null,
  status      varchar(16) not null,
  duration_ms bigint not null,
  detail      jsonb,
  started_at  timestamptz not null default now()
);

comment on table cv_trace_span is
  '链路的一段：RETRIEVAL（检索阶段/总）/ LLM（每轮模型调用）/ TOOL（每次工具执行）；按 seq 排序';
comment on column cv_trace_span.detail is
  '该段的附加读数（命中数、usage、callId 等）；不放正文，避免把链路页变成看别人内容的入口';

create index if not exists idx_cv_trace_span_trace
  on cv_trace_span (trace_id, seq);
