<template>
  <div class="tool-picker" :class="{ 'is-disabled': disabled }">
    <div class="picker-summary">
      <span class="summary-count">
        已选 <strong>{{ effectiveList.length }}</strong> 件
        <span v-if="bundleCodes.size" class="muted">（{{ bundleCodes.size }} 件由工具包带入）</span>
      </span>
      <el-button
        v-if="effectiveList.length && !disabled"
        link
        type="primary"
        size="small"
        @click="clearAll"
      >清空</el-button>
    </div>

    <div v-if="effectiveList.length" class="selected-chips">
      <el-tag
        v-for="t in visibleSelected"
        :key="t.code"
        size="small"
        :type="t.enabled ? 'info' : 'warning'"
        effect="plain"
        :closable="!disabled"
        disable-transitions
        @close="setChecked(t.code, false)"
      >{{ t.name }}<span v-if="!t.enabled">（停用）</span></el-tag>
      <button
        v-if="effectiveList.length > selectedLimit"
        type="button"
        class="more-link"
        @click="selectedExpanded = !selectedExpanded"
      >{{ selectedExpanded ? '收起' : `还有 ${effectiveList.length - selectedLimit} 件` }}</button>
    </div>

    <div v-if="showBundles && bundles.length" class="bundle-row">
      <el-select
        :model-value="selectedBundleIds"
        multiple
        filterable
        collapse-tags
        collapse-tags-tooltip
        :disabled="disabled"
        placeholder="选工具包 = 一次带入包内工具"
        class="bundle-select"
        @update:model-value="(v: string[]) => toggleBundles(v)"
      >
        <el-option
          v-for="b in bundles"
          :key="b.id"
          :label="`${b.name}（${b.toolCodes.length} 件）`"
          :value="b.id"
        />
      </el-select>
      <span class="micro muted">包只影响这次挑选，保存时仍展开成单个工具名；单件取消会把该包展开成单个工具</span>
    </div>

    <el-input
      v-model="keyword"
      clearable
      placeholder="搜索工具名 / 标识 / 说明"
      class="picker-search"
    />

    <div v-if="disabledSelected.length" class="warn-row">
      <template v-if="disabledFromBundle.length">
        所选工具包里有 {{ disabledFromBundle.length }} 件平台已停用（{{
          disabledFromBundle.map((t) => t.name).join('、')
        }}），保存会被拒绝：请让管理员从工具包里移除，或取消选包。
      </template>
      <template v-if="disabledDirect.length">
        已选里有 {{ disabledDirect.length }} 件平台已停用；保存会被拒绝。
        <el-button link type="warning" size="small" @click="removeDisabled">移除</el-button>
      </template>
    </div>

    <div v-if="visibleGroups.length" class="groups">
      <section v-for="g in visibleGroups" :key="g.key" class="group">
        <button type="button" class="group-head" @click="toggleGroup(g.key)">
          <span class="caret">{{ isOpen(g.key) ? '▾' : '▸' }}</span>
          <span class="group-name">{{ g.label }}</span>
          <span class="group-count">{{ g.selectedCount }}/{{ g.items.length }}</span>
        </button>
        <button
          v-if="allowGroupSelect && isOpen(g.key)"
          type="button"
          class="group-select"
          @click="toggleGroupAll(g)"
        >{{ g.selectedCount === g.items.length ? '取消本组' : '全选本组' }}</button>
        <div v-if="isOpen(g.key)" class="group-body">
          <label
            v-for="t in shownItems(g)"
            :key="t.code"
            class="tool-row"
            :class="{ 'is-off': !t.enabled }"
          >
            <el-checkbox
              :model-value="isChecked(t.code)"
              :disabled="disabled || (!t.enabled && !isChecked(t.code))"
              @change="(v: boolean | string | number) => setChecked(t.code, Boolean(v))"
            />
            <span class="tool-main">
              <span class="tool-name">{{ t.name }}</span>
              <code class="tool-code">{{ t.code }}</code>
            </span>
            <span v-if="bundleCovered(t.code)" class="row-tag">包带入</span>
            <span v-if="!t.enabled" class="row-tag warn">已停用</span>
          </label>
          <button
            v-if="g.items.length > limitFor(g.key)"
            type="button"
            class="more-link group-more"
            @click="showMore(g.key)"
          >还有 {{ g.items.length - limitFor(g.key) }} 件，显示更多</button>
        </div>
      </section>
    </div>
    <div v-else class="empty-hint">
      {{ keyword.trim() ? '没有匹配的工具' : emptyText }}
    </div>

    <section v-if="visibleDisabled.length" class="group disabled-group">
      <button type="button" class="group-head" @click="disabledOpen = !disabledOpen">
        <span class="caret">{{ disabledOpen ? '▾' : '▸' }}</span>
        <span class="group-name">平台已停用</span>
        <span class="group-count">{{ disabledSelected.length }}/{{ visibleDisabled.length }}</span>
      </button>
      <div v-if="disabledOpen" class="group-body">
        <label v-for="t in visibleDisabled" :key="t.code" class="tool-row is-off">
          <el-checkbox
            :model-value="isChecked(t.code)"
            :disabled="disabled || !isChecked(t.code)"
            @change="(v: boolean | string | number) => setChecked(t.code, Boolean(v))"
          />
          <span class="tool-main">
            <span class="tool-name">{{ t.name }}</span>
            <code class="tool-code">{{ t.code }}</code>
          </span>
          <span class="row-tag warn">已停用</span>
        </label>
        <p class="micro muted disabled-note">停用的工具不能再新绑定；已绑的可以从这里移除。</p>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import type { ToolBundle } from '@/api/tools'

