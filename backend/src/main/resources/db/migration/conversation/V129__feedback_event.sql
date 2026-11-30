-- 反馈流转记录（`#208`）：把「谁在什么时候把这条反馈从什么状态改到什么状态」留下来。
--
-- ★ 为什么必须单独一张表：`cv_feedback_state` 一行只装「现在到哪一步」——`handle` 是
--   `on conflict (message_id) do update`，`reopen` 还会把 `handled_at` 清空。于是
--   「先处理过、后来又重开」在库里的读数是「从未处理过」，这一段历史彻底丢了。
--   反馈处理是需要复盘的动作（谁办错了、为什么重开），只留终态等于没有留痕。
--
-- ★ 为什么 from_status 允许 null：第一次进入流程时，此前没有状态行，语义是「PENDING 之前」。
--   不写成 'PENDING' —— 那会把「从没处理过」与「从待处理改成处理中」混成一件事。
--
-- ★ 为什么不建 actor 外键：用户可以停用/删除，历史记录不能因此消失（与 cv_feedback_state.promoted_to_kb_id 同口径）。
create table cv_feedback_event
(
    id          uuid         not null,
    message_id  uuid         not null references cv_message (id) on delete cascade,
    from_status varchar(16),
    to_status   varchar(16)  not null,
    assignee    varchar(128),
    resolution  varchar(1000) not null default '',
    actor_id    uuid,
    note        varchar(200)  not null default '',
    created_at  timestamptz   not null default now(),
    primary key (id),
    constraint chk_feedback_event_to
        check (to_status in ('PENDING', 'PROCESSING', 'RESOLVED', 'IGNORED')),
    constraint chk_feedback_event_from
        check (from_status is null or from_status in ('PENDING', 'PROCESSING', 'RESOLVED', 'IGNORED'))
);

create index idx_feedback_event_message on cv_feedback_event (message_id, created_at);

comment on table cv_feedback_event is
    '反馈流转记录（#208）：每次办理/重开一行，保留历史；cv_feedback_state 只装当前状态。';
comment on column cv_feedback_event.from_status is
    '变更前状态；null = 第一次进入流程（此前不存在 cv_feedback_state 行）。';
comment on column cv_feedback_event.note is
    '动作来源：办理 / 批量办理 / 重新打开。';
