-- 抽取运行记录（S1：给"重建图谱"与"版本对比"打地基）
--
-- 为什么要这张表：
--   此前实体/关系是"抽到什么就是什么"，没有"这是哪一版抽出来的"这个问题可回答。
--   于是配置改了、规则改了、模型换了，都只能靠删库重来，而且改完说不清好没好。
--   有了 run，才能回答三件事：这批数据是哪一版抽的、这次重建比上次多了什么、出问题回退到哪。
--
-- 版本空间怎么隔离（★ 取舍写在这里，读的人不必再问）：
--   本版**不保留历史版本的实体数据**，每次重建是"算完再原子替换"：抽取结果先在内存里
--   算完，然后一个事务里清掉旧的、写进新的，并把 run 切成 ACTIVE。
--   理由：21 篇 457 段重抽约 2 分钟，回滚频率极低；而"每个查询都带 run_id 过滤"要动
--   十几个仓储方法外加全部测试替身，风险与收益不成比例。
--   所以 kb_entity.run_id / kb_relation.run_id 是**标注**（这批数据属于哪次运行），
--   不是分区键 —— 查询不必带它，但排查与对比要用它。
--   将来真要历史版本，加一步"按 run_id 归档"即可，不必推翻现在的结构。

create table if not exists kb_extraction_run (
  id uuid primary key,
  kb_id uuid not null,
  -- RUNNING 抽取中 · ACTIVE 当前生效 · RETIRED 被更新的 run 取代 · FAILED 失败（保留上一版）
  status varchar(16) not null check (status in ('RUNNING', 'ACTIVE', 'RETIRED', 'FAILED')),
  -- UPLOAD 上传触发 · REBUILD 界面重建 · LEGACY 本迁移给存量数据补的 · MANUAL 脚本
  trigger varchar(32) not null,
  extractor_version varchar(32),
  -- 那次用的 kb_entity_dict 全量快照：字典可改，"当时配了什么"必须留在运行记录里，
  -- 否则半年后没人说得清这批实体是按哪套词表抽的。
  dictionary_snapshot jsonb,
  document_count int not null default 0,
  segment_count int not null default 0,
  entity_count int not null default 0,
  relation_count int not null default 0,
  issue_count int not null default 0,
  started_at timestamptz not null default now(),
  finished_at timestamptz,
  error text
);

comment on table kb_extraction_run is
  '一次实体/关系抽取运行。status=ACTIVE 的是当前生效版本；同时只允许一个 ACTIVE、一个 RUNNING。';

-- 同一库只允许一个 ACTIVE、一个 RUNNING —— 用部分唯一索引把并发挡在数据库层，
-- 而不是靠应用层"先查再写"（那是典型的两处各写一份）。
create unique index if not exists uq_kb_extraction_run_active
  on kb_extraction_run (kb_id) where status = 'ACTIVE';
create unique index if not exists uq_kb_extraction_run_running
  on kb_extraction_run (kb_id) where status = 'RUNNING';

create index if not exists idx_kb_extraction_run_kb
  on kb_extraction_run (kb_id, started_at desc);

-- 三张产出表加 run_id（可空：历史数据由下面的 LEGACY run 补上，未来写入一律带值）
alter table kb_entity add column if not exists run_id uuid references kb_extraction_run (id);
alter table kb_relation add column if not exists run_id uuid references kb_extraction_run (id);
alter table kb_entity_mention add column if not exists run_id uuid references kb_extraction_run (id);

comment on column kb_entity.run_id is '这次实体是哪次抽取运行产出的（标注，不是分区键；见 V122 文件头）';
comment on column kb_relation.run_id is '这次关系是哪次抽取运行产出的（同上）';
comment on column kb_entity_mention.run_id is '这条提及是哪次抽取运行产出的（同上）';

create index if not exists idx_kb_entity_run on kb_entity (kb_id, run_id) where deleted_at is null;
create index if not exists idx_kb_relation_run on kb_relation (kb_id, run_id);
create index if not exists idx_kb_entity_mention_run on kb_entity_mention (kb_id, run_id);

-- 存量数据：每个已经有实体的库补一条 LEGACY run，并把它的实体/关系/提及挂上去。
-- 不这么做的话 run_id 全是 null，"这批数据是哪版抽的"对历史数据永远是空白。
do $$
declare
  target record;
  created uuid;
begin
  for target in select distinct kb_id from kb_entity loop
    if exists (select 1 from kb_extraction_run where kb_id = target.kb_id) then
      continue;
    end if;
    insert into kb_extraction_run (id, kb_id, status, trigger, extractor_version, started_at, finished_at)
    values (gen_random_uuid(), target.kb_id, 'ACTIVE', 'LEGACY', 'pre-0.9.10', now(), now())
    returning id into created;

    update kb_entity set run_id = created where kb_id = target.kb_id and run_id is null;
    update kb_relation set run_id = created where kb_id = target.kb_id and run_id is null;
    update kb_entity_mention set run_id = created where kb_id = target.kb_id and run_id is null;

    update kb_extraction_run
       set entity_count = (select count(*) from kb_entity where kb_id = target.kb_id and run_id = created),
           relation_count = (select count(*) from kb_relation where kb_id = target.kb_id and run_id = created),
           segment_count = (select count(*) from kb_entity_mention where kb_id = target.kb_id and run_id = created)
     where id = created;
  end loop;
end $$;
