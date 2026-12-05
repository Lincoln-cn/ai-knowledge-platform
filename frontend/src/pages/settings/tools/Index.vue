<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageHeader from '@/components/PageHeader.vue'
import ToolPicker from '@/components/ToolPicker.vue'
import { useSessionStore } from '@/stores/session'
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
const loading = ref(false)
const saving = ref(false)

const dialogVisible = ref(false)
const editing = ref<ToolBundle | null>(null)
const form = ref({ code: '', name: '', description: '', toolCodes: [] as string[] })

// 工具到 200+ 时的浏览器端收口：搜索 + 状态筛选 + 分页。数据仍一次拉全量
//（200 条约 20–30 KB，接口层不是瓶颈），这里的筛选不会产生额外请求。
const TOOL_PAGE_SIZE = 50
const toolKeyword = ref('')
const toolStatus = ref<'all' | 'enabled' | 'disabled'>('all')
const toolPage = ref(1)
const bundleKeyword = ref('')

const enabledToolCount = computed(() => tools.value.filter((t) => t.enabled).length)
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
const pagedTools = computed(() => {
  const start = (toolPage.value - 1) * TOOL_PAGE_SIZE
  return filteredTools.value.slice(start, start + TOOL_PAGE_SIZE)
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

watch([toolKeyword, toolStatus], () => {
  toolPage.value = 1
})
watch(
  () => filteredTools.value.length,
  (n) => {
    const maxPage = Math.max(1, Math.ceil(n / TOOL_PAGE_SIZE))
    if (toolPage.value > maxPage) toolPage.value = maxPage
  }
)

const load = async () => {
  loading.value = true
  try {
    const [t, b] = await Promise.all([listRegisteredTools(), listToolBundles()])
    tools.value = t ?? []
    bundles.value = b ?? []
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
      subtitle="工具是能被模型调用的动作；包是把几件工具打成一捆，应用或角色提示词里一次选包"
    />

    <div class="grid">
      <section class="panel">
        <header class="panel-hd">
          <div>
            <h2>工具</h2>
            <span class="hint">共 {{ tools.length }} 件 · 启用 {{ enabledToolCount }} 件；停用即时生效，不用重启</span>
          </div>
        </header>
        <div class="toolbar">
          <el-input
            v-model="toolKeyword"
            clearable
            placeholder="搜索工具名 / 标识 / 说明"
            class="toolbar-search"
          />
          <el-select v-model="toolStatus" class="toolbar-status">
            <el-option label="全部状态" value="all" />
            <el-option label="已启用" value="enabled" />
            <el-option label="已停用" value="disabled" />
          </el-select>
        </div>
        <el-table v-loading="loading" :data="pagedTools" row-key="code" size="small">
          <el-table-column prop="name" label="工具" width="150">
            <template #default="{ row }">
              <div class="tool-name">{{ row.name }}</div>
              <div class="tool-code">{{ row.code }}</div>
            </template>
          </el-table-column>
          <el-table-column prop="description" label="说明" min-width="220" show-overflow-tooltip />
          <el-table-column label="状态" width="90" align="center">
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
              {{ toolKeyword || toolStatus !== 'all' ? '没有匹配的工具' : '还没有登记任何工具；等执行器注册后这里会出现。' }}
            </div>
          </template>
        </el-table>
        <div class="table-foot">
          <span class="hint">显示 {{ pagedTools.length }} / {{ filteredTools.length }} 件</span>
          <el-pagination
            v-if="filteredTools.length > TOOL_PAGE_SIZE"
            v-model:current-page="toolPage"
            :page-size="TOOL_PAGE_SIZE"
            :total="filteredTools.length"
            layout="prev, pager, next"
            small
            background
          />
        </div>
      </section>

      <section class="panel">
        <header class="panel-hd">
          <h2>工具包</h2>
          <el-button v-if="canManage" type="primary" size="small" @click="openCreate">
            新建工具包
          </el-button>
        </header>
        <div class="toolbar">
          <el-input
            v-model="bundleKeyword"
            clearable
            placeholder="搜索包名 / 标识 / 说明"
            class="toolbar-search"
          />
          <span class="hint">共 {{ filteredBundles.length }} 个包</span>
        </div>
        <el-table v-loading="loading" :data="filteredBundles" row-key="id" size="small">
          <el-table-column prop="name" label="包" width="160">
            <template #default="{ row }">
              <div class="tool-name">{{ row.name }}</div>
              <div class="tool-code">{{ row.code }}</div>
            </template>
          </el-table-column>
          <el-table-column label="包含工具" min-width="200">
            <template #default="{ row }">
              <span v-if="row.toolCodes.length === 0" class="hint">（空包）</span>
              <span v-else class="chips">
                <span v-for="code in bundlePreview(row)" :key="code" class="chip">{{ toolName(code) }}</span>
                <el-tooltip
                  v-if="row.toolCodes.length > 6"
                  :content="bundleTooltip(row)"
                  placement="top"
                >
                  <span class="chip more">+{{ row.toolCodes.length - 6 }}</span>
                </el-tooltip>
              </span>
            </template>
          </el-table-column>
          <el-table-column prop="description" label="说明" min-width="160" show-overflow-tooltip />
          <el-table-column label="引用" width="130" align="center">
            <template #default="{ row }">
              {{ row.refCount }} 应用 / {{ row.promptRefCount ?? 0 }} 提示词
            </template>
          </el-table-column>
          <el-table-column v-if="canManage" label="操作" width="110" align="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="remove(row)">删除</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <div class="empty-hint">
              {{ bundleKeyword ? '没有匹配的工具包' : '还没有工具包；可以把常用的几件工具打成一包，应用里一次勾选。' }}
            </div>
          </template>
        </el-table>
        <p class="footnote">
          包只是编辑期的便利：应用或角色提示词选包后，包内工具会在保存时展开成单个工具名；删包不影响已引用它的应用或提示词。
        </p>
      </section>
    </div>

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
  </div>
</template>

<style scoped>
.page {
  padding: var(--space-lg) var(--space-xl);
}
.grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-md);
  margin-top: var(--space-md);
}
@media (max-width: 1100px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
.panel {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
  padding: var(--space-md);
}
.panel-hd {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-sm);
  margin-bottom: var(--space-sm);
}
.panel-hd h2 {
  margin: 0;
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}
.hint {
  font-size: var(--text-2xs);
  color: var(--color-muted);
  line-height: 1.5;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  margin-bottom: var(--space-2xs);
}
.toolbar-search {
  flex: 1;
  min-width: 0;
}
.toolbar-status {
  width: 110px;
  flex: none;
}
.table-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-xs);
  margin-top: var(--space-2xs);
  min-height: 24px;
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
</style>
