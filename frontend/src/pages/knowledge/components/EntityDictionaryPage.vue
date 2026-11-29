<template>
  <div class="dict-page">
    <div class="page-head">
      <div>
        <h2 class="page-title">抽取字典</h2>
        <p class="page-lead">
          抽取靠两套判据：<strong>标记词规则</strong>（「下属」「属于」「负责」这类）与<strong>模型</strong>。
          下面这些是这个库给规则那一套的依据 —— 不配就用出厂默认。
        </p>
      </div>
      <div class="page-actions">
        <el-button
          :disabled="!canManage || !dirty"
          @click="discard"
        >放弃改动</el-button>
        <el-button
          type="primary"
          :loading="saving"
          :disabled="!canManage || !dirty"
          @click="save"
        >保存</el-button>
      </div>
    </div>

    <p class="banner">
      保存只改配置 —— 已经抽好的实体不会自己变。<strong>要让新词生效，保存后去「质量」页点一次重建。</strong>
    </p>

    <div class="grid">
      <section
        v-for="group in groups"
        :key="group.key"
        class="card"
      >
        <header class="card-head">
          <span class="card-name">{{ group.label }}</span>
          <span class="card-count">{{ countOf(group.key) }}</span>
        </header>
        <p class="card-note">{{ group.note }}</p>
        <el-input
          v-model="texts[group.key]"
          type="textarea"
          :rows="5"
          :placeholder="group.placeholder"
          :disabled="!canManage"
          resize="vertical"
          @input="markDirty"
        />
        <p class="card-example">{{ group.example }}</p>
      </section>

      <section class="card marks">
        <header class="card-head">
          <span class="card-name">关系标记词 → 关系类型</span>
          <span class="card-count">{{ markCount }}</span>
        </header>
        <p class="card-note">
          一行一个，写「标记词 关系类型」。一句话里出现这个标记词、且两端都认得出实体，就连一条边。
        </p>
        <el-input
          v-model="marksText"
          type="textarea"
          :rows="5"
          placeholder="归口 RESPONSIBLE_FOR&#10;下属 CONTAINS"
          :disabled="!canManage"
          resize="vertical"
          @input="markDirty"
        />
        <p class="card-example">
          可用类型：
          <code
            v-for="t in relationTypes"
            :key="t"
            class="type"
            @click="appendRelationType(t)"
          >{{ t }}</code>
        </p>
      </section>
    </div>

    <section class="try">
      <header class="try-head">
        <span class="try-name">试试看</span>
        <span class="try-note">贴一段文本，看按现在的字典会抽出什么 —— <strong>不写库</strong>，随便试。</span>
      </header>
      <div class="try-body">
        <el-input
          v-model="sample"
          type="textarea"
          :rows="4"
          placeholder="人事处负责员工档案管理。法务处负责合同审核。张三任人事处主任。"
        />
        <el-button
          class="try-btn"
          :loading="trying"
          :disabled="!sample.trim()"
          @click="tryIt"
        >试抽</el-button>
      </div>
      <div
        v-if="previewed"
        class="try-result"
      >
        <div class="try-row">
          <span class="try-label">实体</span>
          <span
            v-if="!previewed.entities.length"
            class="empty"
          >一个也没抽出来</span>
          <span
            v-for="(e, i) in previewed.entities"
            :key="'e' + i"
            class="pill"
            :class="e.type.toLowerCase()"
          >{{ e.name }}<em>{{ typeLabel(e.type) }}</em></span>
        </div>
        <div class="try-row">
          <span class="try-label">关系</span>
          <span
            v-if="!previewed.relations.length"
            class="empty"
          >一条也没抽出来</span>
          <span
            v-for="(r, i) in previewed.relations"
            :key="'r' + i"
            class="rel"
          >{{ r.from }} <em>{{ relationLabel(r.type) }}</em> {{ r.to }}</span>
        </div>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getEntityDictionary,
  previewExtraction,
  saveEntityDictionary,
  type EntityDictionary
} from '@/api/knowledge'

const props = defineProps<{ kbId: string; canManage?: boolean }>()

type GroupKey = 'orgSuffixes' | 'orgNames' | 'personTitles' | 'personNames'

