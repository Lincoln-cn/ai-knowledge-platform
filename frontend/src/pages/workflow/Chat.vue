<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getAssistant } from '@/api/assistants'
import {
  chatWorkflow,
  resumeWorkflowChat,
  type WorkflowChatForm,
  type WorkflowChatResult,
} from '@/api/workflow'
import type { Assistant } from '@/api/assistants'

/**
 * 编排应用的真实对话（0.19.1 C）。
 *
 * 为什么单独一页而不是复用 /conversation：问答页的骨架是 SSE 逐字流，而编排应用
 * 跑完整张图才有一个 reply；共用一套状态机只会让「生成中/首字」这些读数变成假的。
 * 这一页只做三件事：跑一轮、暂停时收表单、恢复后接着跑。
 */

const route = useRoute()
const router = useRouter()
const appId = computed(() => String(route.query.appId ?? ''))
const app = ref<Assistant | null>(null)
const loading = ref(true)
const sending = ref(false)
const conversationId = ref<string | null>(null)
const messages = ref<Array<{ role: 'user' | 'assistant' | 'system'; text: string; error?: boolean }>>([])
const draft = ref('')
let paused: WorkflowChatResult | null = null

const form = reactive<Record<string, string>>({})
const formSpec = ref<WorkflowChatForm | null>(null)
const submitError = ref('')
const streamEl = ref<HTMLElement | null>(null)
const formEl = ref<HTMLElement | null>(null)

const FORM_PROMPT = '请先填写下面的表单，提交后从这里继续。'

/** 只有追问节点允许「跳过」，表单的必填字段不能靠跳过绕过。 */
const skippable = computed(() => paused?.pausedType === 'QUESTION_NODE')

const title = computed(() => app.value?.name || '编排应用')

onMounted(async () => {
  if (!appId.value) {
    ElMessage.error('缺少应用 id，请从应用管理重新进入')
    return
  }
  try {
    app.value = await getAssistant(appId.value)
  } catch {
    ElMessage.error('应用读不出来，或你当前身份看不见它')
  } finally {
    loading.value = false
  }
})

const send = async () => {
  const question = draft.value.trim()
  if (!question || sending.value || !appId.value) return
  draft.value = ''
  messages.value.push({ role: 'user', text: question })
  sending.value = true
  try {
    const result = await chatWorkflow({
      appId: appId.value,
      conversationId: conversationId.value,
      question,
    })
    apply(result)
  } catch (e) {
    messages.value.push({ role: 'assistant', text: errorText(e), error: true })
  } finally {
    sending.value = false
  }
}

const apply = (result: WorkflowChatResult) => {
  conversationId.value = result.conversationId
  if (result.error) {
    // 校验没过 / 执行失败：表单不收起，错误就地显示，用户改完还能再提交。
    submitError.value = result.error
    scrollToLatest()
    return
  }
  submitError.value = ''
  messages.value.push({
    role: 'assistant',
    text: result.answer || (result.paused ? FORM_PROMPT : '（这条流程没有返回文本）'),
  })
  paused = result.paused ? result : null
  formSpec.value = result.paused ? result.form : null
  for (const key of Object.keys(form)) delete form[key]
  for (const field of result.form?.fields ?? []) form[field.key] = ''
  scrollToLatest()
}

const scrollToLatest = async () => {
  await nextTick()
  const target = formEl.value ?? streamEl.value?.lastElementChild
  target?.scrollIntoView({ behavior: 'smooth', block: 'end' })
}

const submitForm = async (skip = false) => {
  if (!paused?.executionId || !paused.conversationId || !formSpec.value) return
  if (
    !skip &&
    formSpec.value.fields.find((f) => f.required && !form[f.key]?.trim())
  ) {
    const missing = formSpec.value.fields.find((f) => f.required && !form[f.key]?.trim())
    ElMessage.warning(`请填写「${missing?.label ?? '必填项'}」`)
    return
  }
  sending.value = true
  try {
    const answer = skip ? '{}' : JSON.stringify({ ...form })
    // 表单已经提交，刚才那句“请填写表单”不再成立；用一条系统分隔线代替它，避免对话里
    // 同时出现“请填写”和“已提交”。
    const last = messages.value[messages.value.length - 1]
    if (last?.role === 'assistant' && last.text === FORM_PROMPT) messages.value.pop()
    messages.value.push({ role: 'system', text: '已提交表单' })
    const result = await resumeWorkflowChat({
      appId: appId.value,
      conversationId: paused.conversationId,
      resumeExecutionId: paused.executionId,
      formAnswer: answer,
      skip,
    })
    if (skip && !result.error) {
      messages.value.push({ role: 'system', text: '已跳过，由模型补充了这一段' })
    }
    paused = null
    formSpec.value = null
    apply(result)
  } catch (e) {
    messages.value.push({ role: 'assistant', text: errorText(e), error: true })
  } finally {
    sending.value = false
  }
}

const errorText = (e: unknown) => {
  const any = e as { message?: string; response?: { data?: { message?: string } } }
  return any?.response?.data?.message || any?.message || '流程执行失败'
}
</script>

