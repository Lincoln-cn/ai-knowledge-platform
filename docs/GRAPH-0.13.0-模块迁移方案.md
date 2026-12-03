# GRAPH · 0.13.0 模块迁移与图谱能力（执行方案）

> 2026-12-04 拍板。用户要求：**一次改完**（模块 + 表 + 代码 + 端点 + 前端页 + 多跳），接受一次停服迁移；
> 抽取 = NER + 规则，LLM 补抽做成开关 `app.graph.llm-relations.enabled`（默认关）。

## 一、决策记录

| 议题 | 决定 |
| --- | --- |
| 模块形态 | 保持 Modulith 单 Maven 模块；新增 `graph` 应用模块 |
| 表迁移 | **物理改名** `kb_* → gr_*`（V139），历史迁移文件不动（Flyway 校验和） |
| 外键 | **全去 FK**（`kb_id` / `segment_id` 只留同名列），不建视图 |
| 抽取触发 | `platform` 端口 `GraphIndexPort`，knowledge 调、graph 实现 |
| 字典 | `kb_entity_dict → gr_entity_dict`，进 graph |
| 端点 | 前缀改 `/api/v1/graph/...` |
| 前端 | 独立 `/graph` 页（「知识」组）+ 知识库详情入口 |
| 多跳 | `GraphQueryPort.neighbors(kbId, entityIds, depth)`，retrieval 与 Agent 工具共用 |
| 验证 | 空库迁移测试（Testcontainers 跑全部迁移，断言 `gr_*` 在、`kb_entity` 不在）+ 本机旧库升级 |

## 二、表改名清单（V139）

`kb_entity` · `kb_entity_alias` · `kb_entity_mention` · `kb_relation` · `kb_entity_dict` · `kb_entity_merge_dismiss`
→ 同名 `gr_*`；索引/约束/触发器逐个 `rename`；FK 一并删除。

## 三、依赖方向

```
knowledge ──(GraphIndexPort, platform)──▶ graph
retrieval ──(GraphQueryPort, platform)──▶ graph
graph     ──▶ platform, modelcatalog(可选，LLM 补抽开关)
```

`ModuleBoundaryTest` 必须加：`knowledge` 不得依赖 `graph`。

## 四、验收

1. 空库迁移测试绿（新库从 V1 跑到最新，`gr_*` 表在）。
2. 本机旧库停服 → 起后端跑 V139 → 启动成功。
3. 检索扩召回仍工作（`RelationRecallPort` 走 graph）。
4. `/graph` 页能看到实体/关系，点实体看邻居。
5. Agent 工具 `graph_neighbors` 在一个 AGENT 应用上可调用。
