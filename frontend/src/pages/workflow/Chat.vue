<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getAssistant } from '@/api/assistants'
import { listMessages, type ChatMessage, type Conversation } from '@/api/conversations'
import HistoryPanel from '@/pages/conversation/components/HistoryPanel.vue'
import { useHistoryPanel } from '@/pages/conversation/composables/useChatSession'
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
const history = useHistoryPanel()
const loadingMessages = ref(false)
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
  await history.load(appId.value)
})

/** 打开一条历史会话：只读回放消息；下一句会在这个会话里开一轮新的流程。 */
const openConversation = async (conv: Conversation) => {
  if (sending.value || conv.id === conversationId.value) return
  loadingMessages.value = true
  conversationId.value = conv.id
  messages.value = []
  paused = null
  formSpec.value = null
  submitError.value = ''
  try {
    const page = await listMessages(conv.id, { page: -1, size: 100 })
    messages.value = page.list
      .filter((m) => m.content)
      .map((m: ChatMessage) => {
        // 0.19.1 曾经把「已提交表单」落成一条 USER 消息；回放时把它还原成系统分隔线，
        // 否则历史里会看着像用户真的发了一句话「已提交表单」。
        if (m.role === 'USER' && m.content === '已提交表单') {
          return { role: 'system' as const, text: '已提交表单' }
        }
        return {
          role: m.role === 'USER' ? 'user' as const : 'assistant' as const,
          text: m.content,
        }
      })
    scrollToLatest()
  } catch {
    ElMessage.error('这条会话的历史消息读不出来')
  } finally {
    loadingMessages.value = false
  }
}

const newConversation = () => {
  if (sending.value) return
  conversationId.value = null
  messages.value = []
  paused = null
  formSpec.value = null
  submitError.value = ''
}