/** 只依赖挑选器实际用到的字段：应用侧返回的 AssistantToolItem 没有 id，不该为了复用再造一个。 */
export interface PickableTool {
  code: string
  name: string
  description?: string
  enabled: boolean
}

/**
 * 共用工具挑选器（工具库 1.1 的规模化交互）。
 *
 * ★ 工具规模按 200+ 设计：搜索、按 code 命名空间分组、默认折叠、组内分页；
 *   选包与逐个勾选同时可用，`modelValue` 始终是"最终有效的单个工具名"。
 * ★ 包内工具可以单件取消：内部维护 `removedCodes` 例外集，不会误删另一包仍覆盖的工具。
 * ★ 停用工具不允许新绑定（保存也会被后端拒绝）；已绑的显示出来并允许移除。
 */
const props = withDefaults(
  defineProps<{
    tools: PickableTool[]
    bundles?: ToolBundle[]
    /** 最终有效的工具名（应用直接绑定 / 提示词绑定 / 包展开后的集合） */
    modelValue: string[]
    /** 选中的包 id；与 modelValue 成对提交 */
    bundleIds?: string[]
    disabled?: boolean
    showBundles?: boolean
    /** 组头显示"全选本组"：只在编辑工具包时打开，绑定应用时避免一键扩大权限。 */
    allowGroupSelect?: boolean
    emptyText?: string
  }>(),
  {
    bundles: () => [],
    bundleIds: () => [],
    disabled: false,
    showBundles: true,
    allowGroupSelect: false,
    emptyText: '还没有登记任何工具',
  }
)
const emit = defineEmits<{
  'update:modelValue': [codes: string[]]
  'update:bundleIds': [ids: string[]]
}>()

const keyword = ref('')
const selectedBundleIds = ref<string[]>([])
const manualCodes = ref<Set<string>>(new Set())
const removedCodes = ref<Set<string>>(new Set())
const groupLimits = reactive<Record<string, number>>({})
const openGroups = ref<Set<string>>(new Set())
const selectedExpanded = ref(false)
const disabledOpen = ref(false)
const selectedLimit = 20
const groupPageSize = 40

const toolByCode = computed(() => new Map(props.tools.map((t) => [t.code, t])))
const bundleById = computed(() => new Map(props.bundles.map((b) => [b.id, b])))

const coveredCodes = computed(() => coveredBy(selectedBundleIds.value))
const bundleCodes = coveredCodes

const effectiveCodes = computed(() => {
  const codes = new Set(manualCodes.value)
  coveredCodes.value.forEach((code) => codes.add(code))
  removedCodes.value.forEach((code) => codes.delete(code))
  return codes
})

const effectiveList = computed(() => {
  const order = new Map(props.tools.map((t, i) => [t.code, i]))
  return [...effectiveCodes.value]
    .map((code) => toolByCode.value.get(code) ?? { code, name: code, description: '', enabled: true })
    .sort((a, b) => (order.get(a.code) ?? 9999) - (order.get(b.code) ?? 9999))
})

const visibleSelected = computed(() =>
  selectedExpanded.value ? effectiveList.value : effectiveList.value.slice(0, selectedLimit)
)

const filteredTools = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return props.tools
  return props.tools.filter(
    (t) =>
      t.name.toLowerCase().includes(q) ||
      t.code.toLowerCase().includes(q) ||
      (t.description ?? '').toLowerCase().includes(q)
  )
})

const enabledTools = computed(() => filteredTools.value.filter((t) => t.enabled))
const visibleDisabled = computed(() => filteredTools.value.filter((t) => !t.enabled))

