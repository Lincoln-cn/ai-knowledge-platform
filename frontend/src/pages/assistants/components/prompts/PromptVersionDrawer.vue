<script setup lang="ts">
/**
 * 提示词的历史版本抽屉（`ROADMAP §11.62`）。
 *
 * 使用者视角重做（2026-11-30，用户反馈「历史太难用」）。要回答的问题按重要性排：
 * ① 现在这版是什么、什么时候改的？② 这次改了什么？③ 想回到哪一版？
 *
 * 所以布局是「左：当前版 + 时间线；右：选中版 ⇄ 对比对象」。
 * 对比对象默认是当前版，也可以换成另一个历史版 —— 两个历史版互比是常见需求
 * （"我记得上周那版更好，是哪一版"），原版只能比"某一版 → 当前"。
 *
 * 回滚放在底部操作栏，不与 compare 混排：它是"越改越糟"时的退路，不是主路径。
 */
import { computed, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { promptsApi } from '@/api'
import type {
  PromptConfigVersionDetail,
  PromptConfigVersionSummary
} from '@/api/prompts'
import { diffInline, diffLines, type DiffLine, type InlineSegment } from './diff'

/** 当前版的元信息 —— 只比正文看不到名称/类别/描述的改动 */
interface CurrentMeta {
  roleName: string
  typeId: string
  description: string
}

const props = withDefaults(
  defineProps<{
    /** 当前（最新）正文 —— 默认的对比对象。 */
    currentText: string
    /** 当前名称，显示在标题里。 */
    currentName?: string
    /** 当前元信息；不传就只比正文（旧调用方不受影响）。 */
    currentMeta?: CurrentMeta | null
    /** 类别字典，id → 名称；不传就显示「未命名类别」。 */
    types?: { id: string; typeName: string }[]
  }>(),
  { currentName: '', currentMeta: null, types: () => [] }
)

const emit = defineEmits<{ (e: 'restored'): void }>()

const visible = ref(false)
const configId = ref<string | null>(null)
const list = ref<PromptConfigVersionSummary[]>([])
const loading = ref(false)
const error = ref<string | null>(null)

/** 左侧选中：null = 看当前版全文；数字 = 看这一版与对比对象的差异 */
const selectedNo = ref<number | null>(null)
const detail = ref<PromptConfigVersionDetail | null>(null)
const detailLoading = ref(false)

/**
 * 对比对象：`current` 或某个历史版号。
 * 用字符串是因为 el-select 的空值语义不清楚（null 会被当成"没选"），
 * 而这里 null 是一个有意义的选项（当前版）。
 */
const baseKey = ref<string>('current')
const baseDetail = ref<PromptConfigVersionDetail | null>(null)

const onlyChanged = ref(true)

/** 当前版的版本号：历史里最大的号 + 1（回滚会生成新版本，所以不能用 list.length） */
const nextNo = computed(() => (list.value.length > 0 ? list.value[0].versionNo + 1 : 1))

const currentPreview = computed(() => {
  const text = props.currentText
  return text.length > 60 ? `${text.slice(0, 60)}…` : text
})

const baseNo = computed<number | null>(() =>
  baseKey.value === 'current' ? null : Number(baseKey.value)
)

const baseText = computed(() => {
  if (baseNo.value == null) {
    return props.currentText
  }
  return baseDetail.value?.callWord ?? ''
})

const baseMeta = computed<CurrentMeta | null>(() => {
  if (!props.currentMeta || !detail.value) {
    return null
  }
  if (baseNo.value == null) {
    return props.currentMeta
  }
  const b = baseDetail.value
  return b ? { roleName: b.roleName, typeId: b.typeId, description: b.description } : null
})

const rows = computed<DiffLine[]>(() => {
  if (!detail.value) {
    return []
  }
  return diffLines(detail.value.callWord, baseText.value)
})

const addedCount = computed(() => rows.value.filter((r) => r.kind === 'added').length)
const removedCount = computed(() => rows.value.filter((r) => r.kind === 'removed').length)
const changedCount = computed(() => addedCount.value + removedCount.value)
const charDelta = computed(() => baseText.value.length - (detail.value?.callWord.length ?? 0))

/** 元信息的逐字段变化（选中版 → 对比对象）。类别 id 映射成名字。 */
const metaChanges = computed<{ label: string; from: string; to: string }[]>(() => {
  const m = baseMeta.value
  const d = detail.value
  if (!m || !d) {
    return []
  }
  const out: { label: string; from: string; to: string }[] = []
  if (d.roleName !== m.roleName) {
    out.push({ label: '名称', from: d.roleName, to: m.roleName })
  }
  if (d.typeId !== m.typeId) {
    out.push({ label: '类别', from: typeNameOf(d.typeId), to: typeNameOf(m.typeId) })
  }
  if (d.description !== m.description) {
    out.push({ label: '描述', from: d.description, to: m.description })
  }
  return out
})

/** 上下文折叠：改动行前后各留 2 行，中间连续未改动的合成一条"… N 行未改动" */
type GapRow = { kind: 'gap'; text: string }
/** 行内差异：一行被替换时，不只标"整行删除/整行新增"，而是把改动片段单独着色。 */
interface InlineRow {
  kind: 'inline'
  before: string
  after: string
  segments: InlineSegment[]
}
type RenderRow = DiffLine | GapRow | InlineRow

/**
 * 行级 diff 之上再做一次"1 删 1 增"配对。
 *
 * 提示词正文一般是一整段、没有换行 ⇒ 行级 diff 只能给出"整段删 + 整段增"，
 * 改动几个字也会被画成整段红绿。把这种一对一替换合成一行做字符级 diff，
 * 界面上只有真正变的几个字着色。多行块替换仍然按行显示 —— 那种场景行级更清楚。
 */
const renderRows = computed<RenderRow[]>(() => {
  const all = rows.value
  const out: RenderRow[] = []
  let i = 0
  while (i < all.length) {
    const cur = all[i]
    if (cur.kind === 'same') {
      out.push(cur)
      i += 1
      continue
    }
    let j = i
    while (j < all.length && all[j].kind !== 'same') {
      j += 1
    }
    const block = all.slice(i, j)
    const removed = block.filter((r) => r.kind === 'removed')
    const added = block.filter((r) => r.kind === 'added')
    if (removed.length === 1 && added.length === 1) {
      out.push({
        kind: 'inline',
        before: removed[0].text,
        after: added[0].text,
        segments: diffInline(removed[0].text, added[0].text),
      })
    } else {
      out.push(...block)
    }
    i = j
  }
  return out
})

const displayRows = computed<RenderRow[]>(() => {
  if (!onlyChanged.value) {
    return renderRows.value
  }
  const all = renderRows.value
  const keep = new Set<number>()
  all.forEach((r, i) => {
    if (r.kind !== 'same') {
      for (let j = Math.max(0, i - 2); j <= Math.min(all.length - 1, i + 2); j += 1) {
        keep.add(j)
      }
    }
  })
  const out: RenderRow[] = []
  let i = 0
  while (i < all.length) {
    if (keep.has(i)) {
      out.push(all[i])
      i += 1
      continue
    }
    let j = i
    while (j < all.length && !keep.has(j)) {
      j += 1
    }
    out.push({ kind: 'gap', text: `${j - i} 行未改动` })
    i = j
  }
  return out
})

async function open(id: string, name?: string) {
  configId.value = id
  visible.value = true
  list.value = []
  detail.value = null
  baseDetail.value = null
  selectedNo.value = null
  baseKey.value = 'current'
  onlyChanged.value = true
  error.value = null
  loading.value = true
  try {
    list.value = await promptsApi.listPromptConfigVersions(id)
    // 默认看"最近一次改动"：历史是新的在前，第一条就是刚被换下来的那一版。
    if (list.value.length > 0) {
      await select(list.value[0].versionNo)
    }
  } catch (e) {
    error.value = errText(e)
  } finally {
    loading.value = false
  }
  void name
}

/** 看当前版全文（不做 diff） */
function viewCurrent() {
  selectedNo.value = null
}

async function select(versionNo: number) {
  if (!configId.value) {
    return
  }
  selectedNo.value = versionNo
  detailLoading.value = true
  try {
    detail.value = await promptsApi.getPromptConfigVersion(configId.value, versionNo)
    // 对比对象不能是它自己
    if (baseKey.value !== 'current' && Number(baseKey.value) === versionNo) {
      baseKey.value = 'current'
      baseDetail.value = null
    }
  } catch (e) {
    detail.value = null
    ElMessage.error(errText(e))
  } finally {
    detailLoading.value = false
  }
}

async function selectBase(key: string) {
  baseKey.value = key
  if (key === 'current') {
    baseDetail.value = null
    return
  }
  if (!configId.value) {
    return
  }
  try {
    baseDetail.value = await promptsApi.getPromptConfigVersion(configId.value, Number(key))
  } catch (e) {
    baseDetail.value = null
    ElMessage.error(errText(e))
  }
}

async function restore() {
  if (!configId.value || selectedNo.value == null) {
    return
  }
  const no = selectedNo.value
  try {
    await ElMessageBox.confirm(
      `把「v${no}」的正文写回成当前版本。历史不会丢 —— 这会生成一个新版本，v${no} 仍然留在列表里。`,
      '回滚到这个版本',
      { confirmButtonText: '回滚', cancelButtonText: '取消', type: 'warning' }
    )
  } catch {
    return
  }
  try {
    await promptsApi.restorePromptConfigVersion(configId.value, no)
    ElMessage.success(`已用 v${no} 的内容生成新版本`)
    visible.value = false
    emit('restored')
  } catch (e) {
    ElMessage.error(errText(e))
  }
}

function typeNameOf(id: string): string {
  return props.types.find((t) => t.id === id)?.typeName ?? '未命名类别'
}

function errText(e: unknown): string {
  const anyError = e as { response?: { data?: { message?: string } }; message?: string }
  return anyError?.response?.data?.message || anyError?.message || '读取失败'
}

function fmtTime(iso: string): string {
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) {
    return iso
  }
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

defineExpose({ open })
</script>

<template>
  <el-drawer v-model="visible" :size="760" :with-header="true" title="版本历史">
    <template #header>
      <div class="vh-head">
        <span class="vh-title">版本历史</span>
        <span v-if="currentName" class="vh-name micro muted ellipsis">{{ currentName }}</span>
        <span v-if="!loading && !error" class="micro muted vh-count">
          {{ list.length > 0 ? `共 ${list.length} 个历史版本` : '还没有历史版本' }}
        </span>
      </div>
    </template>

    <div v-if="error" class="notice err">{{ error }}</div>
    <div v-else-if="loading" class="state muted">正在读取版本…</div>
    <div v-else-if="list.length === 0" class="state">
      <div class="state-title">还没有历史版本</div>
      <div class="micro muted">
        改一次之后，改之前的那一版会出现在这里 —— 现在这条提示词只有建出来时的样子。
      </div>
    </div>

    <div v-else class="vh-body">
      <!-- 左：当前 + 时间线 -->
      <aside class="vh-list">
        <button
          class="vh-item vh-current"
          :class="{ on: selectedNo === null }"
          type="button"
          @click="viewCurrent"
        >
          <span class="vh-no">当前</span>
          <span class="vh-meta micro muted">v{{ nextNo }} · {{ currentText.length }} 字</span>
          <span class="vh-preview micro">{{ currentPreview }}</span>
        </button>

        <div class="vh-list-title micro muted">历史版本</div>
        <button
          v-for="v in list"
          :key="v.versionNo"
          class="vh-item"
          :class="{ on: selectedNo === v.versionNo }"
          type="button"
          @click="select(v.versionNo)"
        >
          <span class="vh-no num">v{{ v.versionNo }}</span>
          <span class="vh-meta micro muted">{{ fmtTime(v.savedAt) }}</span>
          <span class="vh-preview micro">{{ v.preview }}</span>
        </button>
      </aside>

      <!-- 右：当前全文 / 两版对比 -->
      <section class="vh-main">
        <template v-if="selectedNo === null">
          <header class="vh-compare-hd">
            <span class="vh-compare-title">当前版本 · 全文</span>
          </header>
          <div class="vh-plain">{{ currentText || '（正文为空）' }}</div>
          <div class="micro muted vh-foot">左侧选一个历史版本，就能看到它和当前版差在哪。</div>
        </template>

        <template v-else>
          <header class="vh-compare-hd">
            <div class="vh-compare-title">
              v{{ selectedNo }}
              <span class="muted vh-vs">对比</span>
              <el-select
                v-model="baseKey"
                size="small"
                class="vh-base-select"
                @change="selectBase"
              >
                <el-option value="current" :label="`当前（v${nextNo}）`" />
                <el-option
                  v-for="v in list.filter((x) => x.versionNo !== selectedNo)"
                  :key="v.versionNo"
                  :value="String(v.versionNo)"
                  :label="`v${v.versionNo}`"
                />
              </el-select>
            </div>
            <div class="vh-stats micro">
              <span class="add">+{{ addedCount }}</span>
              <span class="del">−{{ removedCount }}</span>
              <span class="muted"
                >{{ charDelta >= 0 ? '+' : '' }}{{ charDelta }} 字 ·
                {{ baseText.length }} 字</span
              >
            </div>
          </header>

          <div class="vh-toolbar">
            <el-switch v-model="onlyChanged" size="small" />
            <span class="micro muted">只看改动（未改动的段落折叠成一行）</span>
          </div>

          <div v-if="metaChanges.length" class="vh-meta-changes">
            <div class="micro muted vh-meta-hd">除了正文，元信息也改了</div>
            <div v-for="m in metaChanges" :key="m.label" class="vh-meta-row">
              <span class="vh-meta-label micro">{{ m.label }}</span>
              <span class="vh-meta-from">{{ m.from || '（空）' }}</span>
              <span class="muted">→</span>
              <span class="vh-meta-to">{{ m.to || '（空）' }}</span>
            </div>
          </div>

          <div v-if="detailLoading" class="state muted">正在读取内容…</div>
          <div v-else-if="changedCount === 0" class="state muted vh-same">
            这一版和对比对象完全一样。
          </div>
          <div v-else class="vh-lines">
            <template v-for="(row, i) in displayRows" :key="i">
              <div v-if="row.kind === 'gap'" class="vh-gap">{{ row.text }}</div>
              <div v-else-if="row.kind === 'inline'" class="vh-line inline">
                <span class="vh-mark">~</span>
                <span class="vh-text">
                  <template v-for="(seg, j) in row.segments" :key="j">
                    <span v-if="seg.kind === 'same'">{{ seg.text }}</span>
                    <span v-else-if="seg.kind === 'added'" class="seg-add">{{ seg.text }}</span>
                    <span v-else class="seg-del">{{ seg.text }}</span>
                  </template>
                </span>
              </div>
              <div v-else class="vh-line" :class="row.kind">
                <span class="vh-mark">{{
                  row.kind === 'added' ? '+' : row.kind === 'removed' ? '−' : ' '
                }}</span>
                <span class="vh-text">{{ row.text || ' ' }}</span>
              </div>
            </template>
          </div>

          <footer class="vh-actions">
            <span class="micro muted">回滚不会删历史 —— 会把这一版写成一个新版本。</span>
            <el-button type="primary" plain size="small" @click="restore">
              回滚到 v{{ selectedNo }}
            </el-button>
          </footer>
        </template>
      </section>
    </div>
  </el-drawer>
</template>

<style scoped>
.vh-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-sm);
  min-width: 0;
}

