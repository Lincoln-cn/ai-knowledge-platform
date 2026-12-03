-- 2026-12-03 图谱独立成应用模块：把 7 张图表从 kb_* 改名为 gr_*。
--
-- 拍板口径（用户 2026-12-03）：
--   ① 物理改名（不是加视图/同义词）；历史迁移文件一个字符都不改，Flyway 校验和才不会被打破；
--   ② 外键全部去掉 —— 图模块与知识库/分段只靠同名列关联，跨模块的完整性由应用侧保证（这也是拆模块的代价，
--      写在这里是为了以后有人问"为什么没有 FK"时能查到）；
--   ③ 索引/约束跟着改名，避免出现"gr_entity 上挂着 idx_kb_entity_kb"这种半改状态。
--
-- 不改的：kb_knowledge_base / kb_document / kb_segment / kb_qa_pair / kb_knowledge_base_grant —— 它们属于
-- knowledge，图谱只是引用它们的 id。

-- 1) 先去掉所有外键（含指向 kb_knowledge_base / kb_segment 的）
alter table kb_entity drop constraint if exists kb_entity_merged_into_fkey;
alter table kb_entity drop constraint if exists kb_entity_run_id_fkey;
alter table kb_entity_alias drop constraint if exists kb_entity_alias_entity_id_fkey;
alter table kb_entity_dict drop constraint if exists kb_entity_dict_kb_id_fkey;
alter table kb_entity_mention drop constraint if exists kb_entity_mention_entity_id_fkey;
alter table kb_entity_mention drop constraint if exists kb_entity_mention_run_id_fkey;
alter table kb_entity_merge_dismiss drop constraint if exists kb_entity_merge_dismiss_kb_id_fkey;
alter table kb_relation drop constraint if exists kb_relation_from_entity_fkey;
alter table kb_relation drop constraint if exists kb_relation_run_id_fkey;
alter table kb_relation drop constraint if exists kb_relation_to_entity_fkey;

-- 2) 表改名
alter table kb_entity rename to gr_entity;
alter table kb_entity_alias rename to gr_entity_alias;
alter table kb_entity_mention rename to gr_entity_mention;
alter table kb_entity_dict rename to gr_entity_dict;
alter table kb_entity_merge_dismiss rename to gr_entity_merge_dismiss;
alter table kb_relation rename to gr_relation;
alter table kb_extraction_run rename to gr_extraction_run;

-- 3) 索引 / 唯一约束 / 主键改名（与表名对齐）
alter index idx_kb_entity_active rename to idx_gr_entity_active;
alter index idx_kb_entity_anchor rename to idx_gr_entity_anchor;
alter index idx_kb_entity_kb rename to idx_gr_entity_kb;
alter index idx_kb_entity_name rename to idx_gr_entity_name;
alter index idx_kb_entity_reviewed rename to idx_gr_entity_reviewed;
alter index idx_kb_entity_run rename to idx_gr_entity_run;
alter index idx_kb_entity_alias_entity rename to idx_gr_entity_alias_entity;
alter index idx_kb_entity_dict_kb_kind rename to idx_gr_entity_dict_kb_kind;
alter index idx_kb_entity_mention_document rename to idx_gr_entity_mention_document;
alter index idx_kb_entity_mention_entity rename to idx_gr_entity_mention_entity;
alter index idx_kb_entity_mention_kb rename to idx_gr_entity_mention_kb;
alter index idx_kb_entity_mention_run rename to idx_gr_entity_mention_run;
alter index idx_kb_entity_merge_dismiss_kb rename to idx_gr_entity_merge_dismiss_kb;
alter index idx_kb_extraction_run_kb rename to idx_gr_extraction_run_kb;
alter index idx_kb_relation_from rename to idx_gr_relation_from;
alter index idx_kb_relation_run rename to idx_gr_relation_run;
alter index idx_kb_relation_to rename to idx_gr_relation_to;

alter index uq_kb_entity_alias_name rename to uq_gr_entity_alias_name;
alter index uq_kb_entity_code rename to uq_gr_entity_code;
alter index uq_kb_entity_dict_kb_kind_value rename to uq_gr_entity_dict_kb_kind_value;
alter index uq_kb_entity_merge_dismiss rename to uq_gr_entity_merge_dismiss;
alter index uq_kb_extraction_run_active rename to uq_gr_extraction_run_active;
alter index uq_kb_extraction_run_running rename to uq_gr_extraction_run_running;
alter index uq_kb_relation rename to uq_gr_relation;

alter index kb_entity_pkey rename to gr_entity_pkey;
alter index kb_entity_alias_pkey rename to gr_entity_alias_pkey;
alter index kb_entity_mention_pkey rename to gr_entity_mention_pkey;
alter index kb_entity_dict_pkey rename to gr_entity_dict_pkey;
alter index kb_entity_merge_dismiss_pkey rename to gr_entity_merge_dismiss_pkey;
alter index kb_relation_pkey rename to gr_relation_pkey;
alter index kb_extraction_run_pkey rename to gr_extraction_run_pkey;

-- 4) 列注释里"kb_"的旧名字保持原样（说的是历史表），但表注释更新归属
comment on table gr_entity is '图谱实体（2026-12-03 由 kb_entity 改名；模块 graph）';
comment on table gr_entity_alias is '实体别名（2026-12-03 由 kb_entity_alias 改名；模块 graph）';
comment on table gr_entity_mention is '实体落段（2026-12-03 由 kb_entity_mention 改名；模块 graph）';
comment on table gr_entity_dict is '实体字典（2026-12-03 由 kb_entity_dict 改名；模块 graph）';
comment on table gr_entity_merge_dismiss is '实体合并"无关"记录（2026-12-03 由 kb_entity_merge_dismiss 改名；模块 graph）';
comment on table gr_relation is '实体关系（2026-12-03 由 kb_relation 改名；模块 graph）';
comment on table gr_extraction_run is '抽取运行（2026-12-03 由 kb_extraction_run 改名；模块 graph）';
