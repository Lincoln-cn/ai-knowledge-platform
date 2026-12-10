<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import ToolPicker from '@/components/ToolPicker.vue'
import FunctionsPanel from './FunctionsPanel.vue'
import { useSessionStore } from '@/stores/session'
import { listFunctions } from '@/api/functionLibrary'
import {
  createToolBundle,
  deleteToolBundle,
  listRegisteredTools,
  listToolBundles,
  setRegisteredToolEnabled,
  updateToolBundle,
  type ToolBundle,
  type ToolEntry,
} from '@/api/tools'

/**
 * 工具与工具包（0.13.x · 1.1）。
 *
 * ★ 为什么包要单独一页、而不是塞进每个应用的勾选框：应用多、工具多时"一个个勾"既慢又容易漏配；
 *   包是编辑期的便利 —— 选一个包 = 展开成包内所有工具名，落库仍是单个工具。
 * ★ 删包不影响已引用它的应用：已展开的工具名留在应用绑定里，界面用"被 N 个应用引用"提示影响面。
 */
const session = useSessionStore()
const canManage = computed(() => session.can('system:manage'))

const tools = ref<ToolEntry[]>([])
const bundles = ref<ToolBundle[]>([])
const functionCount = ref(0)
const loading = ref(false)
const saving = ref(false)

const dialogVisible = ref(false)
const editing = ref<ToolBundle | null>(null)
const form = ref({ code: '', name: '', description: '', toolCodes: [] as string[] })

// 工具到 200+ 时的浏览器端收口：搜索 + 状态筛选 + 按命名空间分组 + 分页。
// 数据仍一次拉全量（200 条约 20–30 KB，接口层不是瓶颈），这里的筛选不产生额外请求。
const TOOL_PAGE_SIZE = 20
const tab = ref<'tools' | 'bundles' | 'functions'>('tools')
const toolKeyword = ref('')
const toolStatus = ref<'all' | 'enabled' | 'disabled'>('all')
const groupFilter = ref('all')
const toolPage = ref(1)
const bundleKeyword = ref('')

const enabledToolCount = computed(() => tools.value.filter((t) => t.enabled).length)
const disabledToolCount = computed(() => tools.value.length - enabledToolCount.value)
const filteredTools = computed(() => {
  const q = toolKeyword.value.trim().toLowerCase()
  return tools.value.filter((t) => {
    if (toolStatus.value === 'enabled' && !t.enabled) return false
    if (toolStatus.value === 'disabled' && t.enabled) return false
    if (!q) return true
    return (
      t.name.toLowerCase().includes(q) ||
      t.code.toLowerCase().includes(q) ||
      (t.description ?? '').toLowerCase().includes(q)
    )
  })
})

/** 命名空间取 code 的第一段，和 ToolPicker 的分组口径保持一致。 */
const groupKeyOf = (code: string) => code.split(/[._-]/)[0] || '其他'

/** 只在工具多的时候出现分组栏；几件工具时不制造一排只有一项的导航。 */
const showGroupRail = computed(() => tools.value.length > 20)

const groupStats = computed(() => {
  const counts = new Map<string, number>()
  for (const tool of filteredTools.value) {
    const key = groupKeyOf(tool.code)
    counts.set(key, (counts.get(key) ?? 0) + 1)
  }
  return [...counts.entries()]
    .map(([key, count]) => ({ key, count }))
    .sort((a, b) => {
      if (a.key === '其他') return 1
      if (b.key === '其他') return -1
      return a.key.localeCompare(b.key)
    })
})

const visibleTools = computed(() => {
  if (!showGroupRail.value || groupFilter.value === 'all') return filteredTools.value
  return filteredTools.value.filter((tool) => groupKeyOf(tool.code) === groupFilter.value)
})

const pagedTools = computed(() => {
  const start = (toolPage.value - 1) * TOOL_PAGE_SIZE
  return visibleTools.value.slice(start, start + TOOL_PAGE_SIZE)
})
const filteredBundles = computed(() => {
  const q = bundleKeyword.value.trim().toLowerCase()
  if (!q) return bundles.value
  return bundles.value.filter(
    (b) =>
      b.name.toLowerCase().includes(q) ||
      b.code.toLowerCase().includes(q) ||
      (b.description ?? '').toLowerCase().includes(q)
  )
})
const toolNameMap = computed(() => new Map(tools.value.map((t) => [t.code, t.name])))
const disabledInForm = computed(() =>
  form.value.toolCodes.filter((code) => {
    const tool = tools.value.find((t) => t.code === code)
    return !tool || !tool.enabled
  })
)

