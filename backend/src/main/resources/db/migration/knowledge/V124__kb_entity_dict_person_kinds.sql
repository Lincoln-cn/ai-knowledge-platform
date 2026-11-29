-- 字典的 kind 白名单要放上人名清单与人名头衔。
--
-- ★ 为什么必须新建迁移而不能改老的那条：老迁移已经 apply 过，改一个字（连注释）都会
-- checksum mismatch，服务直接起不来（本项目 2026-10-13 栽过一次，V96 → V116）。
--
-- ★ 为什么现在才补：`PERSON_NAME` 是在 2026-11-29 加进 `JdbcEntityDictionaryAdapter`
-- 的代码分支里的，但库里的 check 约束没跟着放 —— 于是"代码支持了、写进去报
-- check constraint 失败"。这一批做字典的 web 配置，必须在页面上能存人名清单，
-- 这个洞就先补上。`PERSON_TITLE`（张伟**经理** 这类头衔）同理，同批补。
alter table kb_entity_dict drop constraint kb_entity_dict_kind;

alter table kb_entity_dict
  add constraint kb_entity_dict_kind check (
    kind in ('ORG_SUFFIX', 'ORG_NAME', 'PERSON_NAME', 'PERSON_TITLE', 'RELATION_MARK', 'TERM')
  );

comment on constraint kb_entity_dict_kind on kb_entity_dict is
  '字典类型：ORG_SUFFIX/ORG_NAME 合并成机构后缀表，PERSON_NAME 是人名清单（规则层按字面匹配），PERSON_TITLE 是人名头衔（「张伟经理」这类），RELATION_MARK 是标记词→关系类型，TERM 这一版抽取器不用';
