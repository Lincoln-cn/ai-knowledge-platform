/**
 * 图谱：各知识库的实体与关系（2026-12-03 从「知识库详情 tab」抽成独立页）。
 *
 * <p>为什么独立：图谱有了自己的生命周期（抽取、合并、质量巡检、多跳查询），也有自己的消费方
 * （检索扩召回、Agent 工具、以后的关系可视化）—— 它不再是"某个知识库的一个 tab"。
 *
 * <p>权限用 `knowledge:view`：图谱读的是知识库的内容资产，能看库的人就能看它的图；
 * 合并/复核这类写动作仍由面板内部按 `knowledge:manage` 控制。
 */
import type { RouteRecordRaw } from 'vue-router'
import { PERM } from '@/constants/permissions'

export default [
  {
    path: 'graph',
    name: 'graph',
    component: () => import('./Index.vue'),
    meta: { title: '图谱', permission: PERM.knowledgeView }
  }
] satisfies RouteRecordRaw[]
