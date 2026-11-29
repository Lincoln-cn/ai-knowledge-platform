-- 检索分段耗时（2026-11-29）。
--
-- 为什么单独一列而不是塞进 reference_snapshot：
--   ConversationWatermarkAdapter 用 jsonb_array_elements(reference_snapshot) 逐元素取 documentId
--   反查"某文档被哪些会话引用过"。reference_snapshot 里混进不带 documentId 的元素，那条反查就会多出 null 行。
--
-- 为什么是 jsonb 数组而不是宽表：
--   阶段名会变（重排拆出 listwise 就是一次），宽表每变一次要一次迁移；这里存的是那一轮的原样快照。
--
-- 空值语义：null = 这一轮没记到（旧数据、或走了不产生阶段的路径），[] = 记到了且一个阶段都没有。
alter table cv_message add column if not exists retrieval_stages jsonb;

comment on column cv_message.retrieval_stages is
  '检索各阶段耗时快照：[{"name":"重排","ms":7416,"count":1}, ...]。null = 没记到；[] = 记到了但没有阶段';

comment on table cv_message is
  '会话消息（三态状态机 + 停止保留内容）。retrieval_stages 是检索成本账，与 reference_snapshot 分开存';