const visibleGroups = computed(() => {
  const map = new Map<string, PickableTool[]>()
  for (const t of enabledTools.value) {
    const key = groupKey(t.code)
    const list = map.get(key) ?? []
    list.push(t)
    map.set(key, list)
  }
  const groups = [...map.entries()].map(([key, items]) => ({
    key,
    label: key === '其他' ? '其他' : key,
    items,
    selectedCount: items.filter((t) => effectiveCodes.value.has(t.code)).length,
  }))
  groups.sort((a, b) => (a.key === '其他' ? 1 : b.key === '其他' ? -1 : a.key.localeCompare(b.key)))
  return groups
})

const disabledSelected = computed(() => effectiveList.value.filter((t) => !t.enabled))
const disabledFromBundle = computed(() =>
  disabledSelected.value.filter((t) => coveredCodes.value.has(t.code))
)
const disabledDirect = computed(() =>
  disabledSelected.value.filter((t) => !coveredCodes.value.has(t.code))
)

/** 包内工具可以单件移除：记住被"取消"的例外，避免连带删掉别的包仍覆盖的工具。 */
function coveredBy(ids: string[]): Set<string> {
  const codes = new Set<string>()
  for (const id of ids) {
    for (const code of bundleById.value.get(id)?.toolCodes ?? []) codes.add(code)
  }
  return codes
}

/** 外部值（加载 / 重置 / 保存回填）变化时，把有效集合拆回"手工勾选 + 包 + 例外"。 */
function syncFromProps() {
  selectedBundleIds.value = [...(props.bundleIds ?? [])]
  const covered = coveredBy(selectedBundleIds.value)
  const chosen = new Set(props.modelValue)
  manualCodes.value = new Set([...chosen].filter((code) => !covered.has(code)))
  removedCodes.value = new Set([...covered].filter((code) => !chosen.has(code)))
  openSelectedGroups()
}

/** 打开已有配置时，把"有已选项"的组直接展开；其余组保持折叠，200 件也不会一次铺满。 */
function openSelectedGroups() {
  const next = new Set(openGroups.value)
  for (const g of visibleGroups.value) {
    if (g.selectedCount > 0) next.add(g.key)
  }
  openGroups.value = next
}

watch(visibleGroups, () => openSelectedGroups())

watch(
  () => [props.modelValue, props.bundleIds] as const,
  () => syncFromProps(),
  { immediate: true, deep: true }
)

function emitAll() {
  emit('update:modelValue', [...effectiveCodes.value])
  emit('update:bundleIds', [...selectedBundleIds.value])
}

function isChecked(code: string) {
  return effectiveCodes.value.has(code)
}

function isCovered(code: string) {
  return coveredCodes.value.has(code)
}

function bundleCovered(code: string) {
  return isCovered(code) && !manualCodes.value.has(code)
}

function setChecked(code: string, next: boolean) {
  if (props.disabled) return
  const tool = toolByCode.value.get(code)
  if (!tool) return
  if (next) {
    if (!tool.enabled && !isChecked(code)) return
    removedCodes.value.delete(code)
    manualCodes.value.add(code)
  } else {
    manualCodes.value.delete(code)
    if (isCovered(code)) removedCodes.value.add(code)
    detachPartialBundles()
  }
  emitAll()
}

/**
 * 单件取消后，含这件工具的包不再是"完整选中"。
 * 保留包 id 会让保存时后端按包重新展开、把刚取消的工具又加回来（静默回弹）——
 * 所以把包展开成剩下的单个工具，再丢掉包 id：用户看到的就是最终落库的。
 */
function detachPartialBundles() {
  const kept: string[] = []
  for (const id of selectedBundleIds.value) {
    const codes = bundleById.value.get(id)?.toolCodes ?? []
    if (codes.every((code) => effectiveCodes.value.has(code))) {
      kept.push(id)
    } else {
      for (const code of codes) {
        if (effectiveCodes.value.has(code)) manualCodes.value.add(code)
      }
    }
  }
  selectedBundleIds.value = kept
}

function toggleBundles(next: string[]) {
  if (props.disabled) return
  const before = new Set(selectedBundleIds.value)
  for (const id of next) {
    if (!before.has(id)) {
      for (const code of bundleById.value.get(id)?.toolCodes ?? []) removedCodes.value.delete(code)
    }
  }
  selectedBundleIds.value = [...next]
  emitAll()
}

function removeDisabled() {
  for (const t of disabledDirect.value) {
    manualCodes.value.delete(t.code)
    if (isCovered(t.code)) removedCodes.value.add(t.code)
  }
  detachPartialBundles()
  emitAll()
}

