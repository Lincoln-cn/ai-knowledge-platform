-- 0.12.x · B：任务的"预算读数"（工具调用条数）
--
-- 为什么与 `step_count` 分开记：
--   `step_count` 是 AgentLoop 的"步"（一步 = 计划里的一项），而一步可能调多次工具
--   （ToolLoop 一轮最多 4 次往返）。预算上限按"工具调用"卡（maxToolCalls），
--   所以读数必须落在调用这一层，否则"预算有没有打满"看不出来。
--
-- 存量行：默认 0。它不表示"当年没有调用"，而是"这一列出现之前没记"——
--   该口径写在列注释里，免得后来的人把 0 读成"一个工具都没跑"。
alter table tk_task
    add column if not exists tool_calls integer not null default 0;

comment on column tk_task.tool_calls is
    '这一任务累计的工具调用条数（含失败）；step_count 是计划步数，两者不是一回事。0 在存量行上表示"这一列出现之前没记"，不是"没调过工具"。';