.vh-title {
  font-size: var(--text-md);
  font-weight: 600;
  letter-spacing: 0;
  color: var(--color-ink);
}

.vh-name {
  min-width: 0;
}

.vh-count {
  margin-left: auto;
}

.state {
  padding: var(--space-lg) 0;
}

.state-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
  margin-bottom: var(--space-2xs);
}

.vh-body {
  display: grid;
  /* 左列表 : 右内容 = 2 : 3。比例栅格两端都跟着容器走（`#42`）。 */
  grid-template-columns: minmax(0, 2fr) minmax(0, 3fr);
  gap: var(--space-md);
  min-height: 0;
}

.vh-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  border-right: 1px solid var(--color-rule);
  padding-right: var(--space-sm);
  max-height: 66vh;
  overflow-y: auto;
}

.vh-list-title {
  padding: var(--space-2xs) 0 0;
}

.vh-item {
  display: grid;
  grid-template-columns: auto 1fr;
  gap: var(--space-3xs) var(--space-2xs);
  text-align: left;
  border: 1px solid var(--color-rule);
  background: var(--color-surface);
  border-radius: var(--radius-sm);
  padding: var(--space-2xs) var(--space-xs);
  cursor: pointer;
  font: inherit;
}

.vh-item:hover {
  border-color: var(--color-accent-line);
}

