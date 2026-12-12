-- 应用调用计数：市场卡片「N 次调用」与 POPULAR 排序都读 as_assistant.call_count，
-- 但此前没有任何写入方（所有应用恒为 0）。
--
-- ★ 为什么放在 cv_message 的插入触发上，而不是在各个 ChatService 里手动加一：
--   普通对话、工作流对话、以后新增的会话入口都会落一条 role=USER 的消息；放在这里，
--   新增入口不需要记得"顺手加计数"，也不会出现某个入口漏记。调试轮不落 cv_message，
--   所以不会被算进去。
--
-- ★ 只数 USER：ASSISTANT 消息在失败/重试时可能重复落库，按 USER 数才是"用户发起的轮次"。
create or replace function bump_assistant_call_count()
returns trigger
language plpgsql
as $$
declare
  target_app uuid;
begin
  if new.role <> 'USER' then
    return new;
  end if;
  select assistant_id into target_app from cv_conversation where id = new.conversation_id;
  if target_app is not null then
    update as_assistant set call_count = call_count + 1 where id = target_app;
  end if;
  return new;
end;
$$;

drop trigger if exists trg_cv_message_assistant_call on cv_message;
create trigger trg_cv_message_assistant_call
  after insert on cv_message
  for each row
  execute function bump_assistant_call_count();

comment on function bump_assistant_call_count() is
  '每插入一条 USER 会话消息，给所属应用的 call_count 加一；应用市场「N 次调用」的唯一写入方。';
