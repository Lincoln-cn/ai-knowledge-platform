-- 实体能不能当「检索锚点」—— 这一格把「质量判断」和「检索行为」连起来
--
-- 为什么不是按 confidence 卡阈值：实测库里 95% 的实体是规则抽出（0.6），
-- 其中大量是真机构（财政部、劳动行政部、国务院财政部…），而模型只认出 34 个。
-- 按 0.9 卡 ⇒ 实体扩召回几乎全废。所以闸门不按"分数高低"，按"有没有被判定为坏"。
--
-- 谁来置 false：违规清单（EntityQualityScanner 的 E1–E4）与待复核队列里人工点「拒绝」。
-- 两者是同一件事的两种来源 —— 机器扫出来的与人看过之后的，最终都落在这一个布尔上。
alter table kb_entity add column anchor_allowed boolean not null default true;

comment on column kb_entity.anchor_allowed is
  '能否作为检索锚点。默认 true；违规清单命中的实体与人工拒绝的实体置 false，'
  '实体扩召回（EntityRecallPort）只认 true 的 —— 一个名字抽错的实体当锚点，'
  '捞回来的是"提到这串错字"的分段，看起来有引用、其实答非所问。';

create index idx_kb_entity_anchor on kb_entity (kb_id) where anchor_allowed = false;