/**
 * 五组词的说明写在这里而不是模板里：改措辞时不想动结构，
 * 而且「为什么要有这一组」比「这一组叫什么」更值得占版面。
 */
const GROUPS: {
  key: GroupKey
  label: string
  note: string
  placeholder: string
  example: string
}[] = [
  {
    key: 'orgSuffixes',
    label: '机构后缀',
    note: '以这些字结尾的算机构。内置默认不含「处」—— 「处理」「处罚」全会被它带进来。',
    placeholder: '部\n科\n室',
    example: '例：配上「处」以后，「故障处理」里的「故障处」也会被当成机构。'
  },
  {
    key: 'orgNames',
    label: '机构强制词',
    note: '完整机构名，不管有没有后缀、在句首还是在句中，出现就认。',
    placeholder: '人事处\n法务处',
    example: '例：「人事处负责…」在句首没有前缀，只有这一组能认出来。'
  },
  {
    key: 'personTitles',
    label: '人名头衔',
    note: '「张伟经理」这种「名字 + 头衔」的写法，靠这里把名字切出来。',
    placeholder: '主任\n经理',
    example: '例：配「主任」后，「张三主任」能抽成「张三」。'
  },
  {
    key: 'personNames',
    label: '人名清单',
    note: '完整人名。模型漏掉的写法（生僻字、句中切碎）靠这一组兜住。',
    placeholder: '张三\n李四',
    example: '模型本来就认得出常见人名 —— 这一组是给它兜底的。'
  }
]

const RELATION_LABELS: Record<string, string> = {
  BELONGS_TO: '隶属',
  CONTAINS: '包含',
  PART_OF: '属于',
  RESPONSIBLE_FOR: '负责',
  WORKS_AT: '任职',
  REFERENCES: '依据',
  DEFINES: '定义'
}

const TYPE_LABELS: Record<string, string> = {
  ORG: '组织',
  PERSON: '人名',
  MISSION: '职责',
  DOC: '文书',
  TERM: '术语'
}

const relationTypes = Object.keys(RELATION_LABELS)

const texts = reactive<Record<GroupKey, string>>({
  orgSuffixes: '',
  orgNames: '',
  personTitles: '',
  personNames: ''
})
const marksText = ref('')
const saved = ref('')
const dirty = ref(false)
const saving = ref(false)

const sample = ref('')
const trying = ref(false)
const previewed = ref<{ entities: { name: string; type: string }[]; relations: { type: string; from: string; to: string }[] } | null>(null)

function splitLines(text: string): string[] {
  return text
    .split('\n')
    .map((x) => x.trim())
    .filter(Boolean)
}

const groups = GROUPS

function countOf(key: GroupKey): string {
  const n = splitLines(texts[key]).length
  return n === 0 ? '未配置' : n + ' 条'
}

const markCount = computed(() => {
  const n = splitLines(marksText.value).length
  return n === 0 ? '未配置' : n + ' 条'
})

function snapshot(): string {
  return JSON.stringify({
    orgSuffixes: splitLines(texts.orgSuffixes),
    orgNames: splitLines(texts.orgNames),
    personTitles: splitLines(texts.personTitles),
    personNames: splitLines(texts.personNames),
    relationMarks: splitLines(marksText.value).map((line, i) => {
      const [mark = '', relation = ''] = line.split(/\s+/)
      return { mark: mark + '#' + i, relation }
    })
  })
}

function markDirty() {
  dirty.value = snapshot() !== saved.value
}

function fill(view: Partial<EntityDictionary>) {
  texts.orgSuffixes = (view.orgSuffixes ?? []).join('\n')
  texts.orgNames = (view.orgNames ?? []).join('\n')
  texts.personTitles = (view.personTitles ?? []).join('\n')
  texts.personNames = (view.personNames ?? []).join('\n')
  marksText.value = Object.entries(view.relationMarks ?? {})
    .map(([mark, relation]) => `${mark} ${relation}`)
    .join('\n')
  saved.value = snapshot()
  dirty.value = false
}

async function load() {
  const view = await getEntityDictionary(props.kbId)
  fill(view)
}

function discard() {
  void load()
}

