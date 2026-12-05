<template>
  <el-dialog
    v-model="visible"
    :title="title"
    width="560px"
    :close-on-click-modal="false"
    @closed="reset"
  >
    <el-form ref="formRef" :model="form" :rules="rules" label-width="88px">
      <el-form-item :label="isQuestion ? '模板名' : '角色名称'" prop="roleName">
        <el-input
          v-model="form.roleName"
          maxlength="30"
          show-word-limit
          :placeholder="isQuestion ? '例如：合同风险快速过一遍' : '例如：合同审查助手'"
        />
      </el-form-item>
      <el-form-item :label="isQuestion ? '问题' : '提示词'" prop="callWord">
        <el-input
          v-model="form.callWord"
          type="textarea"
          :rows="5"
          resize="none"
          maxlength="500"
          show-word-limit
          :placeholder="
            isQuestion
              ? '写用户会照着问的那句话，例如：这份{文书}里有没有对我方不利的条款？'
              : '定义助手的行为指令，可复用在多个应用上'
          "
        />
      </el-form-item>
      <el-form-item label="类别" prop="typeId">
        <el-select v-model="form.typeId" placeholder="选择类别" style="width: 100%">
          <el-option v-for="t in types" :key="t.id" :label="t.typeName" :value="t.id" />
        </el-select>
      </el-form-item>
      <el-form-item label="描述" prop="description">
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="3"
          resize="none"
          maxlength="300"
          show-word-limit
        />
      </el-form-item>
      <!-- 工具（0.13.2 · A1）：只有角色提示词能挂。选用这件提示词的应用会把这些工具**并入**
           自己的工具集（并集，不覆盖应用直接勾的那一层）。 -->
      <el-form-item v-if="!isQuestion" label="工具">
        <div class="tool-box">
          <el-select
            v-if="bundles.length"
            :model-value="form.bundleIds"
            multiple
            collapse-tags
            placeholder="选工具包 = 一次勾选包内工具"
            class="bundle-select"
            @update:model-value="(v: string[]) => applyBundles(v)"
          >
            <el-option
              v-for="b in bundles"
              :key="b.id"
              :label="`${b.name}（${b.toolCodes.length} 件）`"
              :value="b.id"
            />
          </el-select>
          <el-checkbox-group v-model="form.toolCodes">
            <el-checkbox v-for="t in tools" :key="t.code" :value="t.code">
              {{ t.name }} <code class="micro muted">{{ t.code }}</code>
              <span v-if="!t.enabled" class="micro muted">（平台已停用）</span>
            </el-checkbox>
          </el-checkbox-group>
          <div class="hint micro">
            选用这件提示词的应用会把这些工具<strong>并入</strong>它的工具集，不会覆盖应用自己勾选的工具。
            要收回，从这里移除，或让应用取消选用。
          </div>
        </div>
      </el-form-item>

      <el-form-item label="图标">
        <div class="icons">
          <button
            v-for="icon in ICONS"
            :key="icon"
            type="button"
            class="icon-btn"
            :class="{ on: form.icon === icon }"
            @click="form.icon = icon"
          >{{ icon }}</button>
        </div>
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button size="small" @click="visible = false">取消</el-button>
      <el-button size="small" type="primary" :loading="saving" @click="submit">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { promptsApi } from '@/api'
import { ApiError } from '@/api/types'
import type { PromptConfig, PromptKind, PromptType, UpsertPromptConfigBody } from '@/api/prompts'
import { listRegisteredTools, listToolBundles, type ToolBundle, type ToolEntry } from '@/api/tools'

const props = defineProps<{
  types: PromptType[]
  /** 新建哪一档。编辑既有条目时以那一行自己的 kind 为准，不吃这个值 */
  kind: PromptKind
}>()
/** ★ 把保存后的配置一并交出去：列表页要判断"新类别还在当前筛选里吗" */
const emit = defineEmits<{ saved: [config: PromptConfig] }>()

const ICONS = ['⚖️', '🧾', '🔍', '⚠️', '👋', '📝', '📄', '🤖']

const visible = ref(false)
const saving = ref(false)
const formRef = ref<FormInstance>()
const editing = ref<PromptConfig | null>(null)

const form = reactive({
  roleName: '',
  callWord: '',
  typeId: '',
  description: '',
  icon: ICONS[0],
  // ★ 工具只在 ROLE 上有意义；编辑 QUESTION 时这两格始终为空。
  toolCodes: [] as string[],
  bundleIds: [] as string[]
})

