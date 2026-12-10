-- 0.19.0 C3：函数库（用户脚本作为工具）。
-- ★ 沙箱边界（写进表结构而不是只写文档）：
--   - 只允许 Python 3.12；timeout_ms 上限 30s，避免一个函数占住工具线程；
--   - 代码只接收 stdin 的 JSON、只输出 stdout；没有工作区挂载列、没有文件/网络参数；
--   - 启停与脚本内容都归 system:manage，变更走审计。
create table tk_function
(
  id           uuid primary key     default gen_random_uuid(),
  name         varchar(48)  not null unique,
  display_name varchar(120) not null,
  description  text         not null,
  parameters   jsonb        not null default '{"type":"object","properties":{}}'::jsonb,
  code         text         not null,
  timeout_ms   integer      not null default 10000
    check (timeout_ms between 1000 and 30000),
  enabled      boolean      not null default true,
  created_at   timestamptz  not null default now(),
  updated_at   timestamptz  not null default now()
);

comment on table tk_function is
  '0.19.0 C3 函数库：每个函数以 fn_<name> 暴露为 ToolExecutor；代码在无网络、只读根文件系统、无工作区挂载的容器里执行';
comment on column tk_function.name is
  '稳定标识；模型看到的名字是 fn_<name>，改显示名不影响绑定';
comment on column tk_function.parameters is
  '给模型看的 JSON Schema（必须是 object）；函数自身负责按它校验入参';
comment on column tk_function.code is
  'Python 3.12 源码；从 stdin 读 JSON 入参，向 stdout 写结果；不得依赖文件或网络';