async function save() {
  saving.value = true
  try {
    const view = await saveEntityDictionary(props.kbId, {
      orgSuffixes: splitLines(texts.orgSuffixes),
      orgNames: splitLines(texts.orgNames),
      personTitles: splitLines(texts.personTitles),
      personNames: splitLines(texts.personNames),
      relationMarks: Object.fromEntries(
        splitLines(marksText.value).map((line) => {
          const [mark = '', relation = ''] = line.split(/\s+/)
          return [mark, relation]
        })
      )
    })
    fill(view)
    ElMessage.success('已保存。要让新词生效，去「质量」页点一次重建')
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

function appendRelationType(type: string) {
  if (!props.canManage) return
  const lines = marksText.value ? marksText.value.split('\n') : []
  const last = lines.length ? lines[lines.length - 1] : ''
  if (last.trim()) {
    lines[lines.length - 1] = last.trim() + ' ' + type
  } else {
    lines.push('标记词 ' + type)
  }
  marksText.value = lines.join('\n')
  markDirty()
}

async function tryIt() {
  trying.value = true
  try {
    previewed.value = await previewExtraction(props.kbId, { text: sample.value })
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '试抽失败')
  } finally {
    trying.value = false
  }
}

function typeLabel(type: string): string {
  return TYPE_LABELS[type] ?? type
}

function relationLabel(type: string): string {
  return RELATION_LABELS[type] ?? type
}

onMounted(load)
</script>

<style scoped>
.dict-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-lg);
}

.page-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-lg);
}

.page-title {
  margin: 0;
  font-size: var(--text-lg);
  font-weight: 600;
}

.page-lead {
  margin: var(--space-2xs) 0 0;
  max-width: 62ch;
  color: var(--color-muted);
  line-height: 1.7;
}

.page-actions {
  display: flex;
  gap: var(--space-xs);
  flex: 0 0 auto;
}

.banner {
  margin: 0;
  padding: var(--space-sm) var(--space-md);
  border-left: 3px solid var(--color-warn);
  background: var(--color-warn-soft);
  color: var(--color-ink-2);
  line-height: 1.7;
}

.grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(420px, 1fr));
  gap: var(--space-md);
}

.card {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  padding: var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
}

.card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-xs);
}

.card-name {
  font-weight: 600;
}

.card-count {
  color: var(--color-muted);
  font-size: var(--text-xs);
}

.card-note {
  margin: 0;
  color: var(--color-muted);
  line-height: 1.7;
}

.card-example {
  margin: 0;
  color: var(--color-faint);
  font-size: var(--text-xs);
  line-height: 1.6;
}

.card-example .type {
  display: inline-block;
  margin: 2px 4px 0 0;
  padding: 0 6px;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  cursor: pointer;
}

.card-example .type:hover {
  border-color: var(--color-accent);
  color: var(--color-accent-hover);
}

.try {
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
  padding: var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface-2);
}

.try-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-sm);
}

.try-name {
  font-weight: 600;
}

.try-note {
  color: var(--color-muted);
  font-size: var(--text-xs);
}

.try-body {
  display: flex;
  align-items: flex-start;
  gap: var(--space-sm);
}

.try-btn {
  flex: 0 0 auto;
}

.try-result {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
}

.try-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.try-label {
  min-width: 40px;
  color: var(--color-muted);
  font-size: var(--text-xs);
}

.pill {
  display: inline-flex;
  align-items: baseline;
  gap: 4px;
  padding: 1px 8px;
  border-radius: 999px;
  background: var(--color-surface);
  border: 1px solid var(--color-rule);
}

.pill em {
  color: var(--color-muted);
  font-size: var(--text-2xs);
  font-style: normal;
}

.pill.org {
  background: var(--color-accent-soft);
  border-color: var(--color-accent);
}

.pill.person {
  background: var(--color-warn-soft);
  border-color: var(--color-warn);
}

.pill.mission {
  background: var(--color-ok-soft);
  border-color: var(--color-ok);
}

.rel {
  padding: 1px 8px;
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  border: 1px solid var(--color-rule);
}

.rel em {
  color: var(--color-accent-hover);
  font-style: normal;
  font-weight: 500;
}

.empty {
  color: var(--color-faint);
  font-size: var(--text-xs);
}
</style>
