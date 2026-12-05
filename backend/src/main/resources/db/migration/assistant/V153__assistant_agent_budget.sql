-- 0.14.0 A3：任务预算从部署参数放开到应用级。
--
-- 三个值都可以为空：null = 跟随部署默认（app.toolkit.agent.max-steps / ToolLoop 默认轮数与单轮调用数）。
-- 只有 AGENT 应用允许写非空；SIMPLE / WORKFLOW 在服务层会被清空 —— 「简单应用没有任务循环」是类型语义，
-- 不该靠界面上不显示来保证。
alter table as_assistant
  add column agent_max_steps smallint,
  add column agent_max_tool_rounds smallint,
  add column agent_max_calls_per_round smallint;

comment on column as_assistant.agent_max_steps is 'AGENT 单轮最多规划几步；null = 跟随部署 app.toolkit.agent.max-steps';
comment on column as_assistant.agent_max_tool_rounds is 'AGENT 最多几轮工具往返；null = 跟随 ToolLoop.DEFAULT_MAX_ROUNDS';
comment on column as_assistant.agent_max_calls_per_round is 'AGENT 一轮最多执行几个工具；null = 跟随 ToolLoop.DEFAULT_MAX_CALLS_PER_ROUND';

alter table as_assistant
  add constraint chk_as_agent_budget check (
    (agent_max_steps is null or agent_max_steps between 1 and 32)
    and (agent_max_tool_rounds is null or agent_max_tool_rounds between 1 and 16)
    and (agent_max_calls_per_round is null or agent_max_calls_per_round between 1 and 32)
  );
