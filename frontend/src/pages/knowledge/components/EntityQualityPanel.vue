<script setup lang="ts">
/**
 * 实体质量总览。
 *
 * 它回答三个问题，其余一概不答：
 *   ① 现在这份图谱是什么时候、用什么规则抽的（当前运行 + 最近几次）
 *   ② 抽错了哪几条、错在哪一类（违规清单，按错误码分组）
 *   ③ 改完配置怎么让它生效（重建，带进度）
 *
 * ★ 这里**不做人工复核**（通过/拒绝/改名）—— 那是另一个页面。这一页只负责"看清楚"，
 *   把"修"与"重建"两个动作放在一起，是因为它们本来就是一件事的两半：改完不重建，
 *   页面上看到的还是旧结果。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  reviewEntity,
  getEntityIssues,
  getEntityGraphRebuild,
  getExtractionRuns,
  startEntityGraphRebuild,
  type EntityIssue,
  type EntityIssueScan,
  type ExtractionRun
} from '@/api/knowledge'

const props = defineProps<{ kbId: string; canManage: boolean }>()
const emit = defineEmits<{ (e: 'goto-entity', entityId: string): void }>()

/**
 * 错误码 → 人话。码的取值以后端 `EntityQualityScanner` 为准，这里**不能只写 `E4`** ——
 * 它实际发的是 `E4_SUBSTRING`，对不上就会在页面上露出原始码（2026-11-29 实测）。
 */
const ISSUE_LABELS: Record<string, string> = {
  E1_LONG_PHRASE: '长短语',
  E2_SENTENCE: '跨句拼接',
  E3_SUFFIX: '后缀误伤',
  E4_SUBSTRING: '长短并存',
  E5_TYPE: '类型不对',
  E6_RELATION: '关系方向可疑'
}

const scan = ref<EntityIssueScan | null>(null)
const runs = ref<ExtractionRun[]>([])
const loading = ref(false)
const rebuilding = ref(false)
const activeRunId = ref<string | null>(null)
/** 运行历史默认收起 —— 天天看的只有「错了几条、改没改完」。 */
const showRuns = ref(false)

const activeRun = computed(() => runs.value.find((r) => r.status === 'ACTIVE') ?? null)
const runningRun = computed(() => runs.value.find((r) => r.status === 'RUNNING') ?? null)

function timeText(value: string | null): string {
  if (!value) return '—'
  const d = new Date(value)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getMonth() + 1}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

async function load() {
  loading.value = true
  try {
    const [s, r] = await Promise.all([getEntityIssues(props.kbId), getExtractionRuns(props.kbId)])
    scan.value = s
    runs.value = r
  } catch (e) {
    ElMessage.error((e as Error).message || '质量数据没拉下来')
  } finally {
    loading.value = false
  }
}

/** 重建是分钟级动作，所以这里轮询到终态就停，不无限打接口。 */
async function poll(runId: string) {
  activeRunId.value = runId
  runner = window.setInterval(async () => {
    try {
      const run = await getEntityGraphRebuild(props.kbId, runId)
      if (run.status !== 'RUNNING') {
        stopPoll()
        rebuilding.value = false
        ElMessage.success(
          run.status === 'ACTIVE'
            ? `重建完成：${run.documentCount} 篇、${run.entityCount} 个实体、${run.relationCount} 条关系`
            : `重建结束但没成功：${run.error ?? run.status}`
        )
        await load()
      }
    } catch {
      stopPoll()
      rebuilding.value = false
    }
  }, 2000)
}

let runner: number | undefined
function stopPoll() {
  if (runner) {
    window.clearInterval(runner)
    runner = undefined
  }
}

async function rebuild() {
  if (!props.canManage) return
  try {
    await ElMessageBox.confirm(
      '会用当前配置把全库重抽一遍。期间检索继续用旧版，完成时切换；这一版不保留历史版本，切换后旧结果就没了。',
      '重建实体与关系',
      { confirmButtonText: '开始重建', cancelButtonText: '再想想' }
    )
  } catch {
    return
  }
  rebuilding.value = true
  try {
    const { runId } = await startEntityGraphRebuild(props.kbId)
    await poll(runId)
  } catch (e) {
    rebuilding.value = false
    const message = (e as Error).message || ''
    // 409 = 已经有一个在跑，把那一个的进度接过来看，不要让人以为失败了
    if (message.includes('正在') || message.includes('409')) {
      ElMessage.warning('这个库已经在重建了，下面显示的是那一次的进度')
      await load()
      const running = runs.value.find((r) => r.status === 'RUNNING')
      if (running) await poll(running.id)
    } else {
      ElMessage.error(message || '没能启动重建')
    }
  }
}

