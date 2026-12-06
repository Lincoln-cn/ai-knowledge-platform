-- 0.15.0 A5：AskUserQuestionTool 是社区工具集里唯一“人与人交互”的工具。
-- 它必须出现在 tk_tool 里，应用才能把它勾进工具集；默认启用 ——
-- 不启用它时模型只能“盲猜”，而启用后是否真的会问由模型自己决定。
insert into tk_tool (id, code, name, description, enabled)
values
  (gen_random_uuid(), 'AskUserQuestionTool', '向用户提问',
   '在任务中途向用户确认方向、范围或取舍；问题经 SSE 回问，用户回答后同一轮继续。', true)
on conflict (code) do nothing;
