-- 提示词工具绑定（0.13.2 · A1）
--
-- 0.13.0 的交接与计划文档把 as_prompt_tool 写成"已存在"，实际全库从未建过这张表；
-- 0.13.2 补上真语义：提示词可以像应用一样按包选工具，选用该提示词的应用在运行期
-- 得到二者并集（应用直接绑定 ∪ 所选角色提示词绑定）。
--
-- 口径：
--   * 落库仍按单个工具名展开（as_prompt_tool 一行一个），包不参与权限判定；
--   * as_prompt_bundle 只用于回显"选过哪些包"与"该包被几个提示词引用"；
--   * 删包不删已展开的 as_prompt_tool 行 —— 与"删包不影响已引用应用"同一条口径；
--   * 只有 ROLE 提示词能挂工具（QUESTION 是提问模板，运行期不消费）。

create table as_prompt_tool
(
  prompt_config_id uuid        not null references as_prompt_config (id) on delete cascade,
  tool_code        varchar(64) not null,
  enabled          boolean     not null default true,
  created_at       timestamptz not null default now(),
  primary key (prompt_config_id, tool_code)
);

comment on table as_prompt_tool is
  '提示词绑定的工具（0.13.2）：按单个工具名落库，运行时与应用绑定取并集；包不参与权限判定';

create table as_prompt_bundle
(
  prompt_config_id uuid        not null references as_prompt_config (id) on delete cascade,
  bundle_id        uuid        not null references tk_tool_bundle (id) on delete cascade,
  created_at       timestamptz not null default now(),
  primary key (prompt_config_id, bundle_id)
);

comment on table as_prompt_bundle is
  '提示词绑定过哪些包：只用于回显与"该包被 N 个提示词引用"，不是权限来源';
