-- 0.12.x · B：任务级用量合计
--
-- 设计风险表第 2 条要求"任务表记 token 合计"：多步任务单次问答的 token 不是一个数，
-- 而是"计划 + 每一步 + 收尾"的合计 —— 只记在消息上会让"这个任务花了多少"没有读数。
--
-- ★ 与 `cv_message` 的用量不冲突：消息是"这次回答"的账，任务是"这件事"的账，两者一个是用户视角、一个是运维视角。
alter table tk_task add column if not exists prompt_tokens integer not null default 0;
alter table tk_task add column if not exists completion_tokens integer not null default 0;

comment on column tk_task.prompt_tokens is '本任务（含续跑）累计的输入 token；没有读数时留 0 而不是 null（合计是单调累加）。';
comment on column tk_task.completion_tokens is '本任务（含续跑）累计的输出 token。';