// 工具登记表与工具包：打开对话框时拉一次。失败不阻断写提示词（工具区留空），
// 但编辑已有条目时不能因为一次读失败就把已绑工具清空 —— 所以失败时**保留**回填值。
const tools = ref<ToolEntry[]>([])
const bundles = ref<ToolBundle[]>([])

async function loadTools() {
  const [catalog, packs] = await Promise.all([
    listRegisteredTools().catch(() => null),
    listToolBundles().catch(() => null)
  ])
  if (catalog) tools.value = catalog
  if (packs) bundles.value = packs
}

/** 选/取消一包：把包内工具并入或移出勾选集（与「应用配置」里的工具区同一语义）。 */
function applyBundles(next: string[]) {
  const before = new Set(
    bundles.value.filter((b) => form.bundleIds.includes(b.id)).flatMap((b) => b.toolCodes ?? [])
  )
  const after = new Set(
    bundles.value.filter((b) => next.includes(b.id)).flatMap((b) => b.toolCodes ?? [])
  )
  const current = new Set(form.toolCodes)
  before.forEach((code) => {
    if (!after.has(code)) current.delete(code)
  })
  after.forEach((code) => current.add(code))
  form.bundleIds = next
  form.toolCodes = [...current]
}

/** 编辑既有条目时跟着那一行走；新建时跟着当前档位 */
const effectiveKind = computed<PromptKind>(() => editing.value?.kind ?? props.kind)
const isQuestion = computed(() => effectiveKind.value === 'QUESTION')

const title = computed(() => {
  const noun = isQuestion.value ? '模板' : '提示词'
  return editing.value ? `编辑${noun}` : `新建${noun}`
})

const rules = computed<FormRules>(() => ({
  roleName: [{ required: true, message: `请输入${isQuestion.value ? '模板名' : '角色名称'}`, trigger: 'blur' }],
  callWord: [{ required: true, message: `请输入${isQuestion.value ? '问题' : '提示词'}`, trigger: 'blur' }],
  typeId: [{ required: true, message: '请选择类别', trigger: 'change' }],
  description: [{ required: true, message: '请填写描述', trigger: 'blur' }]
}))

const reset = () => {
  formRef.value?.resetFields()
  formRef.value?.clearValidate()
  form.roleName = ''
  form.callWord = ''
  form.typeId = ''
  form.description = ''
  form.icon = ICONS[0]
  form.toolCodes = []
  form.bundleIds = []
  editing.value = null
}

const openConfig = (row?: PromptConfig) => {
  editing.value = row ?? null
  if (row) {
    form.roleName = row.roleName
    form.callWord = row.callWord
    form.typeId = row.typeId
    form.description = row.description
    form.icon = row.icon
    form.toolCodes = [...(row.toolCodes ?? [])]
    form.bundleIds = [...(row.bundleIds ?? [])]
  } else if (props.types.length) {
    form.typeId = props.types[0].id
    form.icon = '⚖️'
    form.toolCodes = []
    form.bundleIds = []
  }
  void loadTools()
  visible.value = true
}

const submit = async () => {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return
  saving.value = true
  try {
    const body: UpsertPromptConfigBody = {
      kind: effectiveKind.value,
      roleName: form.roleName,
      callWord: form.callWord,
      typeId: form.typeId,
      description: form.description,
      icon: form.icon,
      // 提问模板不挂工具；后端也会拒绝非空选择（这里传空是明确的"清空"）。
      toolCodes: isQuestion.value ? [] : [...form.toolCodes],
      bundleIds: isQuestion.value ? [] : [...form.bundleIds]
    }
    const savedConfig = editing.value
      ? await promptsApi.updatePromptConfig(editing.value.id, body)
      : await promptsApi.createPromptConfig(body)
    ElMessage.success('已保存')
    visible.value = false
    emit('saved', savedConfig)
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '保存失败')
  } finally {
    saving.value = false
  }
}

defineExpose({ openConfig })
</script>

<style scoped>
.icons {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-xs);
}

.icon-btn {
  width: calc(var(--space-lg) + var(--space-xs));
  height: calc(var(--space-lg) + var(--space-xs));
  border: 1px solid var(--color-rule);
  border-radius: var(--radius);
  background: var(--color-surface);
  font-size: var(--text-md);
  cursor: pointer;
  transition: border-color var(--dur-micro) var(--ease-out),
    background-color var(--dur-micro) var(--ease-out);
}

.icon-btn:hover:not(.on) {
  background: var(--color-hover);
}

.icon-btn.on {
  border-color: var(--color-accent);
  background: var(--color-accent-soft);
}

.tool-box {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  width: 100%;
}

.bundle-select {
  width: 100%;
}
</style>