watch([toolKeyword, toolStatus, groupFilter], () => {
  toolPage.value = 1
})
watch(
  () => visibleTools.value.length,
  (n) => {
    const maxPage = Math.max(1, Math.ceil(n / TOOL_PAGE_SIZE))
    if (toolPage.value > maxPage) toolPage.value = maxPage
  }
)
// 筛选后当前分组可能已经空了：回到「全部」，不要留一个查不到东西的选中项。
watch(groupStats, (list) => {
  if (groupFilter.value !== 'all' && !list.some((group) => group.key === groupFilter.value)) {
    groupFilter.value = 'all'
  }
})

const load = async () => {
  loading.value = true
  try {
    const [t, b, f] = await Promise.all([
      listRegisteredTools(),
      listToolBundles(),
      listFunctions(),
    ])
    tools.value = t ?? []
    bundles.value = b ?? []
    functionCount.value = (f ?? []).length
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '工具与工具包读取失败')
  } finally {
    loading.value = false
  }
}

const toggleTool = async (row: ToolEntry, next: boolean) => {
  try {
    await setRegisteredToolEnabled(row.code, next)
    ElMessage.success(next ? `已启用「${row.name}」，下一轮对话即可用` : `已停用「${row.name}」，下一轮对话不再放出`)
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
    await load()
  }
}

const openCreate = () => {
  editing.value = null
  form.value = { code: '', name: '', description: '', toolCodes: [] }
  dialogVisible.value = true
}

const openEdit = (bundle: ToolBundle) => {
  editing.value = bundle
  form.value = {
    code: bundle.code,
    name: bundle.name,
    description: bundle.description,
    toolCodes: [...bundle.toolCodes],
  }
  dialogVisible.value = true
}

