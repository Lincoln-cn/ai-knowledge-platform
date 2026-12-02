<script setup lang="ts">
/**
 * 提示词评测抽屉（`ROADMAP §11.63`）。
 *
 * 一件事：**同一组问题，用「基线那版」和「你现在这版」各跑一遍，然后由人来评哪个好**。基线可以在设置里选：应用当前生效的那版，或某一版历史。
 *
 * 使用者视角重做（2026-11-30，用户反馈「评测太难用」）。按"人在这里做什么"分成三段：
 * ① 出题（左边，整段常驻）② 生成（右边顶部，可折叠）③ 评分（右边主体）。
 *
 * 五个设计取舍：
 * - 配置区（执行环境 + 草稿）跑完自动收起：评分时它只占地方，需要时一键展开。
 * - 顶部给「已评 x / y」进度与三档分布：20 题评到一半，唯一想知道的是"还剩多少"。
 * - 「未评」过滤 + 「下一道未评」：评分是逐题劳动，不能让人自己找。
 * - 答案超过 6 行折叠：一问一答两列并排，长答案会把其他题挤出屏幕。
 * - 评分按钮做成三档选中态，不再每卡三颗等重按钮。
 *
 * 三条不能丢的口径：
 * - 草稿正文在这里也能改（评测常常发生在"还没保存"的那一版上）。
 * - 必须选执行环境（应用）—— 问题要经过真实检索才有意义。
 * - `winRate` 为 null 显示「还没评」，不显示 0%。
 */
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { assistantsApi, promptsApi } from '@/api'
import PromptAssertionsDialog from './PromptAssertionsDialog.vue'
import type {
  EvalVerdict,
  PromptAssertionResult,
  PromptConfigVersionSummary,
  PromptEvalAnswer,
  PromptEvalItem,
  PromptEvalRun,
  PromptEvalSet
} from '@/api/prompts'

const props = defineProps<{
  /** 当前（已保存）正文 —— 草稿的默认值。基线默认也是这一版，但设置里可以换成历史版本。 */
  currentText: string
  currentName?: string
}>()

const visible = ref(false)
const configId = ref<string | null>(null)

const sets = ref<PromptEvalSet[]>([])
const setId = ref<string | null>(null)
const items = ref<PromptEvalItem[]>([])
const newQuestion = ref('')

const apps = ref<{ id: string; name: string }[]>([])
const appId = ref('')
const draftText = ref('')
/** 对照哪一版：null = 应用当前生效的那版；数字 = 指定历史版本 */
const baseVersionNo = ref<number | null>(null)
const versions = ref<PromptConfigVersionSummary[]>([])
const runId = ref<string | null>(null)
const run = ref<PromptEvalRun | null>(null)
const busy = ref(false)
let timer: ReturnType<typeof setInterval> | undefined
// ★ 两个一次性标志：`finished` 防止"DONE 之后还被 start() 建了个 interval 再跑一次"，
//   `notified` 防止同一次结果弹两条提示（实测会叠两条「跑完了，可以开始评」）。
let finished = false
let notified = false

/** 评测设置区是否展开；跑完自动收起，评分时把空间让给答案 */
const settingsOpen = ref(true)

/** 答案区过滤：全部 / 只看未评 / 只看断言失败 */
const filter = ref<'all' | 'unrated' | 'failed'>('all')

/** 已展开的答案：key = `${itemId}:${side}` */
const expanded = ref<Set<string>>(new Set())

/** 两侧的「基线」叫什么：本次运行记下的版本优先（历史结果照实显示），没跑过就看下拉选了什么。 */
const baselineLabel = computed(() => {
  const n = run.value?.baseVersionNo ?? baseVersionNo.value
  return n == null ? '已保存' : `v${n}`
})