function toggleGroupAll(g: { key: string; items: PickableTool[]; selectedCount: number }) {
  if (props.disabled) return
  const selectAll = g.selectedCount < g.items.length
  for (const t of g.items) {
    if (selectAll) {
      removedCodes.value.delete(t.code)
      manualCodes.value.add(t.code)
    } else {
      manualCodes.value.delete(t.code)
      if (isCovered(t.code)) removedCodes.value.add(t.code)
    }
  }
  if (!selectAll) detachPartialBundles()
  emitAll()
}

function clearAll() {
  if (props.disabled) return
  selectedBundleIds.value = []
  manualCodes.value = new Set()
  removedCodes.value = new Set()
  emitAll()
}

function groupKey(code: string) {
  const prefix = code.split(/[._-]/)[0]
  return prefix || '其他'
}

function isOpen(key: string) {
  if (keyword.value.trim()) return true
  return openGroups.value.has(key)
}

function toggleGroup(key: string) {
  const next = new Set(openGroups.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  openGroups.value = next
}

function limitFor(key: string) {
  return groupLimits[key] ?? groupPageSize
}

function shownItems(g: { key: string; items: PickableTool[] }) {
  return g.items.slice(0, limitFor(g.key))
}

function showMore(key: string) {
  groupLimits[key] = limitFor(key) + groupPageSize
}
</script>

<style scoped>
.tool-picker {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  width: 100%;
  min-width: 0;
}
.tool-picker.is-disabled {
  opacity: 0.75;
}
.picker-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-xs);
}
.summary-count {
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.summary-count strong {
  color: var(--color-ink);
}
.muted {
  color: var(--color-muted);
}
.selected-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
}
.more-link {
  border: 0;
  background: none;
  padding: 0;
  color: var(--color-accent);
  font-size: var(--text-2xs);
  cursor: pointer;
}
.more-link:hover {
  text-decoration: underline;
}
.bundle-row {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  flex-wrap: wrap;
}
.bundle-select {
  flex: 1 1 260px;
  min-width: 220px;
}
.picker-search {
  width: 100%;
}
.warn-row {
  padding: var(--space-2xs) var(--space-xs);
  border: 1px solid var(--color-warn);
  border-radius: var(--radius-sm);
  background: var(--color-warn-soft);
  font-size: var(--text-2xs);
  color: var(--color-ink);
  line-height: 1.5;
}
.groups {
  max-height: 340px;
  overflow: auto;
  border: 1px solid var(--color-rule-2);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
}
.group + .group {
  border-top: 1px solid var(--color-rule-2);
}
.group-head {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  width: 100%;
  padding: 6px var(--space-xs);
  border: 0;
  background: var(--color-sunken);
  cursor: pointer;
  text-align: left;
}
.group-select {
  display: block;
  margin: 0 0 4px var(--space-lg);
  padding: 0;
  border: 0;
  background: none;
  color: var(--color-accent);
  font-size: var(--text-2xs);
  cursor: pointer;
}
.group-select:hover {
  text-decoration: underline;
}
.group-head:hover {
  background: var(--color-hover, var(--color-sunken));
}
.caret {
  width: 12px;
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.group-name {
  flex: 1;
  min-width: 0;
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  color: var(--color-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.group-count {
  font-size: var(--text-2xs);
  color: var(--color-faint);
  font-variant-numeric: tabular-nums;
}
.group-body {
  padding: 2px 0;
}
.tool-row {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  padding: 3px var(--space-xs);
  cursor: pointer;
  line-height: 1.4;
}
.tool-row:hover {
  background: var(--color-sunken);
}
.tool-row.is-off {
  opacity: 0.72;
}
.tool-main {
  display: flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
  flex: 1;
}
.tool-name {
  font-size: var(--text-xs);
  color: var(--color-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tool-code {
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  color: var(--color-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.row-tag {
  flex: none;
  padding: 0 4px;
  border: 1px solid var(--color-rule-2);
  border-radius: var(--radius-sm);
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.row-tag.warn {
  border-color: var(--color-warn);
  color: var(--color-warn);
}
.group-more {
  margin: 2px var(--space-xs) 6px;
}
.disabled-group {
  border: 1px solid var(--color-rule-2);
  border-radius: var(--radius-sm);
}
.disabled-note {
  margin: 0;
  padding: 0 var(--space-xs) 6px;
}
.empty-hint {
  padding: var(--space-sm) 0;
  text-align: center;
  font-size: var(--text-2xs);
  color: var(--color-muted);
}
.micro {
  font-size: var(--text-2xs);
}
</style>
