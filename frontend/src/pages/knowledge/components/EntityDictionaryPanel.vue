<template>
  <div class="dict">
    <div class="head">
      <span class="title">实体抽取字典</span>
      <span class="hint">
        改完要<strong>重建图谱</strong>才生效 —— 已经抽好的实体不会自己变。
      </span>
    </div>

    <p class="lead">
      抽取靠两套判据：标记词规则（「下属」「属于」「负责」这类）与模型。下面这几栏是规则那一套的依据。
      一个库一条都没配时，用的是出厂默认：部 / 科 / 室 / 中心 / 公司 / 集团 / 局 / 委员会 / 领导小组。
    </p>

    <div class="kinds">
      <section
        v-for="group in groups"
        :key="group.key"
        class="kind"
      >
        <div class="kind-head">
          <span class="kind-name">{{ group.label }}</span>
          <span class="kind-note">{{ group.note }}</span>
        </div>
        <el-input
          v-model="texts[group.key]"
          type="textarea"
          :rows="3"
          :placeholder="group.placeholder"
          :disabled="!canManage"
          @input="markDirty"
        />
        <div class="kind-foot">{{ countOf(group.key) }} 条<span class="sep">·</span>一行一个</div>
      </section>
    </div>

    <div class="marks">
      <div class="kind-head">
        <span class="kind-name">关系标记词 → 关系类型</span>
        <span class="kind-note">
          写「标记词 关系类型」，一行一个；关系类型见下方可选项。没有映射的标记词不会被用。
        </span>
      </div>
      <el-input
        v-model="marksText"
        type="textarea"
        :rows="4"
        placeholder="归口 RESPONSIBLE_FOR&#10;下属 CONTAINS"
        :disabled="!canManage"
        @input="markDirty"
      />
      <div class="kind-foot">
        {{ markCount }} 条<span class="sep">·</span>
        <span class="types">可用类型：{{ relationTypes.join(' / ') }}</span>
      </div>
    </div>

    <div class="actions">
      <el-button
        type="primary"
        :loading="saving"
        :disabled="!canManage"
        @click="save"
      >
        保存字典
      </el-button>
      <el-button
        :disabled="saving || !dirty"
        @click="load"
      >
        放弃改动
      </el-button>
      <span
        v-if="saved"
        class="saved"
      >
        已保存。要让改动生效，请到「实体与关系」里点「重建图谱」。
      </span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getEntityDictionary, saveEntityDictionary, type EntityDictionary } from '@/api/knowledge'
const props = defineProps<{ kbId: string; canManage: boolean }>()

const canManage = computed(() => props.canManage)

type GroupKey = 'orgSuffixes' | 'orgNames' | 'personTitles' | 'personNames'

const groups: { key: GroupKey; label: string; note: string; placeholder: string }[] = [
  {
    key: 'orgSuffixes',
    label: '机构后缀',
    note: '名字以它结尾就当机构（「财务处」的「处」）',
    placeholder: '部\n科\n室'
  },
  {
    key: 'orgNames',
    label: '机构强制词',
    note: '不以任何后缀结尾、但确实是机构的名字（「人事处」之外的专名）',
    placeholder: '人事处\n法务处'
  },
  {
    key: 'personTitles',
    label: '人名头衔',
    note: '「张伟经理」这类：名字后面紧跟头衔时认成人名',
    placeholder: '经理\n主任'
  },
  {
    key: 'personNames',
    label: '人名清单',
    note: '规则抽不出、必须写死的名字',
    placeholder: '张三\n李四'
  }
]

const relationTypes = [
  'BELONGS_TO',
  'CONTAINS',
  'PART_OF',
  'RESPONSIBLE_FOR',
  'WORKS_AT',
  'REFERENCES',
  'DEFINES'
]

const texts = reactive<Record<GroupKey, string>>({
  orgSuffixes: '',
  orgNames: '',
  personTitles: '',
  personNames: ''
})
const marksText = ref('')
const saving = ref(false)
const saved = ref(false)
const dirty = ref(false)

const countOf = (key: GroupKey) =>
  texts[key]
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean).length

const markCount = computed(() => parseMarks(marksText.value).length)

function parseMarks(text: string): [string, string][] {
  const out: [string, string][] = []
  for (const line of text.split('\n')) {
    const parts = line.trim().split(/\s+/)
    if (parts.length >= 2) {
      out.push([parts[0], parts[1]])
    }
  }
  return out
}

const linesOf = (text: string) =>
  text
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean)

async function load() {
  const data = await getEntityDictionary(props.kbId)
  texts.orgSuffixes = data.orgSuffixes.join('\n')
  texts.orgNames = data.orgNames.join('\n')
  texts.personTitles = data.personTitles.join('\n')
  texts.personNames = data.personNames.join('\n')
  marksText.value = Object.entries(data.relationMarks)
    .map(([k, v]) => `${k} ${v}`)
    .join('\n')
  dirty.value = false
  saved.value = false
}

async function save() {
  saving.value = true
  try {
    const marks: Record<string, string> = {}
    for (const [word, type] of parseMarks(marksText.value)) {
      marks[word] = type
    }
    const body: Partial<EntityDictionary> = {
      orgSuffixes: linesOf(texts.orgSuffixes),
      orgNames: linesOf(texts.orgNames),
      personTitles: linesOf(texts.personTitles),
      personNames: linesOf(texts.personNames),
      relationMarks: marks
    }
    await saveEntityDictionary(props.kbId, body)
    saved.value = true
    dirty.value = false
    ElMessage.success('字典已保存')
  } finally {
    saving.value = false
  }
}

onMounted(load)

// 任何一栏变了就算脏 —— 「放弃改动」不该在没有任何改动时可用
function markDirty() {
  dirty.value = true
  saved.value = false
}
</script>

<style scoped>
.dict {
  margin-top: var(--space-lg);
  padding-top: var(--space-lg);
  border-top: 1px solid var(--color-rule);
}

.head {
  display: flex;
  align-items: baseline;
  gap: var(--space-sm);
}

.title {
  font-size: var(--text-md);
  font-weight: 600;
  color: var(--color-ink);
}

.hint {
  font-size: var(--text-xs);
  color: var(--color-muted);
}

.lead {
  margin: var(--space-2xs) 0 var(--space-md);
  font-size: var(--text-sm);
  line-height: 1.6;
  color: var(--color-muted);
}

.kinds {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(16rem, 1fr));
  gap: var(--space-md);
}

.kind-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-2xs);
  margin-bottom: var(--space-2xs);
}

.kind-name {
  font-size: var(--text-sm);
  font-weight: 500;
  color: var(--color-ink);
}

.kind-note {
  font-size: var(--text-xs);
  color: var(--color-muted);
}

.kind-foot {
  margin-top: var(--space-2xs);
  font-size: var(--text-xs);
  color: var(--color-faint);
}

.sep {
  margin: 0 var(--space-2xs);
}

.marks {
  margin-top: var(--space-md);
}

.types {
  font-family: var(--font-mono);
}

.actions {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  margin-top: var(--space-md);
}

.saved {
  font-size: var(--text-xs);
  color: var(--color-ok);
}
</style>
