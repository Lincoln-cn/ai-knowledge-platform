<template>
  <div class="page">
    <PageHeader title="工具运行" :desc="headerDesc">
      <template #actions>
        <el-button size="small" :icon="Refresh" :loading="loading" @click="reload">刷新</el-button>
      </template>
    </PageHeader>

    <div v-if="error" class="notice err">
      <b>加载失败：</b>{{ error }}
      <el-button size="small" type="primary" plain class="retry" @click="reload">重试</el-button>
    </div>

    <div class="stats">
      <div v-for="stat in stats" :key="stat.label" class="stat">
        <span class="stat-label">{{ stat.label }}</span>
        <span class="stat-value num">{{ stat.value }}</span>
        <span class="stat-note">{{ stat.note }}</span>
      </div>
    </div>

    <el-tabs v-model="tab" class="block">
      <el-tab-pane :label="`工具调用 ${view?.invocations.length ?? 0}`" name="calls">
        <el-table
          v-loading="loading"
          :data="view?.invocations ?? []"
          size="small"
          row-key="id"
        >
          <template #empty>
            <div class="empty-hint">
              还没有工具调用 —— 在对话里让模型用一次工具，这里就会出现；空白不等于系统出错。
            </div>
          </template>
          <el-table-column label="时间" width="180">
            <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
          </el-table-column>
          <el-table-column label="工具" width="110">
            <template #default="{ row }"><span class="mono">{{ row.toolName }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <el-tag size="small" :type="statusType(row.status)" disable-transitions>
                {{ statusLabel(row.status) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="耗时" width="90" align="right">
            <template #default="{ row }">{{ row.durationMs == null ? '—' : `${row.durationMs}ms` }}</template>
          </el-table-column>
          <el-table-column label="结果" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="ellipsis">{{ row.resultText || row.errorCode || '—' }}</span>
            </template>
          </el-table-column>
        </el-table>
        <p class="footnote">
          结果取的是工具返回的正文（失败时是错误说明）；正文里可能有模型写出的代码，
          页面上按纯文本展示，不执行。
        </p>
      </el-tab-pane>

      <el-tab-pane :label="`任务 ${view?.tasks.length ?? 0}`" name="tasks">
        <el-table v-loading="loading" :data="view?.tasks ?? []" size="small" row-key="id">
          <template #empty>
            <div class="empty-hint">
              还没有智能体任务 —— 应用类型是「智能体」且这一轮真的跑过计划与工具时，这里才会有一行。
            </div>
          </template>
          <el-table-column label="时间" width="180">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="目标" min-width="260">
            <template #default="{ row }">
              <span class="ellipsis" :title="row.goal">{{ row.goal }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <span :class="{ 'text-danger': row.status === 'FAILED' || row.status === 'CANCELLED' }">
                {{ TASK_LABELS[row.status] ?? row.status }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="工具调用" width="100" align="right">
            <template #default="{ row }">{{ row.toolCalls }}</template>
          </el-table-column>
          <el-table-column label="进度" width="120" align="right">
            <template #default="{ row }">
              {{ row.planSteps > 0 ? `${row.stepCount}/${row.planSteps}` : `${row.stepCount} 步` }}
            </template>
          </el-table-column>
        </el-table>
        <p class="footnote">
          进度是「已走步数 / 计划步数」（一步可调多次工具，所以工具调用数单独一列）；计划没拿到时只显示步数。
          任务终态与对话里那张任务卡片是同一个取值（`tk_task`）。
        </p>
      </el-tab-pane>

      <el-tab-pane :label="`产物 ${view?.artifacts.length ?? 0}`" name="artifacts">
        <el-table
          v-loading="loading"
          :data="view?.artifacts ?? []"
          size="small"
          row-key="id"
        >
          <template #empty>
            <div class="empty-hint">
              还没有产物 —— 让工具往 /work/out 写文件才会有；没有产物是正常结果，不是失败。
            </div>
          </template>
          <el-table-column label="时间" width="180">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="文件名" min-width="220">
            <template #default="{ row }"><span class="mono">{{ row.name }}</span></template>
          </el-table-column>
          <el-table-column label="类型" width="160">
            <template #default="{ row }">{{ row.mediaType }}</template>
          </el-table-column>
          <el-table-column label="大小" width="100" align="right">
            <template #default="{ row }">{{ formatSize(row.sizeBytes) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="100">
            <template #default="{ row }">
              <el-button link type="primary" size="small" :loading="downloading === row.id" @click="download(row)">
                下载
              </el-button>
            </template>
          </el-table-column>
        </el-table>
        <p class="footnote">
          下载按会话归属校验：别人的会话与不存在的产物都返回 404（同一条文案，不区分），
          所以列表里看得到的产物，只有它所属会话的人能取到。
        </p>
      </el-tab-pane>

      <el-tab-pane :label="`审计 ${view?.audits.length ?? 0}`" name="audits">
        <el-table v-loading="loading" :data="view?.audits ?? []" size="small" row-key="id">
          <template #empty>
            <div class="empty-hint">
              还没有运行侧审计 —— 跑过一次工具或下载过一次产物之后，这里会出现那两笔留痕。
            </div>
          </template>
          <el-table-column label="时间" width="180">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="动作" width="150">
            <template #default="{ row }">
              <span class="mono">{{ row.action }}</span>
            </template>
          </el-table-column>
          <el-table-column label="操作人" width="120">
            <template #default="{ row }">{{ row.actorName ?? '系统' }}</template>
          </el-table-column>
          <el-table-column label="对象" min-width="200">
            <template #default="{ row }">
              <span class="mono">{{ row.resourceType }} · {{ row.resourceId }}</span>
            </template>
          </el-table-column>
          <el-table-column label="明细" min-width="240" show-overflow-tooltip>
            <template #default="{ row }">{{ row.detail ?? '' }}</template>
          </el-table-column>
        </el-table>
        <p class="footnote">
          只列两笔：工具调用的终态（`tool.invoke`）与产物下载（`artifact.download`）。
          全平台的动作记录在「审计与风险 → 审计记录」，两处不是同一个问题。
        </p>
      </el-tab-pane>

      <el-tab-pane :label="`工具 ${tools.length}`" name="tools">
        <el-table v-loading="toolsLoading" :data="tools" size="small" row-key="id">
          <template #empty>
            <div class="empty-hint">
              {{ toolsError || '登记表里还没有工具 —— 工具由代码注册（`DevToolRegistry`），这里只负责开与关。' }}
            </div>
          </template>
          <el-table-column label="工具" width="220">
            <template #default="{ row }">
              <div class="tool-cell">
                <span class="mono">{{ row.code }}</span>
                <span class="tool-name">{{ row.name }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="说明" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">{{ row.description }}</template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }">
              <el-switch
                :model-value="row.enabled"
                :loading="savingTool === row.code"
                @change="(v: boolean | string | number) => toggleTool(row, Boolean(v))"
              />
            </template>
          </el-table-column>
        </el-table>
        <p class="footnote">
          停用不重启：注册表每次读登记表，下一轮对话就不再放出这个工具。已绑到应用/提示词上的名字保留，
          重新打开即恢复；要"彻底不给用"请去应用的「工具」区取消勾选。
        </p>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import { downloadArtifact, loadRuntime, type ArtifactRow, type RuntimeView } from '@/api/runtime'
import { listRegisteredTools, setRegisteredToolEnabled, type ToolEntry } from '@/api/tools'

const view = ref<RuntimeView | null>(null)
/** 工具登记表（0.13.0 · D4 的管理面）：开关复用 tk_tool.enabled，不建第二张表 */
const tools = ref<ToolEntry[]>([])
const toolsError = ref('')
const toolsLoading = ref(false)
const savingTool = ref('')
/**
 * 页头说明带上窗口（0.13.0 · D3）：只显示近 N 天，N 来自服务端配置。
 * 未加载时按 7 天兜底 —— 与 application.yml 的默认值一致，避免"加载前写着别的数"。
 */
const headerDesc = computed(
  () =>
    `工具调用与产物的只读读数，只显示近 ${view.value?.retentionDays ?? 7} 天，看最近跑过什么，不触发执行`,
)
const loading = ref(false)
const error = ref('')
const tab = ref<'calls' | 'artifacts' | 'tasks' | 'audits'>('calls')
const downloading = ref('')

const stats = computed(() => {
  const s = view.value?.summary
  return [
    { label: '总调用', value: s?.total ?? 0, note: '含所有工具' },
    { label: '成功', value: s?.succeeded ?? 0, note: '工具真的返回了结果' },
    { label: '失败', value: s?.failed ?? 0, note: '失败 / 超时 / 取消 / 起不来' },
    { label: '执行中', value: s?.running ?? 0, note: '此刻还在跑' },
    { label: '产物', value: s?.artifacts ?? 0, note: '工具写出的文件' }
  ]
})

async function reload() {
  loading.value = true
  error.value = ''
  try {
    view.value = await loadRuntime()
    void loadTools()
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    loading.value = false
  }
}

async function loadTools() {
  toolsLoading.value = true
  try {
    tools.value = await listRegisteredTools()
    toolsError.value = ''
  } catch (e) {
    // 读不到（多为权限）要说明原因：空表与"无权限"长得很像，不能让人以为平台没有工具
    tools.value = []
    toolsError.value = e instanceof Error ? e.message : String(e)
  } finally {
    toolsLoading.value = false
  }
}

async function toggleTool(row: ToolEntry, enabled: boolean) {
  savingTool.value = row.code
  try {
    const updated = await setRegisteredToolEnabled(row.code, enabled)
    row.enabled = updated.enabled
    ElMessage.success(updated.enabled ? `已启用 ${row.name}` : `已停用 ${row.name}，下一轮对话生效`)
  } catch (e) {
    ElMessage.error(`改不动：${e instanceof Error ? e.message : String(e)}`)
  } finally {
    savingTool.value = ''
  }
}

async function download(row: ArtifactRow) {
  downloading.value = row.id
  try {
    const { blob, fileName } = await downloadArtifact(row)
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = fileName
    anchor.click()
    URL.revokeObjectURL(url)
    ElMessage.success(`已下载 ${fileName}`)
  } catch (e) {
    ElMessage.error(`下载失败：${e instanceof Error ? e.message : String(e)}`)
  } finally {
    downloading.value = ''
  }
}

const STATUS_LABELS: Record<string, string> = {
  RUNNING: '执行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  TIMEOUT: '超时',
  CANCELLED: '已取消',
  LAUNCH_FAILED: '没起来'
}

function statusLabel(status: string) {
  return STATUS_LABELS[status] ?? status
}

function statusType(status: string): 'success' | 'warning' | 'danger' | 'primary' | 'info' {
  switch (status) {
    case 'SUCCEEDED':
      return 'success'
    case 'RUNNING':
      return 'primary'
    case 'FAILED':
      return 'danger'
    case 'TIMEOUT':
    case 'CANCELLED':
    case 'LAUNCH_FAILED':
      return 'warning'
    default:
      return 'info'
  }
}

const TASK_LABELS: Record<string, string> = {
  RUNNING: '进行中',
  PAUSED: '已暂停',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消'
}

const formatTime = (iso: string) => new Date(iso).toLocaleString('zh-CN', { hour12: false })

function formatSize(bytes: number) {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

onMounted(reload)
</script>

<style scoped>
.notice {
  padding: 12px 16px;
  border-radius: 8px;
  margin-bottom: 16px;
}

.notice.err {
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger);
}

.retry {
  margin-left: 12px;
}

.stats {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.stat {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px 16px;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
}

.stat-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.stat-value {
  font-size: 24px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.stat-note {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.block {
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 4px 16px 12px;
}

.ellipsis {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mono {
  font-family: var(--el-font-family, monospace);
  font-size: 13px;
}

.footnote {
  margin: 12px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}

.empty-hint {
  padding: 24px 16px;
  color: var(--el-text-color-secondary);
  font-size: var(--el-font-size-base);
}

.tool-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  line-height: 1.3;
}

.tool-name {
  color: var(--fg-2);
  font-size: var(--text-2xs);
}
</style>