const save = async () => {
  if (!form.value.name.trim()) {
    ElMessage.warning('包名不能为空')
    return
  }
  if (disabledInForm.value.length) {
    ElMessage.warning(
      `包内不能含已停用或不存在的工具：${disabledInForm.value.map((code) => toolName(code)).join('、')}`
    )
    return
  }
  saving.value = true
  try {
    if (editing.value) {
      await updateToolBundle(editing.value.id, {
        name: form.value.name,
        description: form.value.description,
        toolCodes: form.value.toolCodes,
      })
      ElMessage.success('已保存')
    } else {
      await createToolBundle(form.value)
      ElMessage.success('已新建')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

const remove = async (bundle: ToolBundle) => {
  const promptRefs = bundle.promptRefCount ?? 0
  const hint =
    bundle.refCount > 0 || promptRefs > 0
      ? `这个包被 ${bundle.refCount} 个应用、${promptRefs} 件提示词引用；删包不会动它们已展开的工具，只是以后不能再整包勾选。`
      : '删包不影响任何应用或提示词（还没有人引用它）。'
  try {
    await ElMessageBox.confirm(hint, `删除工具包「${bundle.name}」？`, {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
    await deleteToolBundle(bundle.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error(e instanceof Error ? e.message : '删除失败')
    }
  }
}

const toolName = (code: string) => toolNameMap.value.get(code) ?? code
const bundlePreview = (bundle: ToolBundle) => bundle.toolCodes.slice(0, 6).map(toolName)
const bundleTooltip = (bundle: ToolBundle) => {
  const names = bundle.toolCodes.slice(0, 50).map(toolName)
  return names.join('、') + (bundle.toolCodes.length > 50 ? `…等 ${bundle.toolCodes.length} 件` : '')
}

onMounted(load)
</script>

<template>
  <div class="page">
    <PageHeader
      title="工具与工具包"
      desc="工具是能被模型调用的动作；包把几件工具打成一捆，应用或角色提示词里一次选包。停用即时生效，不用重启。"
    />

    <div class="stats">
      <div class="stat">
        <span class="stat-value">{{ tools.length }}</span>
        <span class="stat-label">工具总数</span>
      </div>
      <div class="stat">
        <span class="stat-value">{{ enabledToolCount }}</span>
        <span class="stat-label">已启用</span>
      </div>
      <div class="stat">
        <span class="stat-value">{{ disabledToolCount }}</span>
        <span class="stat-label">已停用</span>
      </div>
      <div class="stat">
        <span class="stat-value">{{ bundles.length }}</span>
        <span class="stat-label">工具包</span>
      </div>
    </div>

    <div class="segmented" role="tablist" aria-label="工具与工具包">
      <button
        type="button"
        role="tab"
        :aria-selected="tab === 'tools'"
        :class="['seg', { active: tab === 'tools' }]"
        @click="tab = 'tools'"
      >
        工具
        <span class="seg-count">{{ tools.length }}</span>
      </button>
      <button
        type="button"
        role="tab"
        :aria-selected="tab === 'bundles'"
        :class="['seg', { active: tab === 'bundles' }]"
        @click="tab = 'bundles'"
      >
        工具包
        <span class="seg-count">{{ bundles.length }}</span>
      </button>
      <button
        type="button"
        role="tab"
        :aria-selected="tab === 'functions'"
        :class="['seg', { active: tab === 'functions' }]"
        @click="tab = 'functions'"
      >
        函数库
        <span class="seg-count">{{ functionCount }}</span>
      </button>
    </div>

    <section v-show="tab === 'tools'" class="panel" role="tabpanel" aria-label="工具">
      <div class="panel-bar">
        <el-input
          v-model="toolKeyword"
          clearable
          placeholder="搜索工具名 / 标识 / 说明"
          class="bar-search"
        />
        <el-select v-model="toolStatus" class="bar-status">
          <el-option label="全部状态" value="all" />
          <el-option label="已启用" value="enabled" />
          <el-option label="已停用" value="disabled" />
        </el-select>
        <span class="hint bar-hint">已启用 {{ enabledToolCount }} · 已停用 {{ disabledToolCount }}</span>
      </div>
      <div :class="['tools-body', { 'has-rail': showGroupRail }]">
        <aside v-if="showGroupRail" class="rail" aria-label="按命名空间筛选">
          <button
            type="button"
            class="rail-item"
            :class="{ active: groupFilter === 'all' }"
            @click="groupFilter = 'all'"
          >
            <span class="rail-name">全部</span>
            <span class="rail-count">{{ filteredTools.length }}</span>
          </button>
          <button
            v-for="group in groupStats"
            :key="group.key"
            type="button"
            class="rail-item"
            :class="{ active: groupFilter === group.key }"
            @click="groupFilter = group.key"
          >
            <span class="rail-name">{{ group.key }}</span>
            <span class="rail-count">{{ group.count }}</span>
          </button>
        </aside>
        <div class="tools-main">
          <el-table
            v-loading="loading"
            :data="pagedTools"
            row-key="code"
            size="small"
            max-height="56vh"
          >
            <el-table-column prop="name" label="工具" width="190">
              <template #default="{ row }">
                <div class="tool-name">{{ row.name }}</div>
                <div class="tool-code">{{ row.code }}</div>
              </template>
            </el-table-column>
            <el-table-column prop="description" label="说明" min-width="260" show-overflow-tooltip />
            <el-table-column label="状态" width="86" align="center">
              <template #default="{ row }">
                <el-switch
                  :model-value="row.enabled"
                  :disabled="!canManage"
                  :aria-label="`${row.name} 启用状态`"
                  @change="(v: boolean | string | number) => toggleTool(row, Boolean(v))"
                />
              </template>
            </el-table-column>
            <template #empty>
              <div class="empty-hint">
                {{ toolKeyword || toolStatus !== 'all' || groupFilter !== 'all' ? '没有匹配的工具' : '还没有登记任何工具；等执行器注册后这里会出现。' }}
              </div>
            </template>
          </el-table>
          <div class="table-foot">
            <span class="hint">显示 {{ pagedTools.length }} / {{ visibleTools.length }} 件</span>
            <el-pagination
              v-if="visibleTools.length > TOOL_PAGE_SIZE"
              v-model:current-page="toolPage"
              :page-size="TOOL_PAGE_SIZE"
              :total="visibleTools.length"
              layout="prev, pager, next"
              small
              background
            />
          </div>
        </div>
      </div>
    </section>

    <section v-show="tab === 'bundles'" class="panel" role="tabpanel" aria-label="工具包">
      <div class="panel-bar">
        <el-input
          v-model="bundleKeyword"
          clearable
          placeholder="搜索包名 / 标识 / 说明"
          class="bar-search"
        />
        <span class="hint bar-hint">共 {{ filteredBundles.length }} 个包</span>
        <el-button v-if="canManage" type="primary" size="small" @click="openCreate">
          新建工具包
        </el-button>
      </div>
      <div v-if="filteredBundles.length" v-loading="loading" class="bundle-grid">
        <article v-for="bundle in filteredBundles" :key="bundle.id" class="bundle-card">
          <header class="bundle-hd">
            <div class="bundle-title">
              <h3>{{ bundle.name }}</h3>
              <span class="tool-code">{{ bundle.code }}</span>
            </div>
            <div v-if="canManage" class="bundle-actions">
              <el-button link type="primary" size="small" @click="openEdit(bundle)">编辑</el-button>
              <el-button link type="danger" size="small" @click="remove(bundle)">删除</el-button>
            </div>
          </header>
          <p class="bundle-desc">{{ bundle.description || '未写说明' }}</p>
          <div class="chips">
            <span v-if="bundle.toolCodes.length === 0" class="hint">（空包）</span>
            <template v-else>
              <span v-for="code in bundlePreview(bundle)" :key="code" class="chip">
                {{ toolName(code) }}
              </span>
              <el-tooltip
                v-if="bundle.toolCodes.length > 6"
                :content="bundleTooltip(bundle)"
                placement="top"
              >
                <span class="chip more">+{{ bundle.toolCodes.length - 6 }}</span>
              </el-tooltip>
            </template>
          </div>
          <footer class="bundle-ft">
            <span class="refs">{{ bundle.refCount }} 应用 · {{ bundle.promptRefCount ?? 0 }} 提示词</span>
            <span class="hint">{{ bundle.toolCodes.length }} 件工具</span>
          </footer>
        </article>
      </div>
      <div v-else class="empty-hint">
        {{ bundleKeyword ? '没有匹配的工具包' : '还没有工具包；可以把常用的几件工具打成一包，应用里一次勾选。' }}
      </div>
      <p class="footnote">
        包只是编辑期的便利：应用或角色提示词选包后，包内工具会在保存时展开成单个工具名；删包不影响已引用它的应用或提示词。
      </p>
    </section>

    <el-dialog
      v-model="dialogVisible"
      :title="editing ? `编辑工具包 · ${editing.name}` : '新建工具包'"
      width="720px"
    >
      <el-form label-width="88px" label-position="top">
        <el-form-item label="包标识" required>
          <el-input
            v-model="form.code"
            :disabled="Boolean(editing)"
            maxlength="64"
            placeholder="例如 basic-ops（小写字母、数字、连字符）"
          />
        </el-form-item>
        <el-form-item label="包名" required>
          <el-input v-model="form.name" maxlength="128" placeholder="例如 基础运维" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="form.description" maxlength="500" placeholder="这包工具适合什么场景" />
        </el-form-item>
        <el-form-item label="包含工具">
          <ToolPicker
            v-model="form.toolCodes"
            :tools="tools"
            :show-bundles="false"
            allow-group-select
          />
          <div class="hint">
            只允许选启用中的工具；已停用的会在「平台已停用」里单独列出，保存前需移除。
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <FunctionsPanel v-if="tab === 'functions'" />
  </div>
</template>

<style scoped>
.page {
  padding: var(--space-lg) var(--space-xl);
}

/* ── 顶部读数 ─────────────────────────────────────────────────────────── */
.stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-sm);
  margin-top: var(--space-md);
}
.stat {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--space-sm) var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
}
.stat-value {
  font-size: var(--text-xl);
  font-weight: 600;
  line-height: 1.2;
  color: var(--color-ink);
  font-variant-numeric: tabular-nums;
}
.stat-label {
  font-size: var(--text-2xs);
  color: var(--color-muted);
}

/* ── 工具 / 工具包切换 ────────────────────────────────────────────────── */
.segmented {
  display: inline-flex;
  gap: 2px;
  padding: 2px;
  margin-top: var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-sunken);
}
.seg {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 12px;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--color-muted);
  font-size: var(--text-xs);
  cursor: pointer;
}
.seg:hover {
  color: var(--color-ink);
}
.seg.active {
  background: var(--color-surface);
  color: var(--color-ink);
  box-shadow: var(--shadow-whisper);
}
.seg-count {
  padding: 0 6px;
  border-radius: 999px;
  background: var(--color-sunken);
  color: var(--color-faint);
  font-size: var(--text-2xs);
  font-variant-numeric: tabular-nums;
}
.seg.active .seg-count {
  background: var(--color-accent-soft, var(--color-sunken));
  color: var(--color-accent);
}

