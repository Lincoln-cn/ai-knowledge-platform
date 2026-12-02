-- 0.11.0 · A1：应用类型新增 AGENT（智能体）
--
-- 背景：0.10.x 让 SIMPLE 应用能调工具；0.11.0 要一个"给目标、多步推进、有任务工作区"的类型。
--   AGENT 与 SIMPLE 共用配置体（提示词 + 知识库 + 检索参数 + 工具绑定），差别在执行形状，
--   所以不在字段上分叉，只放宽 type 的取值。
--
-- ★ 为什么现在改库：`chk_as_type` 与 `chk_as_model_by_type` 都是写死的枚举，
--   领域层加了 AGENT 而库层不改，新建 AGENT 应用会在 INSERT 时被约束拒绝（且报错是
--   "违反 check 约束"，与业务语义无关，排查成本高）。
--
-- ★ 只放宽、不收紧：存量行（SIMPLE / WORKFLOW）的判定结果不变 ——
--   SIMPLE 仍允许模型为空（V68 的"待重新绑定"）、WORKFLOW 仍必须为空。
--   AGENT 必须有模型：没有模型的智能体无法规划，等于空应用。
--
-- ★ 可重复执行：先 drop if exists 再 add，第二遍先删上一遍的再重建。

alter table as_assistant drop constraint if exists chk_as_type;
alter table as_assistant
  add constraint chk_as_type check (type in ('SIMPLE', 'WORKFLOW', 'AGENT'));

alter table as_assistant drop constraint if exists chk_as_model_by_type;
alter table as_assistant
  add constraint chk_as_model_by_type check (
    (type = 'SIMPLE')
      or (type = 'AGENT' and model_id is not null)
      or (type = 'WORKFLOW' and model_id is null)
    );

comment on column as_assistant.type is
  '应用类型：SIMPLE（单轮问答 + 工具）/ AGENT（目标驱动的多步任务）/ WORKFLOW（画布编排）。创建时选定，之后不可更改';
comment on column as_assistant.model_id is
  '对话模型。★ WORKFLOW 必须为空（模型在各节点里）；SIMPLE / AGENT 必须有模型（SIMPLE 为空 = 待重新绑定，#301 存量；AGENT 不允许为空）';
