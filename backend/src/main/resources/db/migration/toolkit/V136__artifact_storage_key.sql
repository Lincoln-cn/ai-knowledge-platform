-- 0.12.x · D：产物的字节交给 FileStorePort（真文件系统），表里只留键。
--
-- 为什么现在才搬：0.11 的产物只有"这一轮能看到"的需求，放 bytea 最省事；
--   0.12 要给配额与跨任务复用，字节必须在能独立计量与清理的地方。
--
-- 兼容：`storage_key` 非空 ⇒ 字节在存储里、`content` 为空；存量行 stay `storage_key is null` + `content` 有值，
--   读侧按"有键读键、没键读列"回退。这样滚动升级期间两份数据都能读。
--
-- 配额：写入侧按会话累计 size_bytes 卡上限（`app.toolkit.artifact-quota-bytes`，默认 100MB），
--   超限的这批产物整批不落 —— 不做"落一半"，否则用户看到的产物清单会缺一份且没有原因。
alter table tk_artifact
    add column if not exists storage_key varchar(255);

create index if not exists idx_tk_artifact_storage_key on tk_artifact (storage_key);

comment on column tk_artifact.storage_key is
    'FileStorePort 返回的相对键。非空表示字节在存储里、content 为空；为空的存量行读 content。';