/* ── 面板 ─────────────────────────────────────────────────────────────── */
.panel {
  margin-top: var(--space-sm);
  padding: var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
}
.panel-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-xs);
  margin-bottom: var(--space-sm);
}
.bar-search {
  flex: 1;
  min-width: 220px;
  max-width: 420px;
}
.bar-status {
  width: 120px;
  flex: none;
}
.bar-hint {
  margin-left: auto;
}

.tools-body {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-md);
}
.tools-body.has-rail {
  grid-template-columns: minmax(0, 1fr) minmax(0, 8fr);
}
.rail {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: 56vh;
  overflow: auto;
  padding-right: 4px;
}
.rail-item {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 6px 8px;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--color-muted);
  font-size: var(--text-xs);
  text-align: left;
  cursor: pointer;
}
.rail-item:hover {
  background: var(--color-hover, var(--color-sunken));
  color: var(--color-ink);
}
.rail-item.active {
  background: var(--color-accent-soft, var(--color-sunken));
  color: var(--color-accent);
  font-weight: 600;
}
.rail-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rail-count {
  flex: none;
  color: var(--color-faint);
  font-variant-numeric: tabular-nums;
}

.table-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-xs);
  margin-top: var(--space-2xs);
  min-height: 24px;
}

/* ── 工具包卡片 ───────────────────────────────────────────────────────── */
.bundle-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: var(--space-sm);
}
.bundle-card {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  padding: var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
}
.bundle-hd {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-sm);
}
.bundle-title {
  min-width: 0;
}
.bundle-title h3 {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}
.bundle-actions {
  display: flex;
  flex: none;
  gap: 2px;
}
.bundle-desc {
  min-height: 2.6em;
  margin: 0;
  font-size: var(--text-2xs);
  line-height: 1.6;
  color: var(--color-muted);
}
.bundle-ft {
  display: flex;
  justify-content: space-between;
  gap: var(--space-xs);
  margin-top: auto;
  padding-top: var(--space-xs);
  border-top: 1px dashed var(--color-rule);
}
.refs {
  font-size: var(--text-2xs);
  color: var(--color-muted);
}

/* ── 共用小件 ─────────────────────────────────────────────────────────── */
.hint {
  font-size: var(--text-2xs);
  color: var(--color-muted);
  line-height: 1.5;
}
.tool-name {
  font-size: var(--text-xs);
  color: var(--color-ink);
}
.tool-code {
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  color: var(--color-faint);
}
.chips {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 4px;
}
.chip {
  padding: 1px 6px;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-sunken);
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.chip.more {
  cursor: help;
  color: var(--color-accent);
  border-color: var(--color-accent-soft, var(--color-rule));
}
.empty-hint {
  padding: var(--space-md) 0;
  text-align: center;
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.footnote {
  margin: var(--space-sm) 0 0;
  font-size: var(--text-2xs);
  color: var(--color-muted);
  line-height: 1.6;
}

@media (max-width: 1100px) {
  .bundle-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 900px) {
  .stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .tools-body.has-rail {
    grid-template-columns: minmax(0, 1fr);
  }
  .rail {
    flex-direction: row;
    max-height: none;
    overflow-x: auto;
    padding-right: 0;
    padding-bottom: 4px;
  }
  .rail-item {
    flex: none;
    width: auto;
  }
  .bar-hint {
    margin-left: 0;
  }
}
</style>