<template>
  <div class="wf-chat">
    <header class="head">
      <div>
        <button class="back" type="button" @click="router.back()">← 返回</button>
        <h1 class="title">{{ title }}</h1>
        <p class="hint">编排应用的对话：一轮跑完整张已发布的图；需要人工填写时会在下面弹表单。</p>
      </div>
    </header>

    <div v-if="loading" class="empty">正在读取应用…</div>
    <div v-else-if="!app" class="empty">应用不存在，或你当前身份看不见它。</div>
    <template v-else>
      <div ref="streamEl" :class="['stream', { 'has-form': !!formSpec }]">
        <div v-if="!messages.length" class="empty">
          从一句具体的问题开始。流程会在已发布版本上跑，不会用画布上的草稿。
        </div>
        <div v-for="(m, i) in messages" :key="i" :class="['bubble', m.role, { error: m.error }]">
          {{ m.text }}
        </div>
      </div>

      <form v-if="formSpec" ref="formEl" class="form-card" @submit.prevent="submitForm()">
        <h2 class="form-title">{{ formSpec.title }}</h2>
        <p class="form-desc">{{ formSpec.description }}</p>
        <label v-for="field in formSpec.fields" :key="field.key" class="field">
          <span class="label">{{ field.label }}<em v-if="field.required">*</em></span>
          <el-select
            v-if="field.type === 'select'"
            v-model="form[field.key]"
            :placeholder="field.placeholder || `请选择${field.label}`"
          >
            <el-option v-for="opt in field.options" :key="opt" :label="opt" :value="opt" />
          </el-select>
          <el-input
            v-else-if="field.type === 'textarea'"
            v-model="form[field.key]"
            type="textarea"
            :rows="3"
            :placeholder="field.placeholder || `请填写${field.label}`"
          />
          <el-input
            v-else
            v-model="form[field.key]"
            :placeholder="field.placeholder || `请填写${field.label}`"
          />
        </label>
        <div class="form-actions">
          <el-button type="primary" native-type="submit" :loading="sending">提交并继续</el-button>
          <el-button v-if="skippable" :disabled="sending" @click="submitForm(true)"
            >跳过，让模型补充</el-button
          >
        </div>
      </form>

      <div class="composer">
        <el-input
          v-model="draft"
          type="textarea"
          :rows="2"
          :disabled="sending || !!formSpec"
          :placeholder="formSpec ? '请先提交上面的表单' : '输入要交给流程处理的内容，Enter 发送'"
          @keydown.enter.exact.prevent="send"
        />
        <el-button type="primary" :loading="sending" :disabled="!!formSpec" @click="send">发送</el-button>
      </div>
    </template>
  </div>
</template>

<style scoped>
.wf-chat {
  max-width: 980px;
  margin: 0 auto;
  padding: var(--space-lg) var(--space-md) 120px;
}
.head { margin-bottom: var(--space-md); }
.back { border: 0; background: none; color: var(--text-2); cursor: pointer; padding: 0; }
.title { margin: var(--space-xs) 0 0; font-size: var(--text-xl); }
.hint { margin: var(--space-xs) 0 0; color: var(--text-2); line-height: var(--leading-body); }
.stream { display: flex; flex-direction: column; gap: var(--space-sm); min-height: 220px; }
/* 表单紧跟在暂停消息后面；固定 220px 留给历史会撑出一大块空白。 */
.stream.has-form { min-height: 0; }
.empty {
  color: var(--text-3);
  text-align: center;
  padding: var(--space-xl) var(--space-md);
  line-height: var(--leading-body);
}
.bubble {
  max-width: 78%;
  padding: 10px 14px;
  border-radius: var(--radius-md);
  line-height: var(--leading-body);
  white-space: pre-wrap;
  word-break: break-word;
}
.bubble.user { align-self: flex-end; background: var(--brand-50); }
.bubble.assistant { align-self: flex-start; background: var(--bg-subtle); }
.bubble.system {
  align-self: center;
  max-width: 100%;
  padding: 0;
  background: none;
  color: var(--text-3);
  font-size: var(--text-sm);
}
.bubble.error { color: var(--danger-600); background: var(--danger-50); }
.form-card {
  margin-top: var(--space-md);
  padding: var(--space-md);
  border: 1px solid var(--brand-200);
  border-radius: var(--radius-md);
  background: var(--brand-50);
}
.form-title { margin: 0; font-size: var(--text-md); }
.form-desc { margin: var(--space-xs) 0 var(--space-md); color: var(--text-2); }
.field { display: block; margin-bottom: var(--space-sm); }
.label { display: block; margin-bottom: 4px; color: var(--text-2); font-size: var(--text-sm); }
.label em { color: var(--danger-600); font-style: normal; margin-left: 2px; }
.form-actions { margin-top: var(--space-sm); }
.form-error {
  margin: 0 0 var(--space-sm);
  padding: var(--space-xs) var(--space-sm);
  border-radius: var(--radius-sm);
  background: var(--danger-50);
  color: var(--danger-600);
  font-size: var(--text-sm);
}
.composer {
  position: fixed;
  left: 50%;
  bottom: 0;
  transform: translateX(-50%);
  width: min(980px, 100%);
  padding: var(--space-sm) var(--space-md) var(--space-md);
  background: var(--bg);
  border-top: 1px solid var(--border);
  display: flex;
  gap: var(--space-sm);
  align-items: flex-end;
}
</style>
