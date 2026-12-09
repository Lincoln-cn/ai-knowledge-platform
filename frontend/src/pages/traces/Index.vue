<template>
  <div class="page">
    <PageHeader
      title="请求链路"
      desc="一次问答从检索到模型到工具，各花了多久；只读，30 天后自动清理"
    >
      <template #actions>
        <el-button size="small" :icon="Refresh" :loading="loading" @click="refresh">刷新</el-button>
      </template>
    </PageHeader>

    <div class="notice info">
      链路按 <code>traceId</code> 串联：检索段、每一轮模型调用、每一次工具调用都在同一条账上。
      这里能看到问句与耗时，所以权限是「审计查看」，不是普通问答用户可读。
    </div>

    <div class="filters panel">
      <el-input
        v-model="query.traceId"
        size="small"
        placeholder="traceId（可留空）"
        clearable
        style="width: 240px"
        @keyup.enter="load"
        @clear="load"
      />
      <el-input
        v-model="query.conversationId"
        size="small"
        placeholder="会话 id（可留空）"
        clearable
        style="width: 280px"
        @keyup.enter="load"
        @clear="load"
      />
      <el-button size="small" :icon="Search" :loading="loading" @click="load">查询</el-button>
      <span class="muted">共 {{ rows.length }} 条（最多 50 条）</span>
    </div>

    <div class="panel">
      <el-table
        v-loading="loading"
        :data="rows"
        size="small"
        @row-click="openDetail"
      >
        <template #empty>
          <div class="table-empty">
            <p>还没有请求链路。</p>
            <p class="muted">发一轮问答后，检索、模型与工具耗时会自动记到同一条 trace 上。</p>
            <el-button link type="primary" @click="goConversation">去发起一轮问答</el-button>
          </div>
        </template>
        <el-table-column label="问句" min-width="260">
          <template #default="{ row }">
            <span class="question">{{ row.question || '（空）' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="总耗时" width="100">
          <template #default="{ row }">{{ row.totalMs == null ? '—' : row.totalMs + ' ms' }}</template>
        </el-table-column>
        <el-table-column label="段" width="70">
          <template #default="{ row }">{{ row.spanCount }}</template>
        </el-table-column>
        <el-table-column label="tokens" width="110">
          <template #default="{ row }">
            {{ row.promptTokens == null ? '—' : `${row.promptTokens} / ${row.completionTokens ?? 0}` }}
          </template>
        </el-table-column>
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
        </el-table-column>
      </el-table>
    </div>

    <el-drawer v-model="detailOpen" title="链路详情" size="620px">
      <div v-if="detail" class="detail">
        <div class="detail-head">
          <div class="detail-question">{{ detail.summary.question }}</div>
          <div class="muted">
            {{ statusLabel(detail.summary.status) }} ·
            {{ detail.summary.totalMs == null ? '未收口' : detail.summary.totalMs + ' ms' }} ·
            {{ formatTime(detail.summary.startedAt) }}
          </div>
        </div>

        <el-timeline>
          <el-timeline-item
            v-for="span in detail.spans"
            :key="span.seq"
            :timestamp="`${span.durationMs} ms`"
            placement="top"
            :type="spanType(span.kind)"
          >
            <div class="span">
              <div class="span-head">
                <b>{{ span.kind }}</b>
                <span>{{ span.name }}</span>
                <el-tag size="small" :type="span.status === 'OK' ? 'success' : 'info'">
                  {{ span.status }}
                </el-tag>
              </div>
              <pre v-if="Object.keys(span.detail || {}).length" class="span-detail">{{ pretty(span.detail) }}</pre>
            </div>
          </el-timeline-item>
        </el-timeline>
        <el-empty v-if="detail.spans.length === 0" description="这条链路还没有段" />
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Refresh, Search } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import { getTrace, listTraces, type TraceDetail, type TraceSummary } from '@/api/traces'

const rows = ref<TraceSummary[]>([])
const router = useRouter()
const loading = ref(false)
const query = reactive({ traceId: '', conversationId: '' })

const detailOpen = ref(false)
const detail = ref<TraceDetail | null>(null)

async function load() {
  loading.value = true
  try {
    rows.value = await listTraces({
      traceId: query.traceId.trim() || undefined,
      conversationId: query.conversationId.trim() || undefined,
      limit: 50,
    })
  } finally {
    loading.value = false
  }
}

function refresh() {
  void load()
}

function goConversation() {
  void router.push('/conversation')
}

async function openDetail(row: TraceSummary) {
  detail.value = await getTrace(row.traceId)
  detailOpen.value = true
}

const STATUS_LABELS: Record<string, string> = {
  RUNNING: '进行中',
  COMPLETED: '已完成',
  GENERATED: '已完成',
  STOPPED: '已停止',
  FAILED: '失败',
  IDLE_TIMEOUT: '空闲超时',
  DISCONNECT: '连接断开',
}

function statusLabel(status: string): string {
  return STATUS_LABELS[status] ?? status
}

function statusType(status: string): 'success' | 'warning' | 'danger' | 'info' {
  if (status === 'COMPLETED' || status === 'GENERATED') return 'success'
  if (status === 'RUNNING') return 'warning'
  if (status === 'FAILED') return 'danger'
  return 'info'
}

function spanType(kind: string): 'primary' | 'success' | 'warning' | 'info' {
  if (kind === 'RETRIEVAL') return 'primary'
  if (kind === 'LLM') return 'success'
  if (kind === 'TOOL') return 'warning'
  return 'info'
}

function formatTime(value: string | null): string {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

function pretty(value: Record<string, unknown>): string {
  return JSON.stringify(value, null, 2)
}

onMounted(load)
</script>

<style scoped>
.filters {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  flex-wrap: wrap;
  padding: var(--space-md);
  margin-bottom: var(--space-md);
}

.question {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.detail {
  padding: 0 var(--space-sm) var(--space-lg);
}

.detail-head {
  padding-bottom: var(--space-md);
  border-bottom: 1px solid var(--border-subtle);
  margin-bottom: var(--space-md);
}

.detail-question {
  font-weight: 600;
  margin-bottom: var(--space-xs);
  line-height: var(--leading-body);
}

.span-head {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  margin-bottom: var(--space-xs);
}

.span-detail {
  margin: 0;
  padding: var(--space-sm);
  background: var(--surface-sunken);
  border-radius: var(--radius-sm);
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}
.table-empty {
  padding: 36px 0;
  line-height: var(--leading-body);
}
.table-empty p {
  margin: 0 0 6px;
}
</style>
