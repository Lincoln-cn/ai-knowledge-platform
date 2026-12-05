-- 工具包（0.13.x · 1.1 工具包管理）
--
-- 为什么要有"包"：工具是 tk_tool 一行一个，应用与提示词各自绑定到单个工具名；
-- 应用多、工具多时"一个个勾选"既慢又容易漏配。包只是**编辑期的便利**：
-- 绑定仍按展开后的工具名落 as_assistant_tool（运行时权限判定仍按单个工具），
-- 包被删掉也不影响已引用它的应用 —— 已展开的名字留在绑定表里。
--
-- as_assistant_bundle 只回答"这个应用绑定过哪些包"，用来在界面上提示
-- "该包已被 N 个应用引用"；它不是权限来源（权限仍是 tk_tool ∩ as_assistant_tool）。

create table tk_tool_bundle
(
  id          uuid         not null,
  code        varchar(64)  not null,
  name        varchar(128) not null,
  description varchar(500) not null default '',
  created_at  timestamptz  not null default now(),
  primary key (id),
  constraint uq_tk_tool_bundle_code unique (code)
);

comment on table tk_tool_bundle is '工具包（0.13.x）：包只是编辑期便利，权限仍按展开后的单个工具名判定';

create table tk_tool_bundle_item
(
  bundle_id uuid        not null references tk_tool_bundle (id) on delete cascade,
  tool_code varchar(64) not null,
  created_at timestamptz not null default now(),
  primary key (bundle_id, tool_code)
);

comment on table tk_tool_bundle_item is '包内工具；tool_code 与 tk_tool.code 对齐，删包级联删包内项';

create table as_assistant_bundle
(
  assistant_id uuid        not null references as_assistant (id) on delete cascade,
  bundle_id    uuid        not null references tk_tool_bundle (id) on delete cascade,
  created_at   timestamptz not null default now(),
  primary key (assistant_id, bundle_id)
);

comment on table as_assistant_bundle is '应用绑定过哪些包：只用于"该包被 N 个应用引用"的提示，不是权限来源';

insert into tk_tool (id, code, name, description, enabled)
values (gen_random_uuid(), 'graph_neighbors', '图谱邻居查询', '查实体的邻居与路径（只读）', true)
on conflict (code) do nothing;

insert into tk_tool_bundle (id, code, name, description)
values (gen_random_uuid(), 'basic-ops', '基础运维', '回显、慢工具、Python 执行三件内置开发工具'),
       (gen_random_uuid(), 'graph', '图谱查询', '查实体的邻居与路径（只读）');

insert into tk_tool_bundle_item (bundle_id, tool_code)
select b.id, t.code
from tk_tool_bundle b
         join tk_tool t on t.code in ('echo', 'slow', 'python')
where b.code = 'basic-ops';

insert into tk_tool_bundle_item (bundle_id, tool_code)
select b.id, t.code
from tk_tool_bundle b
         join tk_tool t on t.code = 'graph_neighbors'
where b.code = 'graph';
