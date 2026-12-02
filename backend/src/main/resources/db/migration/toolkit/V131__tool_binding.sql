-- tk_tool：工具登记表（0.10.x · 工具绑定）
--
-- 为什么要它：执行器是代码里的实现，而"哪些工具允许被模型看见"必须是数据。
-- 没有这张表时，`DevToolRegistry` 把三个执行器全放出去，管理端既看不到也关不掉。
-- 表只管"登记与开关"，执行逻辑仍在 `ToolExecutor` 实现里（code 与执行器 name 对齐）。
--
-- 为什么种子与执行器同名：`echo` / `slow` / `python` 是 0.10.x 的内置开发工具，
-- 先落三条让管理端有可绑的东西；以后接真工具时新增行，不改执行器名。

create table tk_tool
(
  id           uuid         not null,
  code         varchar(64)  not null,
  name         varchar(128) not null,
  description  varchar(500) not null default '',
  enabled      boolean      not null default true,
  created_at   timestamptz  not null default now(),
  primary key (id),
  constraint uq_tk_tool_code unique (code)
);

comment on table tk_tool is '工具登记（0.10.x）：code 与 ToolExecutor.name() 对齐；enabled=false 时注册表不再放出';
comment on column tk_tool.code is '稳定标识，应用绑定与审计都用它（不是显示名）';

insert into tk_tool (id, code, name, description, enabled)
values (gen_random_uuid(), 'echo', '回显', '把输入原样返回，用来验证工具链路是否打通', true),
       (gen_random_uuid(), 'slow', '慢工具', '故意睡一会儿再返回，用来验证超时与停止', true),
       (gen_random_uuid(), 'python', 'Python 执行', '在一次性容器里执行一段 Python 脚本并回传输出与产物', true);

-- as_assistant_tool：应用绑定的工具（0.10.x · SIMPLE 应用）
--
-- 语义（写进代码注释与界面提示）：**有行 = 这个应用只允许这几件工具；没有行 = 不挂工具**。
-- 与"通用问答"的区别：通用问答走平台级开发工具开关（dev-tools），应用走自己的绑定。
-- 外键级联：应用删了绑定跟着删，不留下指向已删应用的授权行。

create table as_assistant_tool
(
  assistant_id uuid        not null references as_assistant (id) on delete cascade,
  tool_code    varchar(64) not null,
  enabled      boolean     not null default true,
  created_at   timestamptz not null default now(),
  primary key (assistant_id, tool_code)
);

comment on table as_assistant_tool is '应用绑定的工具（0.10.x）：有行=只允许这些；无行=不挂工具';
