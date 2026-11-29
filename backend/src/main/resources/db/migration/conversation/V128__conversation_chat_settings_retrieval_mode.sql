-- 通用会话的检索模式。
--
-- ★ 为什么要有这一列：`ChatService.effectiveRetrieval` 里曾把 RetrievalMode.FULLTEXT 写死，
--   注释写的是"平台设置没有检索模式这一格（它只属于应用 / 知识库）"。那句话对**设计**是对的，
--   对**可用性**不对 —— 从知识库发起的对话（没绑应用）于是永远只走全文检索，
--   实测一轮 11 秒里"全文 428ms · 实体扩召回 3054ms · 重排 7416ms"，
--   而**向量那一路压根没跑**、界面上也看不出来（既没有该段读数，也没有失败提示）。
--
-- ★ 默认值取 FULLTEXT 而不是 HYBRID：这一列是为了把"现在实际是什么"变得可见、可改，
--   不是为了顺手改行为。默认 HYBRID 等于所有存量会话的召回集合一起变，
--   而 B1/B3 读数是在 FULLTEXT 下量的 —— 那会让基线失去对照意义。
--
-- ★ 为什么不是可空（null = 继承全局）：全局侧 pf_retrieval_settings 里没有"模式"这一格，
--   继承无处可去。等以后真有了全局模式，再新增一列或改成可空，那时是一次明确的迁移。
alter table cv_chat_settings
  add column if not exists retrieval_mode varchar(16) not null default 'FULLTEXT';

alter table cv_chat_settings
  drop constraint if exists chk_cv_chat_settings_retrieval_mode;

alter table cv_chat_settings
  add constraint chk_cv_chat_settings_retrieval_mode
  check (retrieval_mode in ('VECTOR', 'FULLTEXT', 'HYBRID'));

comment on column cv_chat_settings.retrieval_mode is
  '通用会话的检索模式（VECTOR / FULLTEXT / HYBRID）。★ 只对没绑应用的通用问答生效；绑了应用就用应用自己的策略。默认 FULLTEXT = 迁移前的实际行为，不是推荐值。';
