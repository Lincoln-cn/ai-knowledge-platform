import type { RouteRecordRaw } from 'vue-router'
import { PERM } from '@/constants/permissions'

export default [
  {
    path: 'audit-traces',
    name: 'audit-traces',
    component: () => import('./Index.vue'),
    meta: { title: '请求链路', permission: PERM.auditView },
  },
] satisfies RouteRecordRaw[]
