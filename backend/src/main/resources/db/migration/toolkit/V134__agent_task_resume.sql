-- 0.11.0 · A6：任务的"暂停后可续跑"（工具调用 · Agent 层）。

-- 为什么单独加两列而不是新表：
--   暂停不是终态，任务仍然只有一行（终态仍写在这一行上，审计也仍只写一条）。
--   续跑要能回答两个问题——"被停了几次"与"上次停在哪一刻"——它们都是行上的属性，不是子实体的属性。
--
-- resume_count：续跑次数。它不进审计（审计只写终态），但运维要能看出
--   "一个任务被反复续跑"是不是因为工具太慢或计划有问题。
-- paused_at：最后一次暂停时间。finish() 写终态时清空它（终态不需要这个读数）。
alter table tk_task
    add column if not exists resume_count integer not null default 0,
    add column if not exists paused_at timestamptz;

comment on column tk_task.resume_count is
    '续跑次数（0.11.0 A6）。暂停→继续一次加一；不写审计，只作运维读数。';
comment on column tk_task.paused_at is
    '最后一次暂停时间（0.11.0 A6）。终态时清空；用它区分"停过又被续跑完"与"一路跑完"。';