/** 裁决一条。拒绝与改名都会把这条从"能当锚点"里摘掉，所以成功后重新扫一遍。 */
async function decide(issue: EntityIssue, verdict: 'APPROVED' | 'REJECTED') {
  try {
    await reviewEntity(props.kbId, issue.entityId, verdict)
    ElMessage.success(verdict === 'REJECTED' ? `已拒绝「${issue.name}」—— 它不再参与检索锚点` : `已通过「${issue.name}」`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '裁决没成功')
  }
}

async function rename(issue: EntityIssue) {
  let next = ''
  try {
    const result = await ElMessageBox.prompt(
      `把「${issue.name}」改成什么？（改完视为已通过）`,
      '改正名字',
      {
        inputValue: issue.name,
        inputValidator: (v: string) => (v && v.trim() ? true : '名字不能为空')
      }
    )
    next = (result as { value: string }).value
  } catch {
    return
  }
  try {
    await reviewEntity(props.kbId, issue.entityId, 'RENAMED', next.trim())
    ElMessage.success(`已改名为「${next.trim()}」`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '改名没成功')
  }
}

onMounted(async () => {
  await load()
  // 进来时如果已经有在跑的（上一次没关页面），接着看它的进度
  const running = runs.value.find((r) => r.status === 'RUNNING')
  if (running) {
    rebuilding.value = true
    await poll(running.id)
  }
})

onBeforeUnmount(stopPoll)
</script>