.vh-item.on {
  border-color: var(--color-accent-line);
  background: var(--color-accent-soft);
}

.vh-current {
  border-style: dashed;
}

.vh-no {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}

.vh-meta {
  text-align: right;
}

.vh-preview {
  grid-column: 1 / -1;
  color: var(--color-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vh-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: var(--space-xs);
}

.vh-compare-hd {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  flex-wrap: wrap;
  padding-bottom: var(--space-xs);
  border-bottom: 1px solid var(--color-rule);
}

.vh-compare-title {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}

.vh-vs {
  font-weight: 400;
}

.vh-base-select {
  width: 132px;
}

.vh-stats {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
}

.vh-stats .add {
  color: var(--color-ok);
}

.vh-stats .del {
  color: var(--color-danger);
}

.vh-toolbar {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
}

.vh-meta-changes {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  padding: var(--space-2xs) var(--space-xs);
  background: var(--color-surface);
}

.vh-meta-hd {
  padding-bottom: var(--space-3xs);
}

.vh-meta-row {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr) auto minmax(0, 1fr);
  gap: var(--space-2xs);
  align-items: baseline;
  font-size: var(--text-sm);
  padding: 2px 0;
}

.vh-meta-label {
  color: var(--color-muted);
}

.vh-meta-from,
.vh-meta-to {
  white-space: pre-wrap;
  word-break: break-word;
}

