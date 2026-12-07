-- 0.16.0 A3：任务总时长从部署参数放开到应用级。
--
-- null = 跟随部署默认（app.toolkit.agent.total-timeout-seconds:300）。
-- 它与 agent_max_steps / agent_max_tool_rounds 是两种预算：前两者限制“做多少步”，
-- 这一格限制“最多花多久”—— 一个慢工具可以让 3 步跑 10 分钟，只看步数看不出来。
alter table as_assistant
  add column agent_max_total_seconds integer;

comment on column as_assistant.agent_max_total_seconds is
  'AGENT 整个任务的总时长上限（秒）；null = 跟随部署 app.toolkit.agent.total-timeout-seconds';

alter table as_assistant
  add constraint chk_as_agent_total_timeout check (
    agent_max_total_seconds is null
    or agent_max_total_seconds between 30 and 3600
  );
