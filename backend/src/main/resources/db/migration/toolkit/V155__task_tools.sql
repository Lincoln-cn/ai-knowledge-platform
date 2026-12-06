-- 0.15.0 A5：Task 工具（子代理任务）登记。
-- 默认停用：需要 app.toolkit.community.task-enabled=true 才会装配；开了之后模型才能把一段分析交给子代理。
insert into tk_tool (id, code, name, description, enabled)
values
  (gen_random_uuid(), 'Task', '派子任务', '把一个独立的小任务交给子代理执行；子代理只做阅读与归纳，不调用工具。', false),
  (gen_random_uuid(), 'TaskOutput', '看子任务', '读取一个后台子任务的输出。', false)
on conflict (code) do nothing;
