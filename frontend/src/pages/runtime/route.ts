/**
 * 运行时状态：工具调用与产物的只读读数（`0.10.x` · S6）。
 *
 * <p>★ 为什么单独一页而不是塞进运营指标：运营指标回答"质量与用量"，这一页回答
 * "刚才那次工具调用到底跑成什么样" —— 排查时看的是不同的东西，混在一页会让值班的人
 * 在两个问题之间来回切。
 *
 * <p>★ 它是只读的：不做重试、不做取消。重试要重发一轮（那是对话页的事），取消走对话页的停止。
 */
import type { RouteRecordRaw } from 'vue-router'
import { PERM } from '@/constants/permissions'

export default [
  {
    path: 'runtime',
    name: 'runtime',
    component: () => import('./Index.vue'),
    meta: { title: '工具运行', permission: PERM.dashboardView }
  }
] satisfies RouteRecordRaw[]