<template>
  <div v-loading="loading" class="quality">
    <div class="status-bar">
      <span class="stat"><b>{{ scan?.entityCount ?? '—' }}</b> 实体</span>
      <span class="sep">·</span>
      <span class="stat"><b>{{ scan?.relationCount ?? '—' }}</b> 关系</span>
      <span class="sep">·</span>
      <span class="stat" :class="{ warn: (scan?.issues.length ?? 0) > 0 }">
        <b>{{ scan?.issues.length ?? '—' }}</b> 待处理
      </span>
      <span class="run-line">
        <template v-if="activeRun">
          · 当前版本 {{ timeText(activeRun.finishedAt) }}（{{ activeRun.documentCount }} 篇 /
          {{ activeRun.trigger === 'LEGACY' ? '历史遗留' : activeRun.trigger === 'REBUILD' ? '手工重建' : '上传时抽取' }}）
        </template>
      </span>
      <span class="grow" />
      <el-button
        type="primary"
        :disabled="!canManage || rebuilding"
        :loading="rebuilding"
        @click="rebuild"
      >
        {{ rebuilding ? '正在重建…' : '重建图谱' }}
      </el-button>
    </div>

    <div v-if="runningRun" class="running">
      <span class="dot" />
      正在重建：{{ runningRun.documentCount }} 篇已处理 · {{ runningRun.entityCount }} 实体 ·
      {{ runningRun.relationCount }} 关系（完成后自动刷新，检索期间用旧版）
    </div>

    <p class="lede">
      这里只列<strong>过不了抽取判据</strong>的名字。看一眼：对就通过，错就拒绝（它不再参与检索），
      写得不对就改名 —— 处理过的会从这张表里消失。
    </p>

    <el-table
      v-if="(scan?.issues.length ?? 0) > 0"
      :data="scan?.issues ?? []"
      max-height="380"
      class="table"
    >
      <el-table-column label="名字" min-width="260">
        <template #default="{ row }">
          <button type="button" class="chip" @click="emit('goto-entity', row.name)">
            {{ row.name }}
          </button>
        </template>
      </el-table-column>
      <el-table-column label="问题" min-width="220">
        <template #default="{ row }">
          <span class="why-tag">{{ ISSUE_LABELS[row.code] ?? row.code }}</span>
          <span class="why">{{ row.reason }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="180" align="right">
        <template #default="{ row }">
          <el-button size="small" link type="primary" :disabled="!canManage" @click="decide(row, 'APPROVED')">
            通过
          </el-button>
          <el-button size="small" link type="danger" :disabled="!canManage" @click="decide(row, 'REJECTED')">
            拒绝
          </el-button>
          <el-button size="small" link :disabled="!canManage" @click="rename(row)">改名</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div v-else class="empty">没有待处理的名字 —— 按当前判据，抽出来的都站得住。</div>

    <div class="runs-toggle">
      <button type="button" class="link-btn" @click="showRuns = !showRuns">
        {{ showRuns ? '收起' : '查看' }}最近几次运行（{{ runs.length }}）
      </button>
    </div>

    <table v-if="showRuns" class="runs">
      <thead>
        <tr>
          <th>开始</th>
          <th>来源</th>
          <th>状态</th>
          <th class="num">篇</th>
          <th class="num">实体</th>
          <th class="num">关系</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="run in runs.slice(0, 8)" :key="run.id">
          <td>{{ timeText(run.startedAt) }}</td>
          <td>{{ run.trigger }}</td>
          <td>
            <span class="status" :class="run.status.toLowerCase()">{{ run.status }}</span>
          </td>
          <td class="num">{{ run.documentCount }}</td>
          <td class="num">{{ run.entityCount }}</td>
          <td class="num">{{ run.relationCount }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.quality {
  padding: var(--space-sm) 0;
}
.kpi-row {
  display: flex;
  gap: var(--space-md);
  margin-bottom: var(--space-sm);
}
.kpi {
  flex: 1;
  padding: var(--space-sm) var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
}
.kpi.warn {
  border-color: var(--color-warn);
}
.kpi-label {
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.kpi-value {
  margin-top: 2px;
  font-size: 22px;
  font-weight: 600;
  color: var(--color-ink);
  font-variant-numeric: tabular-nums;
}
.kpi-value.small {
  font-size: var(--text-sm);
  font-weight: 500;
}
.run-line {
  margin-bottom: var(--space-xs);
  font-size: var(--text-sm);
  color: var(--color-muted);
}
.running {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: var(--space-xs);
  font-size: var(--text-sm);
  color: var(--color-accent);
}
.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-accent);
}
.actions {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  margin: var(--space-sm) 0 var(--space-md);
}
.hint {
  font-size: var(--text-2xs);
  color: var(--color-muted);
  line-height: 1.6;
}
.block-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-sm);
  margin: var(--space-md) 0 var(--space-xs);
}
.block-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}
.block-note {
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.empty {
  padding: var(--space-md);
  border: 1px dashed var(--color-rule);
  border-radius: var(--radius-md);
  font-size: var(--text-sm);
  color: var(--color-muted);
}
.group {
  padding: var(--space-sm) 0;
  border-top: 1px solid var(--color-rule);
}
.group-head {
  display: flex;
  align-items: center;
  gap: 6px;
}
.tag {
  padding: 0 5px;
  border-radius: var(--radius-sm);
  background: var(--color-warn-soft);
  color: var(--color-warn);
  font-size: var(--text-2xs);
  font-weight: 600;
}
.group-label {
  font-size: var(--text-sm);
  color: var(--color-ink);
}
.group-count {
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.group-reason {
  margin: 2px 0 6px;
  font-size: var(--text-2xs);
  color: var(--color-muted);
  line-height: 1.6;
}
.rows {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.row {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  padding: 2px 0;
}
.row:hover {
  background: var(--color-surface-2);
}
.row-actions {
  display: flex;
  gap: 2px;
  opacity: 0;
}
.row:hover .row-actions {
  opacity: 1;
}
.chip {
  padding: 2px 8px;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-surface-2);
  color: var(--color-ink-2);
  font-size: var(--text-2xs);
  cursor: pointer;
}
.chip:hover {
  border-color: var(--color-accent);
  color: var(--color-accent);
}
.runs {
  width: 100%;
  border-collapse: collapse;
  font-size: var(--text-2xs);
}
.runs th,
.runs td {
  padding: 6px 8px;
  border-bottom: 1px solid var(--color-rule);
  text-align: left;
  color: var(--color-ink-2);
}
.runs th {
  color: var(--color-muted);
  font-weight: 500;
}
.runs .num {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.status {
  padding: 0 5px;
  border-radius: var(--radius-sm);
  background: var(--color-surface-2);
  color: var(--color-muted);
}
.status.active {
  background: var(--color-ok-soft);
  color: var(--color-ok);
}
.status.running {
  background: var(--color-accent-soft);
  color: var(--color-accent);
}
.status.failed {
  background: var(--color-warn-soft);
  color: var(--color-warn);
}

.status-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-xs);
  padding-bottom: var(--space-sm);
  border-bottom: 1px solid var(--color-rule);
}

.status-bar .stat {
  color: var(--color-muted);
}

.status-bar .stat b {
  color: var(--color-ink-2);
  font-variant-numeric: tabular-nums;
}

.status-bar .stat.warn b {
  color: var(--color-warn);
}

.status-bar .sep,
.status-bar .run-line {
  color: var(--color-faint);
  font-size: var(--text-xs);
}

.status-bar .grow {
  flex: 1 1 auto;
}

.lede {
  margin: 0;
  color: var(--color-muted);
  line-height: 1.7;
}

.table .chip {
  padding: 0;
  border: 0;
  background: none;
  color: var(--color-ink);
  cursor: pointer;
}

.table .chip:hover {
  color: var(--color-accent-hover);
  text-decoration: underline;
}

.why-tag {
  display: inline-block;
  padding: 0 6px;
  border-radius: var(--radius-sm);
  background: var(--color-surface-2);
  color: var(--color-ink-2);
  font-size: var(--text-2xs);
}

.why {
  margin-left: var(--space-xs);
  color: var(--color-muted);
  font-size: var(--text-xs);
}

.runs-toggle {
  margin-top: var(--space-xs);
}

.link-btn {
  padding: 0;
  border: 0;
  background: none;
  color: var(--color-accent-hover);
  cursor: pointer;
  font-size: var(--text-xs);
}
</style>