.vh-meta-to {
  color: var(--color-ink);
}

.vh-plain {
  flex: 1;
  overflow-y: auto;
  max-height: 60vh;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  padding: var(--space-xs);
  font-size: var(--text-sm);
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.vh-lines {
  flex: 1;
  overflow-y: auto;
  max-height: 52vh;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
}

.vh-line {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: var(--space-2xs);
  padding: 2px var(--space-xs);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.vh-gap {
  padding: 2px var(--space-xs);
  font-size: var(--text-sm);
  color: var(--color-muted);
  text-align: center;
  background: var(--color-surface);
  border-top: 1px dashed var(--color-rule);
  border-bottom: 1px dashed var(--color-rule);
}

.vh-mark {
  color: var(--color-muted);
  text-align: center;
  user-select: none;
}

.vh-text {
  white-space: pre-wrap;
  word-break: break-word;
}

.vh-line.added {
  background: color-mix(in oklch, var(--color-ok) 12%, transparent);
}

.vh-line.added .vh-mark {
  color: var(--color-ok);
}

.vh-line.removed {
  background: color-mix(in oklch, var(--color-danger) 10%, transparent);
}

.vh-line.removed .vh-text {
  text-decoration: line-through;
  color: var(--color-muted);
}

.vh-line.removed .vh-mark {
  color: var(--color-danger);
}

/* 行内差异：整行是"改过的同一段"，只有片段着色，其余保持正文色。 */
.vh-line.inline {
  background: var(--color-surface);
}

.vh-line.inline .vh-mark {
  color: var(--color-muted);
}

.seg-add {
  background: color-mix(in oklch, var(--color-ok) 18%, transparent);
  border-radius: 2px;
}

.seg-del {
  background: color-mix(in oklch, var(--color-danger) 14%, transparent);
  text-decoration: line-through;
  border-radius: 2px;
}

.vh-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  padding-top: var(--space-xs);
  border-top: 1px solid var(--color-rule);
}

.vh-same {
  padding: var(--space-md) 0;
}

.vh-foot {
  padding-top: var(--space-2xs);
}
</style>
