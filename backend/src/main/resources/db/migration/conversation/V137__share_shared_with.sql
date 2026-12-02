-- 0.12.x · A（另一半）：定向共享
--
-- 现状：`cv_share` 只有 token，一条链接谁拿到谁都能读 —— 它是"公开只读凭证"。
-- 0.12 加一列 `shared_with`：非空表示这条分享只给这一个登录用户（产物门控也因此有了"共享会话的人"这个对象）。
--
-- ★ 与公开链接的关系：`shared_with` 非空 ⇒ 该 token 不再走公开面（`resolvePublic` 拒绝），
--   避免"以为只给了某人、其实是公开链接"这种最危险的错配。
--
-- ★ 不存"共享给我"的推送：读侧按 `shared_with = 当前用户` 查，不做 fan-out 写表。
alter table cv_share
    add column if not exists shared_with uuid references iam_user (id) on delete cascade;

create index if not exists idx_cv_share_shared_with on cv_share (shared_with, conversation_id);

comment on column cv_share.shared_with is
    '非空 = 定向共享给这个用户（该 token 不再走公开面）；为空 = 公开分享链接。';