/** 版本时间按本地时区显示：接口给的是 ISO 串（2026-11-30T14:28:28.495361Z），直接摆出来太长也不像是人看的。 */
function formatSavedAt(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** 按题把两侧答案配起来：左基线、右草稿。 */
const pairs = computed(() => {
  const rows = run.value?.answers ?? []
  const map = new Map<
    string,
    { ordinal: number; question: string; saved?: PromptEvalAnswer; draft?: PromptEvalAnswer }
  >()
  for (const a of rows) {
    const entry = map.get(a.itemId) ?? { ordinal: a.ordinal, question: a.question }
    if (a.side === 'SAVED') {
      entry.saved = a
    } else {
      entry.draft = a
    }
    map.set(a.itemId, entry)
  }
  return [...map.entries()]
    .map(([itemId, v]) => ({ itemId, ...v }))
    .sort((a, b) => a.ordinal - b.ordinal)
})

const shownPairs = computed(() => {
  if (filter.value === 'unrated') {
    return pairs.value.filter((p) => !p.draft?.verdict)
  }
  if (filter.value === 'failed') {
    return pairs.value.filter((p) => failedRows(p).length > 0)
  }
  return pairs.value
})

const ratedCount = computed(() => pairs.value.filter((p) => p.draft?.verdict).length)
const totalCount = computed(() => pairs.value.length)
const unratedCount = computed(() => totalCount.value - ratedCount.value)
const ratedPercent = computed(() =>
  totalCount.value > 0 ? Math.round((ratedCount.value / totalCount.value) * 100) : 0
)

/** 三档计数（来自服务端汇总，与本地过滤无关） */
const verdictCounts = computed(() => {
  const s = run.value?.summary
  return { better: s?.better ?? 0, same: s?.same ?? 0, worse: s?.worse ?? 0 }
})

/** 步骤条：① 出题 ② 生成 ③ 评分 */
const stepState = computed(() => ({
  first: items.value.length > 0,
  second: !!run.value,
  third: ratedCount.value > 0
}))

/** 断言编辑框：当前在编辑哪道题。 */
const assertItem = ref<PromptEvalItem | null>(null)
const assertDlg = ref<InstanceType<typeof PromptAssertionsDialog> | null>(null)

function openAssertions(it: PromptEvalItem) {
  assertItem.value = it
  assertDlg.value?.open()
}

/** 保存回来后只替换那一条题目的断言：整表重拉会让正在看的答案闪一下。 */
function onAssertionsSaved(saved: PromptEvalItem) {
  const i = items.value.findIndex((x) => x.id === saved.id)
  if (i >= 0) {
    items.value[i] = saved
  }
  if (assertItem.value?.id === saved.id) {
    assertItem.value = saved
  }
}

/** 这道题在这两侧有没有判过断言（空数组 = 没设断言，不是"全过"）。 */
function hasAssertions(p: { saved?: PromptEvalAnswer; draft?: PromptEvalAnswer }) {
  return (p.saved?.assertionResults.length ?? 0) + (p.draft?.assertionResults.length ?? 0) > 0
}

/** 一侧的通过情况：没设断言时返回「未设」，不要显示 0/0（会被读成"测了且都好"）。 */
function tally(a?: PromptEvalAnswer) {
  const rows = a?.assertionResults ?? []
  if (rows.length === 0) {
    return '未设'
  }
  return `${rows.filter((r) => r.passed).length}/${rows.length}`
}

/** 失败明细：两侧都列出来并标明是哪一侧 —— 判据 3 要能指到"哪道题哪条断言"。 */
function failedRows(p: { saved?: PromptEvalAnswer; draft?: PromptEvalAnswer }) {
  const out: { side: string; r: PromptAssertionResult }[] = []
  for (const r of p.saved?.assertionResults ?? []) {
    if (!r.passed) {
      out.push({ side: baselineLabel.value, r })
    }
  }
  for (const r of p.draft?.assertionResults ?? []) {
    if (!r.passed) {
      out.push({ side: '草稿', r })
    }
  }
  return out
}

const progress = computed(() => {
  if (!run.value) {
    return ''
  }
  if (run.value.status === 'RUNNING') {
    return `生成中 ${run.value.itemDone} / ${run.value.itemTotal} 题`
  }
  if (run.value.status === 'FAILED') {
    return `生成失败：${run.value.failReason ?? '原因未知'}`
  }
  return `生成完成 ${run.value.itemTotal} 题`
})

/**
 * 断言通过率。
 *
 * ★ 与胜率**分开显示**：胜率是"人觉得哪个好"，断言是"机械上有没有满足要求"，两者不是同一个读数。
 * ★ 没设断言时返回空串 —— 显示成 0% 会被读成"一条都没过"。
 */
const assertionText = computed(() => {
  const s = run.value?.summary
  if (!s || !s.assertionAnswers) {
    return ''
  }
  const total = s.assertionPass + s.assertionFail
  const pct = total > 0 ? Math.round((s.assertionPass / total) * 100) : 0
  return `断言 ${s.assertionPass} / ${total} 通过（${pct}%）`
})

/** 答案折叠：长答案默认只露 6 行 */
const ANSWER_CLAMP = 240

function answerKey(itemId: string, side: string) {
  return `${itemId}:${side}`
}

function isClamped(itemId: string, side: string, text?: string) {
  return (text?.length ?? 0) > ANSWER_CLAMP && !expanded.value.has(answerKey(itemId, side))
}

function toggleAnswer(itemId: string, side: string) {
  const key = answerKey(itemId, side)
  const next = new Set(expanded.value)
  if (next.has(key)) {
    next.delete(key)
  } else {
    next.add(key)
  }
  expanded.value = next
}

function scrollToNextUnrated() {
  const next = pairs.value.find((p) => !p.draft?.verdict)
  if (!next) {
    ElMessage.success('都评完了')
    return
  }
  if (filter.value === 'unrated') {
    // 已过滤时它就在眼前
    return
  }
  void nextTick(() => {
    document
      .getElementById(`pe-card-${next.itemId}`)
      ?.scrollIntoView({ behavior: 'smooth', block: 'start' })
  })
}

async function open(id: string, name?: string) {
  // ★ 先让一帧：调用方（配置面板）在同一个 tick 里刚把 `evalRow` 赋成这一行，
  //   props 还没流下来 —— 同步读 `props.currentText` 会拿到空串（第一次）或上一行的正文。
  await nextTick()
  configId.value = id
  setTitle(name)
  visible.value = true
  run.value = null
  runId.value = null
  finished = false
  notified = false
  draftText.value = props.currentText
  baseVersionNo.value = null
  setId.value = null
  items.value = []
  filter.value = 'all'
  expanded.value = new Set()
  settingsOpen.value = true
  await Promise.all([loadSets(), loadApps(), loadVersions()])
}

function setTitle(name?: string) {
  appTitle.value = name ? `评测 · ${name}` : '评测'
}
const appTitle = ref('评测')

function stopPolling() {
  if (timer) {
    clearInterval(timer)
    timer = undefined
  }
}

onBeforeUnmount(stopPolling)

async function loadSets() {
  if (!configId.value) {
    return
  }
  try {
    sets.value = await promptsApi.listPromptEvalSets(configId.value)
    if (!setId.value && sets.value.length > 0) {
      setId.value = sets.value[0].id
      await loadItems()
    }
  } catch (e) {
    ElMessage.error(readable(e))
  }
}

async function loadApps() {
  try {
    const page = await assistantsApi.listAssistants({ page: 1, size: 100 })
    apps.value = (page.list ?? []).map((a) => ({ id: a.id, name: a.name }))
    if (!appId.value && apps.value.length > 0) {
      appId.value = apps.value[0].id
    }
  } catch {
    // 应用列表拉不到不挡评测入口 —— 用户可能直接要看历史结果
    apps.value = []
  }
}

async function loadVersions() {
  if (!configId.value) {
    return
  }
  try {
    versions.value = await promptsApi.listPromptConfigVersions(configId.value)
  } catch {
    // 版本列表拉不到不挡评测 —— 选区退回「当前已保存」
    versions.value = []
  }
}

async function loadItems() {
  if (!setId.value) {
    items.value = []
    return
  }
  try {
    items.value = await promptsApi.listPromptEvalItems(setId.value)
  } catch (e) {
    ElMessage.error(readable(e))
  }
}

async function onSetChange(value: string) {
  setId.value = value
  await loadItems()
}

async function createSet() {
  if (!configId.value) {
    return
  }
  try {
    const { value } = await ElMessageBox.prompt('给这套题起个名字', '新建评测集', {
      inputPlaceholder: '比如「常见口径 20 题」',
      confirmButtonText: '新建',
      cancelButtonText: '取消'
    })
    const created = await promptsApi.createPromptEvalSet(configId.value, value)
    await loadSets()
    setId.value = created.id
    await loadItems()
  } catch (e) {
    if (e !== 'cancel') {
      ElMessage.error(readable(e))
    }
  }
}

async function removeSet() {
  if (!setId.value) {
    return
  }
  try {
    await ElMessageBox.confirm(
      '删掉这套题会连它的历史运行与评分一起删掉，不可恢复。',
      '删除评测集',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
    await promptsApi.deletePromptEvalSet(setId.value)
    setId.value = null
    run.value = null
    await loadSets()
  } catch (e) {
    if (e !== 'cancel') {
      ElMessage.error(readable(e))
    }
  }
}

async function addItem() {
  if (!setId.value) {
    ElMessage.warning('先建一套评测集')
    return
  }
  const q = newQuestion.value.trim()
  if (!q) {
    return
  }
  try {
    await promptsApi.addPromptEvalItem(setId.value, q)
    newQuestion.value = ''
    await loadItems()
  } catch (e) {
    ElMessage.error(readable(e))
  }
}

async function removeItem(item: PromptEvalItem) {
  try {
    await promptsApi.deletePromptEvalItem(item.id)
    await loadItems()
  } catch (e) {
    ElMessage.error(readable(e))
  }
}

async function start() {
  if (!setId.value) {
    ElMessage.warning('先建一套评测集')
    return
  }
  if (!appId.value) {
    ElMessage.warning('选一个应用作为执行环境 —— 问题要经过真实检索')
    return
  }
  if (!draftText.value.trim()) {
    ElMessage.warning('草稿正文是空的')
    return
  }
  busy.value = true
  try {
    const created = await promptsApi.startPromptEvalRun(
      setId.value,
      appId.value,
      draftText.value,
      baseVersionNo.value
    )
    runId.value = created.id
    finished = false
    notified = false
    await poll(true)
    stopPolling()
    // 初始那次可能已经跑完（题少时）—— 那就别再建 interval
    if (!finished) {
      timer = setInterval(() => void poll(false), 2000)
    }
    // 生成开始后把配置区收起来，把空间让给答案
    settingsOpen.value = false
  } catch (e) {
    ElMessage.error(readable(e))
  } finally {
    busy.value = false
  }
}

async function poll(initial: boolean) {
  if (!runId.value) {
    return
  }
  try {
    run.value = await promptsApi.getPromptEvalRun(runId.value)
    if (run.value.status !== 'RUNNING') {
      finished = true
      stopPolling()
      if (!initial && !notified) {
        notified = true
        ElMessage.success(run.value.status === 'FAILED' ? '生成失败' : '生成完成，可以开始评')
      }
    }
  } catch (e) {
    stopPolling()
    ElMessage.error(readable(e))
  }
}

async function rate(itemId: string, verdict: EvalVerdict) {
  if (!runId.value) {
    return
  }
  try {
    await promptsApi.ratePromptEvalAnswer(runId.value, itemId, verdict)
    await poll(false)
  } catch (e) {
    ElMessage.error(readable(e))
  }
}

async function clearRate(itemId: string) {
  if (!runId.value) {
    return
  }
  try {
    await promptsApi.clearPromptEvalRating(runId.value, itemId)
    await poll(false)
  } catch (e) {
    ElMessage.error(readable(e))
  }
}

function readable(e: unknown): string {
  if (e && typeof e === 'object' && 'message' in e) {
    return String((e as { message: unknown }).message)
  }
  return String(e)
}

defineExpose({ open })
</script>

<template>
  <el-drawer v-model="visible" :title="appTitle" size="960px" destroy-on-close>
    <div class="pe">
      <!-- 左：题面（常驻） -->
      <aside class="pe-left">
        <div class="pe-block">
          <div class="pe-label">评测集</div>
          <div class="pe-row">
            <el-select
              :model-value="setId ?? ''"
              placeholder="还没有评测集"
              size="small"
              style="flex: 1"
              @change="onSetChange"
            >
              <el-option v-for="s in sets" :key="s.id" :label="s.name" :value="s.id" />
            </el-select>
            <el-button size="small" @click="createSet">新建</el-button>
            <el-button v-if="setId" size="small" text type="danger" @click="removeSet">
              删
            </el-button>
          </div>
        </div>

        <div class="pe-block pe-grow">
          <div class="pe-label">题目（{{ items.length }}）</div>
          <div class="pe-items">
            <div v-for="it in items" :key="it.id" class="pe-item">
              <span class="pe-ordinal">{{ it.ordinal }}</span>
              <span class="pe-question">{{ it.question }}</span>
              <el-button
                text
                size="small"
                class="pe-assert-btn"
                :class="{ 'pe-assert-btn-off': it.assertions.length === 0 }"
                @click="openAssertions(it)"
              >
                {{ it.assertions.length ? `断言 ${it.assertions.length}` : '断言' }}
              </el-button>
              <el-button text size="small" type="danger" @click="removeItem(it)">×</el-button>
            </div>
            <div v-if="items.length === 0" class="pe-empty">
              还没有题目。写几句你平时真的会问的话 —— 泛泛的题测不出角色设定的差别。
            </div>
          </div>
          <div class="pe-add">
            <el-input
              v-model="newQuestion"
              size="small"
              placeholder="加一道题，回车"
              :disabled="!setId"
              @keyup.enter="addItem"
            />
          </div>
        </div>
      </aside>

      <!-- 右：生成 → 评分 -->
      <section class="pe-right">
        <div class="pe-steps micro">
          <span :class="{ done: stepState.first }"><b>1</b> 出题</span>
          <span class="pe-step-sep">›</span>
          <span :class="{ done: stepState.second }"><b>2</b> 生成</span>
          <span class="pe-step-sep">›</span>
          <span :class="{ done: stepState.third }"><b>3</b> 评分</span>
          <span class="pe-steps-hint muted">
            {{ stepState.second ? (run?.status === 'RUNNING' ? '正在生成两版答案…' : '逐题对比，选更好的那版') : '选评测集 → 写草稿 → 跑一遍' }}
          </span>
        </div>

        <!-- 生成配置：可折叠 -->
        <div class="pe-settings" :class="{ open: settingsOpen }">
          <button class="pe-settings-hd" type="button" @click="settingsOpen = !settingsOpen">
            <span class="pe-settings-title">评测设置</span>
            <span class="micro muted">
              {{ apps.find((a) => a.id === appId)?.name ?? '未选应用' }} ·
              草稿 {{ draftText.length }} 字
            </span>
            <span class="pe-chevron" :class="{ up: settingsOpen }">⌄</span>
          </button>
          <div v-if="settingsOpen" class="pe-settings-body">
            <div class="pe-row">
              <span class="pe-label">执行环境</span>
              <el-select v-model="appId" size="small" placeholder="选一个应用" style="width: 220px">
                <el-option v-for="a in apps" :key="a.id" :label="a.name" :value="a.id" />
              </el-select>
              <span class="micro muted">问题走这个应用的检索与模型</span>
            </div>
            <div class="pe-row">
              <span class="pe-label">对比版本</span>
              <el-select
                v-model="baseVersionNo"
                size="small"
                style="width: 220px"
                placeholder="当前已保存"
              >
                <el-option :value="null" label="当前已保存（应用正在用的那版）" />
                <el-option
                  v-for="v in versions"
                  :key="v.versionNo"
                  :value="v.versionNo"
                  :label="`v${v.versionNo} · ${formatSavedAt(v.savedAt)}`"
                />
              </el-select>
              <span class="micro muted">评测比「草稿」与这一版的差别</span>
            </div>
            <div class="pe-label" style="margin-top: var(--space-xs)">草稿正文</div>
            <el-input
              v-model="draftText"
              type="textarea"
              :autosize="{ minRows: 3, maxRows: 10 }"
              placeholder="你现在想试的那一版"
            />
            <div class="pe-row" style="margin-top: var(--space-xs)">
              <el-button type="primary" :loading="busy" @click="start">跑评测</el-button>
              <span v-if="progress" class="micro" :class="{ 'pe-bad': run?.status === 'FAILED' }">
                {{ progress }}
              </span>
            </div>
          </div>
          <div v-else-if="run?.status === 'RUNNING'" class="pe-settings-mini">
            <span class="micro">{{ progress }}</span>
            <div class="pe-progress">
              <i
                :style="{
                  width: `${run.itemTotal > 0 ? Math.round((run.itemDone / run.itemTotal) * 100) : 0}%`
                }"
              />
            </div>
          </div>
        </div>

        <!-- 汇总：进度 + 分布 + 断言 -->
        <div v-if="run" class="pe-summary">
          <div class="pe-summary-top">
            <span class="pe-summary-title">
              {{ ratedCount === 0 ? '还没开始评' : `已评 ${ratedCount} / ${totalCount}` }}
            </span>
            <span class="micro muted">评完会立即保存，关掉抽屉也不丢</span>
          </div>
          <div class="pe-progress">
            <i :style="{ width: `${ratedPercent}%` }" />
          </div>
          <div class="pe-summary-bottom micro">
            <span class="pe-chip good">草稿更好 {{ verdictCounts.better }}</span>
            <span class="pe-chip">差不多 {{ verdictCounts.same }}</span>
            <span class="pe-chip bad">草稿更差 {{ verdictCounts.worse }}</span>
            <span v-if="assertionText" class="pe-assert-sum">{{ assertionText }}</span>
          </div>
        </div>

        <!-- 过滤 + 下一题 -->
        <div v-if="run" class="pe-filters">
          <el-radio-group v-model="filter" size="small">
            <el-radio-button value="all">全部 {{ totalCount }}</el-radio-button>
            <el-radio-button value="unrated">未评 {{ unratedCount }}</el-radio-button>
            <el-radio-button value="failed">有断言失败</el-radio-button>
          </el-radio-group>
          <el-button
            v-if="unratedCount > 0"
            size="small"
            text
            type="primary"
            @click="scrollToNextUnrated"
          >
            下一道未评 ↓
          </el-button>
        </div>

        <div class="pe-answers">
          <div v-for="p in shownPairs" :id="`pe-card-${p.itemId}`" :key="p.itemId" class="pe-card">
            <div class="pe-card-hd">
              <span class="pe-ordinal">{{ p.ordinal }}</span>
              <span class="pe-question">{{ p.question }}</span>
              <span
                v-if="p.draft?.verdict"
                class="pe-verdict micro"
                :class="{
                  good: p.draft.verdict === 'BETTER',
                  bad: p.draft.verdict === 'WORSE'
                }"
              >
                {{ p.draft.verdict === 'BETTER' ? '草稿更好' : p.draft.verdict === 'SAME' ? '差不多' : '草稿更差' }}
              </span>
            </div>
            <div class="pe-sides">
              <div class="pe-side">
                <div class="pe-side-tag">{{ baselineLabel }}</div>
                <div
                  class="pe-answer"
                  :class="{ clamp: isClamped(p.itemId, 'saved', p.saved?.answer) }"
                >
                  {{ p.saved?.answer || '—' }}
                </div>
                <button
                  v-if="(p.saved?.answer?.length ?? 0) > ANSWER_CLAMP"
                  class="pe-more micro"
                  type="button"
                  @click="toggleAnswer(p.itemId, 'saved')"
                >
                  {{ expanded.has(answerKey(p.itemId, 'saved')) ? '收起' : '展开全文' }}
                </button>
              </div>
              <div class="pe-side">
                <div class="pe-side-tag draft">草稿</div>
                <div
                  class="pe-answer"
                  :class="{ clamp: isClamped(p.itemId, 'draft', p.draft?.answer) }"
                >
                  {{ p.draft?.answer || '—' }}
                </div>
                <button
                  v-if="(p.draft?.answer?.length ?? 0) > ANSWER_CLAMP"
                  class="pe-more micro"
                  type="button"
                  @click="toggleAnswer(p.itemId, 'draft')"
                >
                  {{ expanded.has(answerKey(p.itemId, 'draft')) ? '收起' : '展开全文' }}
                </button>
              </div>
            </div>
            <div v-if="hasAssertions(p)" class="pe-asserts">
              <div class="pe-assert-hd micro muted">
                断言 {{ baselineLabel }} {{ tally(p.saved) }} · 草稿 {{ tally(p.draft) }}
              </div>
              <div
                v-for="(f, i) in failedRows(p)"
                :key="`${f.r.assertionId}-${f.side}-${i}`"
                class="pe-assert-row"
              >
                <span class="pe-assert-side micro">{{ f.side }}</span>
                <span class="pe-assert-x">✗</span>
                <span class="pe-assert-label">{{ f.r.label }}</span>
                <span class="pe-assert-detail micro muted">{{ f.r.detail }}</span>
              </div>
            </div>
            <div class="pe-rate">
              <el-button
                size="small"
                :type="p.draft?.verdict === 'BETTER' ? 'primary' : 'default'"
                @click="rate(p.itemId, 'BETTER')"
              >
                草稿更好
              </el-button>
              <el-button
                size="small"
                :type="p.draft?.verdict === 'SAME' ? 'primary' : 'default'"
                @click="rate(p.itemId, 'SAME')"
              >
                差不多
              </el-button>
              <el-button
                size="small"
                :type="p.draft?.verdict === 'WORSE' ? 'primary' : 'default'"
                @click="rate(p.itemId, 'WORSE')"
              >
                草稿更差
              </el-button>
              <el-button v-if="p.draft?.verdict" text size="small" @click="clearRate(p.itemId)">
                清空
              </el-button>
            </div>
          </div>
          <div v-if="run && shownPairs.length === 0" class="pe-empty">
            {{
              filter === 'unrated'
                ? '都评完了。'
                : filter === 'failed'
                  ? '这一轮没有断言失败。'
                  : '跑完了但还没有答案 —— 看看上面那句失败原因。'
            }}
          </div>
        </div>
      </section>
    </div>

    <PromptAssertionsDialog ref="assertDlg" :item="assertItem" @saved="onAssertionsSaved" />
  </el-drawer>
