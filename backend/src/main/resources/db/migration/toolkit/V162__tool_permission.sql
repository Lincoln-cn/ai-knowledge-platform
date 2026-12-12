-- 0.20.x / 1.0：工具级权限（06 §11 判据④）。
-- ★ 权限点放在工具登记行上，而不是代码常量：同一个小工具在不同部署可以挂不同权限点；
--   NULL/空串 = 不按权限点收口（兼容既有工具），非空则必须由当前令牌的 authorities 持有。
alter table tk_tool
    add column if not exists permission_code varchar(128);

comment on column tk_tool.permission_code is
    '调用该工具所需的权限点；NULL/空 = 不按权限点收口。工具级权限与 tk_tool.enabled 正交：enabled 管“放不放出来”，permission_code 管“谁放得出来”。';
