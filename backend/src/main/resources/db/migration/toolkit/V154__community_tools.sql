-- 0.15.0 · A5：社区工具集（Spring AI Agent Utils）登记为可放出工具。
-- 执行器是否真的装配由 app.toolkit.community.enabled / shell-enabled 决定；这里只登记“允许被放出”的名单。
-- 工具名与社区 @Tool 方法上的名字逐字一致（大小写敏感）。
insert into tk_tool (id, code, name, description, enabled)
values
  (gen_random_uuid(), 'TodoWrite', '待办清单', '维护这一步的任务清单：做什么、做到哪、还剩什么。', true),
  (gen_random_uuid(), 'Read', '读文件', '读取会话工作区里的文件，支持按行分页。', true),
  (gen_random_uuid(), 'Write', '写文件', '把内容写进会话工作区的文件；写前应先用 Read 看过。', true),
  (gen_random_uuid(), 'Edit', '改文件', '对工作区文件做精确替换，适合小改动。', true),
  (gen_random_uuid(), 'Grep', '搜内容', '按正则搜索工作区里的文件内容，返回匹配行。', true),
  (gen_random_uuid(), 'Glob', '找文件', '按通配符查找工作区里的文件路径。', true),
  (gen_random_uuid(), 'Bash', '执行命令', '在会话工作区里执行命令；需要显式开启 shell-enabled。', false),
  (gen_random_uuid(), 'BashOutput', '命令输出', '读取后台命令的增量输出。', false),
  (gen_random_uuid(), 'KillShell', '终止命令', '终止一条后台命令。', false),
  (gen_random_uuid(), 'WebFetch', '抓取网页', '抓取一个网页并转成正文；需要显式开启 web-fetch-enabled。', false),
  (gen_random_uuid(), 'WebSearch', '联网搜索', '用 Brave 搜索网页；需要配置 brave-api-key。', false),
  (gen_random_uuid(), 'MemoryView', '看记忆', '读取本会话记忆目录里的文件。', false),
  (gen_random_uuid(), 'MemoryCreate', '写记忆', '在本会话记忆目录里新建一份记忆。', false),
  (gen_random_uuid(), 'MemoryStrReplace', '改记忆', '对一份记忆做精确替换。', false),
  (gen_random_uuid(), 'MemoryInsert', '插记忆', '在记忆文件的指定行插入内容。', false),
  (gen_random_uuid(), 'MemoryDelete', '删记忆', '删除一份记忆。', false),
  (gen_random_uuid(), 'MemoryRename', '重命名记忆', '重命名一份记忆。', false)
on conflict (code) do nothing;