const removeConversation = async (conv: Conversation) => {
  try {
    await ElMessageBox.confirm(`删除「${conv.title}」？删除后不可恢复。`, '删除会话', {
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    await history.remove(conv.id)
    if (conv.id === conversationId.value) newConversation()
  } catch {
    ElMessage.error('删除失败，请稍后重试')
  }
}

const renameConversation = async (conv: Conversation, title: string) => {
  await history.rename(conv.id, title)
}

const send = async () => {
  const question = draft.value.trim()
  if (!question || sending.value || !appId.value) return
  const isNewConversation = !conversationId.value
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
    if (isNewConversation) void history.load(appId.value)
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
  <div class="wf-page">
    <HistoryPanel
      :groups="history.groups.value"
      :loading="history.loading.value"
      :load-error="history.loadError.value"
      :active-id="conversationId"
      @select="openConversation"
      @remove="removeConversation"
      @rename="renameConversation"
      @create="newConversation"
      @reload="history.load(appId)"
    />
    <div class="wf-chat panel">
    <header class="chat-head">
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
        <div v-if="loadingMessages" class="empty">正在读历史会话…</div>
        <div v-else-if="!messages.length" class="empty">
          <div class="empty-title">开始提问</div>
          <p class="micro muted">
            从一句具体的问题开始。流程会在已发布版本上跑，不会用画布上的草稿。
          </p>
        </div>
        <template v-for="(m, i) in messages" :key="i">
          <div v-if="m.role === 'system'" class="system-line">{{ m.text }}</div>
          <article v-else class="msg" :class="m.role">
            <span v-if="m.role === 'assistant'" class="avatar" aria-hidden="true">AI</span>
            <header class="msg-head">
              <span class="label">{{ m.role === 'user' ? '提问' : '回答' }}</span>
              <span v-if="m.role === 'assistant'" class="bot-name tiny muted ellipsis">{{ title }}</span>
            </header>
            <div class="msg-body" :class="{ error: m.error }">{{ m.text }}</div>
          </article>
        </template>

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
      </div>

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
  </div>
</template>

<style scoped>
/* 铺满工作区：与 /conversation 一样由父级给高度，页内自己滚动，不让整页滚 */
.wf-page {
  height: 100%;
  min-height: 0;
  padding: var(--space-sm);
  display: grid;
  grid-template-columns: minmax(0, 14rem) minmax(0, 1fr);
  gap: var(--space-sm);
  align-items: stretch;
}
.wf-page :deep(.history) {
  position: static;
  height: 100%;
  max-height: none;
}
.wf-chat {
  min-width: 0;
  min-height: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
@media (max-width: 960px) {
  .wf-page {
    height: auto;
    min-height: 100%;
    grid-template-columns: minmax(0, 1fr);
  }
  .wf-page :deep(.history) {
    height: auto;
    max-height: 260px;
  }
  .wf-chat {
    height: auto;
    min-height: 70vh;
  }
}

/* 标题区：会话页是 TopBar + 消息面板，这里用同一条细分隔线把「这是哪个应用」与消息分开 */
.chat-head {
  padding: var(--space-md) var(--space-lg);
  border-bottom: 1px solid var(--color-rule);
}
.back {
  border: 0;
  background: none;
  color: var(--color-ink-2);
  cursor: pointer;
  padding: 0;
  font-size: var(--text-sm);
}
.back:hover { color: var(--color-accent); }
.title { margin: var(--space-xs) 0 0; font-size: var(--text-xl); }
.hint { margin: var(--space-xs) 0 0; color: var(--color-ink-2); line-height: var(--leading-body); }

/* 消息区：与 /conversation 的 MessageList 同一套尺寸与颜色，避免「同一个平台两种聊天」 */
.stream {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--space-md);
  padding: var(--space-md) var(--space-lg);
}
.stream.has-form { min-height: 0; }

.empty {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
  gap: var(--space-xs);
  color: var(--color-ink-2);
  text-align: center;
  padding: var(--space-xl) var(--space-md);
  line-height: var(--leading-body);
}
.empty-title { font-size: var(--text-lg); color: var(--color-ink); }

.system-line {
  align-self: center;
  color: var(--color-ink-2);
  font-size: var(--text-xs);
  text-align: center;
}

.msg {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  align-items: flex-start;
}
.msg.user { align-items: flex-end; }
.msg.assistant { position: relative; padding-left: 38px; }
.msg.user { padding-left: 0; }

/* 助手头像：与 MessageList 的蓝圆 + AI 一致 */
.avatar {
  position: absolute;
  top: 0;
  left: 0;
  width: 26px;
  height: 26px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--color-accent);
  color: var(--color-accent-ink);
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  letter-spacing: 0.02em;
  user-select: none;
}

.msg-head {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  min-height: 20px;
}
.msg.user .msg-head { justify-content: flex-end; }
.label {
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  letter-spacing: 0.06em;
  color: var(--color-ink-2);
  text-transform: uppercase;
}
.bot-name { max-width: 180px; }

.msg-body {
  max-width: min(860px, 82%);
  width: fit-content;
  padding: var(--space-sm) var(--space-md);
  border-radius: var(--radius-lg);
  background: var(--color-sunken);
  line-height: var(--leading-body);
  white-space: pre-wrap;
  word-break: break-word;
}
.msg.user .msg-body {
  background: var(--color-accent-soft);
  color: var(--color-ink);
  font-weight: 500;
  border-top-right-radius: var(--radius-sm);
}
.msg.assistant .msg-body { border-top-left-radius: var(--radius-sm); }
.msg-body.error {
  background: var(--color-danger-soft, var(--color-sunken));
  color: var(--color-danger, var(--color-ink));
}

/* 表单是流程的一部分：用与消息同一档的 sunken 底，不再用整块品牌色靠「卡片感」抢视线 */
.form-card {
  max-width: 860px;
  margin-top: var(--space-xs);
  padding: var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-lg);
  background: var(--color-sunken);
}
.form-title { margin: 0; font-size: var(--text-md); }
.form-desc { margin: var(--space-xs) 0 var(--space-md); color: var(--color-ink-2); }
.field { display: block; margin-bottom: var(--space-sm); }
.label {
  display: block;
  margin-bottom: 4px;
  color: var(--color-ink-2);
  font-size: var(--text-sm);
}
.label em { color: var(--color-danger, var(--danger-600)); font-style: normal; margin-left: 2px; }
.form-actions { margin-top: var(--space-sm); }
.form-error {
  margin: 0 0 var(--space-sm);
  padding: var(--space-xs) var(--space-sm);
  border-radius: var(--radius-sm);
  background: var(--color-danger-soft, var(--danger-50));
  color: var(--color-danger, var(--danger-600));
  font-size: var(--text-sm);
}

.composer {
  flex-shrink: 0;
  padding: var(--space-sm) var(--space-lg) var(--space-md);
  background: var(--color-surface);
  border-top: 1px solid var(--color-rule);
  display: flex;
  gap: var(--space-sm);
  align-items: flex-end;
}
.composer :deep(.el-textarea__inner) {
  background: var(--color-sunken);
  box-shadow: none;
  border: 1px solid transparent;
  border-radius: var(--radius-lg);
  padding: var(--space-sm) var(--space-md);
  resize: none;
}
.composer :deep(.el-textarea__inner:focus) {
  border-color: var(--color-accent);
}
</style>