</template>

<style scoped>
.pe {
  display: flex;
  gap: var(--space-md);
  height: 100%;
  min-height: 0;
}

.pe-left {
  width: 300px;
  flex: 0 0 300px;
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
  min-height: 0;
}

.pe-right {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
  min-height: 0;
  overflow-y: auto;
  padding-right: 2px;
}

.pe-block {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
}

.pe-grow {
  flex: 1;
  min-height: 0;
}

.pe-label {
  font-size: var(--text-sm);
  color: var(--color-text-secondary);
}

.pe-row {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  flex-wrap: wrap;
}

.pe-items {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  padding: var(--space-2xs);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.pe-item {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto auto;
  align-items: baseline;
  gap: var(--space-2xs);
  padding: 4px 2px;
  border-bottom: 1px dashed var(--color-rule);
}

.pe-item:last-child {
  border-bottom: none;
}

.pe-ordinal {
  font-size: var(--text-xs);
  color: var(--color-muted);
  min-width: 16px;
  text-align: right;
}

.pe-question {
  font-size: var(--text-sm);
  color: var(--color-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.pe-assert-btn {
  padding: 0 4px;
}

.pe-assert-btn-off {
  color: var(--color-muted);
}

.pe-empty {
  padding: var(--space-sm);
  font-size: var(--text-sm);
  color: var(--color-muted);
}

.pe-add {
  margin-top: var(--space-2xs);
}

/* ---- 步骤条 ---- */
.pe-steps {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  color: var(--color-muted);
}

.pe-steps > span.done {
  color: var(--color-ink);
}

.pe-steps b {
  font-weight: 600;
}

.pe-step-sep {
  color: var(--color-rule);
}

.pe-steps-hint {
  margin-left: auto;
}

/* ---- 生成设置（可折叠） ---- */
.pe-settings {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
}

.pe-settings-hd {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  width: 100%;
  padding: var(--space-2xs) var(--space-xs);
  background: none;
  border: none;
  cursor: pointer;
  font: inherit;
  text-align: left;
}

.pe-settings-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}

.pe-chevron {
  margin-left: auto;
  color: var(--color-muted);
  transition: transform 0.15s ease-out;
}

.pe-chevron.up {
  transform: rotate(180deg);
}

.pe-settings-body {
  padding: 0 var(--space-xs) var(--space-xs);
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
}

.pe-settings-mini {
  padding: 0 var(--space-xs) var(--space-2xs);
  display: flex;
  align-items: center;
  gap: var(--space-xs);
}

/* ---- 汇总 ---- */
.pe-summary {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  padding: var(--space-2xs) var(--space-xs);
  background: var(--color-surface);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.pe-summary-top {
  display: flex;
  align-items: baseline;
  gap: var(--space-xs);
}

.pe-summary-title {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
}

.pe-progress {
  height: 4px;
  border-radius: 2px;
  background: var(--color-rule);
  overflow: hidden;
}

.pe-progress > i {
  display: block;
  height: 100%;
  background: var(--color-accent-line);
  transition: width 0.2s ease-out;
}

.pe-summary-bottom {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  flex-wrap: wrap;
}

.pe-chip {
  border: 1px solid var(--color-rule);
  border-radius: 999px;
  padding: 0 var(--space-2xs);
}

.pe-chip.good {
  color: var(--color-ok);
  border-color: color-mix(in oklch, var(--color-ok) 40%, var(--color-rule));
}

.pe-chip.bad {
  color: var(--color-danger);
  border-color: color-mix(in oklch, var(--color-danger) 40%, var(--color-rule));
}

.pe-assert-sum {
  margin-left: auto;
  color: var(--color-muted);
}

.pe-bad {
  color: var(--color-danger);
}

/* ---- 过滤 ---- */
.pe-filters {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
}

/* ---- 答案卡 ---- */
.pe-answers {
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
}

.pe-card {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  padding: var(--space-xs);
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  scroll-margin-top: var(--space-sm);
}

.pe-card-hd {
  display: flex;
  align-items: baseline;
  gap: var(--space-2xs);
}

.pe-card-hd .pe-question {
  white-space: normal;
  font-weight: 600;
}

.pe-verdict {
  margin-left: auto;
  border: 1px solid var(--color-rule);
  border-radius: 999px;
  padding: 0 var(--space-2xs);
  color: var(--color-muted);
}

.pe-verdict.good {
  color: var(--color-ok);
}

.pe-verdict.bad {
  color: var(--color-danger);
}

.pe-sides {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-xs);
}

.pe-side {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.pe-side-tag {
  font-size: var(--text-xs);
  color: var(--color-muted);
}

.pe-side-tag.draft {
  color: var(--color-accent-ink, var(--color-ink));
  font-weight: 600;
}

.pe-answer {
  font-size: var(--text-sm);
  line-height: 1.6;
  color: var(--color-ink);
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--color-bg, transparent);
  border-radius: var(--radius-sm);
  padding: var(--space-2xs);
}

.pe-answer.clamp {
  display: -webkit-box;
  -webkit-line-clamp: 6;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.pe-more {
  align-self: flex-start;
  background: none;
  border: none;
  padding: 0;
  color: var(--color-accent-ink, var(--color-ink));
  cursor: pointer;
}

.pe-asserts {
  border-top: 1px dashed var(--color-rule);
  padding-top: var(--space-2xs);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.pe-assert-row {
  display: flex;
  align-items: baseline;
  gap: var(--space-2xs);
  font-size: var(--text-sm);
}

.pe-assert-side {
  color: var(--color-muted);
}

.pe-assert-x {
  color: var(--color-danger);
}

.pe-assert-detail {
  margin-left: auto;
}

.pe-rate {
  display: flex;
  gap: var(--space-2xs);
  border-top: 1px solid var(--color-rule);
  padding-top: var(--space-2xs);
}

.state {
  padding: var(--space-lg) 0;
}

.micro {
  font-size: var(--text-xs);
}

.muted {
  color: var(--color-muted);
}
</style>
