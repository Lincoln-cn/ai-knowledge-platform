<template>
  <div ref="scroller" class="msg-list scroll-y">
    <div v-if="loading" class="state">
      <p class="micro muted">加载消息…</p>
    </div>

    <div v-else-if="loadError" class="notice err">
      <div><b>加载失败：</b>{{ loadError.reason }}</div>
      <div v-if="loadError.hint" class="micro">{{ loadError.hint }}</div>
      <el-button size="small" class="mt8" @click="emit('retry')">重试</el-button>
    </div>

    <!-- 空态：两栏（左字右图）。图在右侧用的是消息列本来就留空的负空间
         （正文 max-width 860px），左缘与 QUERY/ANSWER 标签对齐。 -->
    <div v-else-if="!messages.length" class="empty empty-split">
      <div class="empty-copy">
        <div class="empty-title">开始提问</div>
        <p class="micro muted">{{ emptyText }}</p>
      </div>
      <EmptyArt kind="retrieval" />
    </div>

    <template v-else>
      <!-- 长会话：还有更早的一页时给出口，不再把早期消息永久截断 -->
      <div v-if="hasEarlier" class="earlier-bar">
        <el-button size="small" :loading="loadingEarlier" @click="emit('load-earlier')">
          加载更早消息
        </el-button>
      </div>
      <template v-for="(msg, mi) in messages" :key="msg.id">
        <hr v-if="mi > 0" class="rule-2 msg-rule" />
        <article
          class="msg"
          :class="[msg.role, { focused: highlightId === msg.id }]"
          :data-message-id="msg.id"
        >
          <!--
            ★ 助手头像圆圈（`05 §4.1` 的线框里就有：蓝色圆 + 「AI」）。

            ★★ 用绝对定位而不是把消息内容包一层两列栅格：
              这个组件里一条消息有 4 个平级块（head / body / suggestions / actions），
              包一层会牵动全部选择器与间距；而头像只是"贴在左边的一个装饰"，
              给 `.msg.ASSISTANT` 一个左内边距、把圆圈绝对定位进那块留白里就够。
          -->
          <span v-if="msg.role !== 'USER'" class="avatar" aria-hidden="true">AI</span>
          <header class="msg-head">
            <!--
              ★ 开场白标「开场白」而不是「回答」（#286）：它与回答同样落在助手那一侧，
                但它不是模型这一次生成的 —— 让用户能一眼看出"这句话是配置好的"。
              ★ 三个标签都写中文：`PROLOGUE` / `QUERY` / `ANSWER` 是数据里的枚举值，
                把它们印在界面上等于让用户读我们的字段名。
            -->
            <span class="label">{{
              msg.kind === 'PROLOGUE' ? '开场白' : msg.role === 'USER' ? '提问' : '回答'
            }}</span>
            <span v-if="msg.role !== 'USER' && botIcon" class="bot-name tiny muted ellipsis">{{ botIcon }}</span>
            <span v-if="msg.status === 'GENERATING'" class="stat">
              <span class="dot ok" /><span class="tiny muted">生成中</span>
            </span>
            <span v-else-if="msg.status === 'STOPPED'" class="stat">
              <span class="dot warn" /><span class="tiny muted">已停止</span>
            </span>
            <span v-else-if="msg.status === 'FAILED'" class="stat">
              <span class="dot err" /><span class="tiny muted">失败</span>
            </span>
          </header>

          <div class="msg-body">
            <template v-if="msg.role === 'USER'">
              <div class="user-text">{{ msg.content }}</div>
              <div v-if="attsOf(msg).length" class="msg-atts">
                <span v-for="a in attsOf(msg)" :key="a.id" class="msg-att">
                  <span class="att-name ellipsis">{{ a.name }}</span>
                  <span class="att-size num faint">{{ formatBytes(a.size) }}</span>
                </span>
              </div>
            </template>
            <template v-else>
              <div v-if="msg.status === 'GENERATING' && !msg.content" class="thinking">
                <span class="dot ok" />
                <span class="micro muted">正在检索并生成…</span>
              </div>
              <!-- 空回答：给提示，不渲染一片空白还照出操作条 -->
              <div v-else-if="isEmptyAnswer(msg)" class="empty-answer notice warn">
                <div><b>本次没有返回内容。</b></div>
                <div v-if="msg.failHint" class="micro">{{ msg.failHint }}</div>
                <div class="fail-actions">
                  <el-button size="small" type="primary" @click="emit('regenerate', msg)">
                    重新生成
                  </el-button>
                </div>
              </div>
              <AnswerBody
                v-else
                :text="msg.content"
                :streaming="msg.status === 'GENERATING'"
                @cite="(n) => emit('cite', msg, n)"
              />

              <div v-if="msg.status === 'FAILED'" class="fail-box notice err">
                <div><b>生成失败：</b>{{ msg.failReason || '未知原因' }}</div>
                <div v-if="msg.failHint" class="micro">{{ msg.failHint }}</div>
                <div class="fail-actions">
                  <el-button size="small" type="primary" @click="emit('regenerate', msg)">
                    重新生成
                  </el-button>
                </div>
              </div>
            </template>
          </div>

          <!--
            智能体任务（`0.11.0` · A5）：把这一轮当成一张可读的任务清单 —— 每个工具步骤
            是一条可勾选的项，返回即勾上；任务关闭（成功/失败/取消）后按真实结果收尾。
            ★ 过程态，刷新后消失；落库的是 `tk_task` 那一行。
          -->
          <div v-if="taskOf(msg)" class="task-panel" :class="taskOf(msg)?.status.toLowerCase()">
            <header class="task-head">
              <div class="task-head-left">
                <span class="task-title">任务清单</span>
                <span class="task-badge">{{
                  TASK_LABELS[taskOf(msg)?.status ?? ''] ?? taskOf(msg)?.status
                }}</span>
              </div>
              <div class="task-head-right">
                <span v-if="(taskOf(msg)?.totalSteps ?? 0) > 0" class="task-step">
                  第 {{ taskOf(msg)?.step }}/{{ taskOf(msg)?.totalSteps }} 步
                </span>
                <span v-else-if="taskOf(msg)?.status === 'RUNNING'" class="task-step">规划中…</span>
                <button
                  v-if="taskOf(msg)?.status === 'PAUSED'"
                  type="button"
                  class="task-action"
                  @click="emit('resumeTask', msg)"
                >
                  继续
                </button>
                <button
                  v-if="taskOf(msg)?.status === 'SUCCEEDED'"
                  type="button"
                  class="task-action"
                  @click="emit('artifacts', msg)"
                >
                  查看产物
                </button>
              </div>
            </header>

            <div class="task-progress" aria-hidden="true">
              <span class="task-progress-fill" :style="{ width: `${taskPercent(msg)}%` }" />
            </div>

            <ul v-if="stepsOf(msg).length" class="task-list">
              <li
                v-for="step in stepsOf(msg)"
                :key="step.callId"
                class="task-item"
                :class="step.status.toLowerCase()"
              >
                <span class="task-check" aria-hidden="true">
                  <svg
                    v-if="step.status === 'SUCCEEDED'"
                    viewBox="0 0 16 16"
                    width="10"
                    height="10"
                  >
                    <path
                      d="M2.5 8.5 6.2 12l7.3-8"
                      fill="none"
                      stroke="currentColor"
                      stroke-width="2.2"
                      stroke-linecap="round"
                      stroke-linejoin="round"
                    />
                  </svg>
                  <span v-else-if="step.status === 'CALLING'" class="task-spinner" />
                  <span v-else class="task-mark">!</span>
                </span>
                <span class="task-item-main">
                  <span class="task-item-name">{{ step.toolName }}</span>
                  <span v-if="step.summary" class="task-item-summary">{{ step.summary }}</span>
                </span>
                <span class="task-item-meta">
                  {{ STEP_LABELS[step.status] }}
                  <span v-if="step.durationMs != null" class="num faint">
                    · {{ step.durationMs }}ms
                  </span>
                </span>
              </li>
            </ul>

            <div v-else class="task-planning">
              <span class="task-spinner" aria-hidden="true" />
              <span>正在拆解这一步要做什么…</span>
            </div>

            <footer v-if="taskClosed(msg)" class="task-foot">
              <span>任务已关闭</span>
              <span v-if="taskOf(msg)?.status === 'SUCCEEDED'" class="task-complete">
                全部步骤已完成
              </span>
              <span v-else class="task-incomplete">未全部完成，可查看过程后再决定下一步</span>
            </footer>
          </div>

          <!--
            工具调用过程（`0.10.x` · S4）：只让「这一步在发生」可见，不挡正文。
            ★ 过程态不落库，刷新后消失 —— 它不是"历史记录"，这里不做持久化承诺。
          -->
          <div v-if="stepsOf(msg).length && !taskOf(msg)" class="tool-steps">
            <div v-for="step in stepsOf(msg)" :key="step.callId" class="tool-step">
              <span class="tool-name">{{ step.toolName }}</span>
              <span class="tool-status" :class="step.status.toLowerCase()">
                {{ STEP_LABELS[step.status] }}
              </span>
              <span v-if="step.durationMs != null" class="num faint">{{ step.durationMs }}ms</span>
              <span v-if="step.summary" class="tool-summary ellipsis">{{ step.summary }}</span>
            </div>
          </div>

          <!--
            引用来源：空应用 / 无引用时不显示。
            ★ 开场白不显示引用区（#286）：它没经过检索，`refs` 恒为 null —— 这一条是显式的，
              不靠"refs 恰好为空"，否则以后有人给开场白塞引用就会静默渲染出一个来源块。
          -->
          <div
            v-if="msg.role !== 'USER' && msg.kind !== 'PROLOGUE' && msg.refs?.length"
            class="ref-block"
          >
            <!-- ★ 原来是英文 `SOURCES`。这个产品里其他地方都用中文（「引用」「知识库」），
                 一个英文栏目名会让人以为它是品牌/产品名，而不是"这里是出处的意思"。 -->
            <div class="label">引用资料 <span class="num">{{ msg.refs.length }}</span> 条</div>
            <div class="ref-chips">
              <button
                v-for="ref in msg.refs"
                :key="ref.index"
                type="button"
                class="ref-chip"
                :class="{ active: activeRefIndex === ref.index }"
                :title="`${ref.title || ref.docName} · ${ref.kbName} · 相似度 ${ref.score.toFixed(2)}（0–1，越高越接近问题）`"
                @click="emit('cite', msg, ref.index)"
              >
                <span class="num">[{{ ref.index }}]</span>
                <span class="ref-name ellipsis">{{ ref.docName }}</span>
                <span class="num score">{{ ref.score.toFixed(2) }}</span>
              </button>
            </div>
          </div>

          <!--
            零引用说明（`notice` 契约字段）：后端只在"这一轮零引用"时给一句原因。
            ★ 三个条件缺一不可：`refs` 是**空数组**（明确零命中，不是 `null` = "引用从没到过"）、
              且后端真的给了话。缺任何一个都不显示 —— 宁可什么都不说，也不许前端自己编一句
              "可能是因为没开召回"（面向用户的原因只能来自后端）。
          -->
          <!--
            引用说明：零命中时说"为什么没有引用"，有引用时也可能说"因为太长省略了几条"。
            ★ 两种情况都必须显示 —— 后者若被吞掉，用户看到 2 条引用却不知道自己问的那份
              文档被省下去了，只会以为"没检到"。
          -->
          <div
            v-if="msg.role !== 'USER' && msg.kind !== 'PROLOGUE' && msg.refs && noticeOf(msg)"
            class="ref-notice"
          >
            <span class="ref-notice-label">
              {{ msg.refs.length === 0 ? '本轮无引用' : '引用有省略' }}
            </span>
            <span class="ref-notice-text">{{ noticeOf(msg) }}</span>
          </div>

          <!--
            操作条：空回答只留提示内的「重新生成」，不照常出整条。
            ★ 开场白没有操作条（#286）：赞/踩/重新生成/分享/继续 全都只对"模型这一轮的回答"成立。
              后端另有第二道网（`Message#rate` / `prepareRegenerate` 对 PROLOGUE 抛 400）。
          -->
          <div
            v-if="
              msg.role !== 'USER' &&
              msg.kind !== 'PROLOGUE' &&
              msg.status !== 'GENERATING' &&
              !isEmptyAnswer(msg)
            "
            class="actions"
          >
            <button type="button" class="act" @click="emit('copy', msg)">复制</button>
            <template v-if="!publicMode">
              <button
                type="button"
                class="act"
                :class="{ on: msg.feedback === 'UP' }"
                @click="emit('feedback', msg, 'UP')"
              >
                赞
              </button>
              <button
                type="button"
                class="act"
                :class="{ on: msg.feedback === 'DOWN' }"
                @click="emit('feedback', msg, 'DOWN')"
              >
                踩
              </button>
            </template>
            <button type="button" class="act" @click="emit('regenerate', msg)">重新生成</button>
            <button
              v-if="canShare"
              type="button"
              class="act"
              @click="emit('share', msg)"
            >分享</button>
            <template v-if="msg.status === 'STOPPED'">
              <button type="button" class="act" @click="emit('continue', msg)">继续</button>
            </template>
            <span v-if="msg.tokens" class="meta num faint">
              {{ msg.tokens }} tokens · {{ (msg.durationMs / 1000).toFixed(1) }}s
            </span>
          </div>

          <!-- 推荐问题（「猜你想问」） -->
          <div v-if="msg.role !== 'USER' && msg.suggestions?.length && isLast(msg)" class="suggestions">
            <div class="sug-head">
              <span class="sug-label">猜你想问</span>
              <span class="sug-rule" aria-hidden="true" />
              <span class="sug-hint">点一下直接提问</span>
            </div>
            <div class="chips">
              <button
                v-for="s in msg.suggestions"
                :key="s"
                type="button"
                class="chip"
                @click="emit('suggest', s)"
              >
                <span class="chip-text">{{ s }}</span>
                <span class="chip-go" aria-hidden="true">→</span>
              </button>
            </div>
          </div>
        </article>
      </template>
    </template>
  </div>
</template>

<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import type { ChatAttachment, ChatMessage } from '@/api/conversations'
import AnswerBody from './AnswerBody.vue'
import EmptyArt from '@/components/EmptyArt.vue'
import { formatBytes, isEmptyAnswer, type ToolStep } from '../composables/useChatSession'
import type { TaskProgress } from '@/api/stream-types'

const props = defineProps<{
  messages: ChatMessage[]
  loading?: boolean
  loadError?: { reason: string; hint?: string } | null
  emptyText?: string
  botIcon?: string
  publicMode?: boolean
  activeRefIndex?: number | null
  /** 分享入口显隐（权限点：conversation:share） */
  canShare?: boolean
  /**
   * 还有更早的消息可加载 / 正在加载。
   *
   * ⚠️ 这两个 prop 与下面的 `load-earlier` emit 是**补上的**：
   * 上一轮 agent 在重构中途被取消，只改了模板与 composable，
   * 漏了本文件的 props/emits 与父组件接线 ⇒ `vue-tsc` 报三处 TS2339/TS2345。
   * 实现都在 `useChatSession`（`hasEarlier` / `loadingEarlier` / `loadEarlier`），这里只做接线。
   */
  hasEarlier?: boolean
  loadingEarlier?: boolean
}>()

const emit = defineEmits<{
  cite: [msg: ChatMessage, index: number]
  copy: [msg: ChatMessage]
  feedback: [msg: ChatMessage, type: 'UP' | 'DOWN']
  regenerate: [msg: ChatMessage]
  continue: [msg: ChatMessage]
  share: [msg: ChatMessage]
  suggest: [text: string]
  retry: []
  'load-earlier': []
  /** 续跑被暂停的智能体任务（0.11.0 · A6） */
  resumeTask: [msg: ChatMessage]
  /** 打开这一轮任务写出的产物（0.12） */
  artifacts: [msg: ChatMessage]
}>()

const scroller = ref<HTMLElement>()

/** 契约 ChatMessage.attachments 为可选；缺省空数组 */
const attsOf = (msg: ChatMessage): ChatAttachment[] =>
  ((msg as ChatMessage & { attachments?: ChatAttachment[] }).attachments ?? [])

/**
 * 零命中原因（`refsNotice`）—— 与 `attachments` 同一处境：**契约里没有它**，
 * 是对话页在流式过程里挂在消息对象上的本地扩展字段（见 `useChatSession` 的 `ChatMessageEx`）。
 * 所以按同一种写法取，不往 `@/api/conversations` 的契约里加后端不返回的字段。
 */
const noticeOf = (msg: ChatMessage): string | null =>
  (msg as ChatMessage & { refsNotice?: string | null }).refsNotice ?? null

/** 智能体任务进度（`0.11.0` · A5）：同为本地扩展字段，契约里没有 */
const taskOf = (msg: ChatMessage): TaskProgress | null =>
  (msg as ChatMessage & { task?: TaskProgress }).task ?? null

/** 任务关闭后不再滚动进度：成功 100%，其余按实际步数封顶 99%，不制造“还在跑”的错觉 */
const taskClosed = (msg: ChatMessage) => {
  const status = taskOf(msg)?.status
  return status === 'SUCCEEDED' || status === 'FAILED' || status === 'CANCELLED'
}

const taskPercent = (msg: ChatMessage) => {
  const task = taskOf(msg)
  if (!task) return 0
  if (task.status === 'SUCCEEDED') return 100
  if (!task.totalSteps) return task.status === 'RUNNING' ? 8 : 0
  const value = Math.round((task.step / task.totalSteps) * 100)
  return taskClosed(msg) ? Math.min(value, 99) : Math.min(value, 100)
}

/** 任务五态的人话（与 `tk_task.status` 同一套取值） */
const TASK_LABELS: Record<string, string> = {
  RUNNING: '进行中',
  PAUSED: '已暂停',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消'
}

/** 工具调用过程态（`0.10.x` · S4）：同为本地扩展字段，契约里没有 */
const stepsOf = (msg: ChatMessage): ToolStep[] =>
  (msg as ChatMessage & { toolProgress?: ToolStep[] }).toolProgress ?? []

/** 五态的人话；`CALLING` 是"已经请求、结果还没回" */
const STEP_LABELS: Record<ToolStep['status'], string> = {
  CALLING: '执行中',
  SUCCEEDED: '已返回',
  FAILED: '失败',
  DENIED: '被拦下',
  TIMEOUT: '超时',
  CANCELLED: '已取消'
}

const isLast = (msg: ChatMessage) => msg.id === props.messages[props.messages.length - 1]?.id

const scrollToBottom = (smooth = true) => {
  const el = scroller.value
  if (!el) return
  el.scrollTo({ top: el.scrollHeight, behavior: smooth ? 'smooth' : 'auto' })
}

/**
 * 深链定位：滚到目标消息并短暂高亮（与 assistants `?focus=` 同一手法）。
 * 找不到目标时静默留在原地 —— 消息可能已被删，页面仍有可读内容。
 */
const highlightId = ref('')
const scrollToMessage = (id: string) => {
  const el = scroller.value
  if (!el) return
  const target = el.querySelector(`[data-message-id="${id}"]`)
  if (!target) return
  target.scrollIntoView({ behavior: 'smooth', block: 'center' })
  highlightId.value = id
  window.setTimeout(() => {
    if (highlightId.value === id) highlightId.value = ''
  }, 2600)
}

watch(
  () => props.messages.map((m) => (m.content ?? '').length + m.status).join('|'),
  async () => {
    await nextTick()
    scrollToBottom(false)
  }
)

watch(
  () => props.messages.length,
  async () => {
    await nextTick()
    scrollToBottom()
  }
)

/**
 * 推荐追问到达时再滚一次。
 *
 * ★ 为什么需要：追问是**回答完成之后**才拉回来的（`done` 后再请求一次，见 `useChatSession`），
 * 那时上面那两个 watch 都已经跑完了 —— 于是"猜你想问"那一排会贴在消息区下沿、被输入框压住，
 * 用户只看到半行标题。这不是样式问题，是**内容到达时机**问题。
 */
watch(
  () => props.messages.reduce((n, m) => n + (m.suggestions?.length ?? 0), 0),
  async () => {
    await nextTick()
    scrollToBottom()
  }
)

/**
 * 「回到原句」：滚回**这条回答**里正文的 `[N]` 角标，并让它短暂亮一下。
 *
 * ★★ 为什么必须按 `messageId` 定位、不能像 `AnswerBody#scrollToCite` 那样 `document.querySelector`：
 *   那个选择器只按 `data-ref` 找人，而一页里 N 条回答可能各有一个 `[1]` ⇒ 会滚到**别人的**引用上，
 *   而且不会报错（`#91` 同族：两端各自都对，接缝错了）。所以这里带 `data-message-id` 收窄。
 *
 * ★ 高亮用**临时 class**而不是状态：`.cite` 是 `v-html` 出来的节点，改状态要走字符串重渲染，
 *   为一次 1.6 秒的提示不值当；而"有没有亮"这件事闸门要能读到，所以 class 名必须稳定（见 `cite-flash`）。
 */
const scrollToCite = (messageId: string, index: number) => {
  const el = scroller.value
  if (!el) return
  const cite = el.querySelector(
    `[data-message-id="${messageId}"] .cite[data-ref="${index}"]`
  ) as HTMLElement | null
  if (!cite) return
  cite.scrollIntoView({ behavior: 'smooth', block: 'center' })
  cite.classList.add('cite-flash')
  window.setTimeout(() => cite.classList.remove('cite-flash'), 1600)
}

defineExpose({ scrollToBottom, scrollToMessage, scrollToCite })
</script>

<style scoped>
.msg-list {
  flex: 1;
  min-height: 0;
  padding: var(--space-md) var(--space-lg);
  display: flex;
  flex-direction: column;
  gap: 0;
}

.msg-rule {
  margin: var(--space-md) 0;
}

.msg {
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  /* ★ 左右对话式：助手贴左、用户贴右（`05 §4.1` 的线框） */
  align-items: flex-start;
}

.msg.USER {
  align-items: flex-end;
}

/*
 * 助手头像（`05 §4.1` 线框里那个蓝色圆 + 「AI」）。
 *
 * ★ 绝对定位到左侧留白里 —— 见模板里的注释：包一层两列栅格会牵动这个组件里
 *   全部四个平级块（head / body / suggestions / actions）的选择器与间距。
 * ★ 直径 26px 与 `.msg-head` 的 20px 行高对齐：圆圈顶边压住标题行，视觉上"这是谁说的"。
 */
.msg.ASSISTANT {
  position: relative;
  padding-left: 38px;
}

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

/* 用户一侧没有头像，内边距归零（否则右侧气泡会莫名偏左 38px） */
.msg.USER {
  padding-left: 0;
}

/* 深链定位到的那条消息：滚动到视野内后短暂描边，让人看见「落在了哪一个」 */
.msg.focused {
  outline: 2px solid var(--color-accent);
  outline-offset: 2px;
}

/*
 * 「回到原句」落到的那枚角标：临时亮一下（`scrollToCite` 加、1.6 秒后摘）。
 * ★ 选择器必须走 `:deep` —— `.cite` 是 `AnswerBody` 里 `v-html` 出来的，
 *   不在本组件的 scoped 作用域里，直接写 `.cite-flash` 会**永远不生效而没有任何报错**。
 * ★ 用 `outline` 而不是 `background`：高亮不能改变文字排版，否则"跳过去"的瞬间正文会跳动。
 */
.msg-body :deep(.cite-flash) {
  outline: 2px solid var(--color-accent);
  outline-offset: 1px;
  border-radius: 2px;
}

/* 角色行：mono 小标签，替代左右气泡 */
.msg-head {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  min-height: 20px;
}

/* 用户一侧：状态/操作栏贴右（气泡在右，标签也该在右） */
.msg.USER .msg-head {
  justify-content: flex-end;
}

.bot-name {
  max-width: 180px;
}

.stat {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
}

/*
 * 气泡（`05 §4.1` 线框：用户是浅蓝底圆角块贴右，助手是浅灰底贴左）。
 *
 * ★ 宽度上限按"可读行宽"给：助手回答可能很长，铺满 1180px 会很难读；
 *   用户提问通常很短，用 `fit-content` 让它自然收缩成一块。
 * ★ 圆角用工程里的 `--radius-lg`（8px）——与 `.panel` 同一档，不新造值。
 */
.msg-body {
  max-width: min(860px, 78%);
  width: fit-content;
  padding: var(--space-sm) var(--space-md);
  border-radius: var(--radius-lg);
  background: var(--color-sunken);
}

.msg.USER .msg-body {
  background: var(--color-accent-soft);
}

/* 助手一侧的"角"压在左上、用户一侧压在右上 —— 气泡贴住它那一侧的边 */
.msg .msg-body {
  border-top-left-radius: var(--radius-sm);
}

.msg.USER .msg-body {
  border-top-left-radius: var(--radius-lg);
  border-top-right-radius: var(--radius-sm);
}

/* 提问：墨色更重，像仪器输入读数 */
.msg.user .msg-body {
  color: var(--color-ink);
  font-weight: 500;
}

.msg.user .msg-head .label {
  color: var(--color-ink-2);
}

.user-text {
  font-size: var(--text-sm);
  line-height: var(--leading-body);
  white-space: pre-wrap;
  word-break: break-word;
}

.msg-atts {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2xs);
  margin-top: var(--space-xs);
}

.msg-att {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
  max-width: 280px;
  background: var(--color-sunken);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius);
  padding: var(--space-3xs) var(--space-xs);
  font-size: var(--text-2xs);
  line-height: var(--leading-tight);
  color: var(--color-ink-2);
}

.msg-att .att-name {
  max-width: 160px;
}

.empty-answer {
  max-width: 860px;
}

.thinking {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
}

.fail-box {
  margin-top: var(--space-xs);
}

.fail-actions {
  margin-top: var(--space-xs);
}

.mt8 {
  margin-top: var(--space-xs);
}

.state {
  padding: var(--space-lg);
  text-align: center;
}

/* 空态两栏：把全局 .empty 的居中排布换成左起的两栏。
   padding 归零 —— 左缘要与消息列（QUERY / ANSWER 标签）严格对齐，
   否则整个空态会比正文右移一格。 */
.empty-split {
  flex: 1;
  min-height: 0;
  flex-direction: row;
  align-items: center;
  justify-content: flex-start;
  gap: var(--space-xl);
  padding: 0;
  text-align: left;
}

.empty-copy {
  /* 本组件的行宽旋钮（页面上没有测度令牌；写成一个局部变量而不是散落数值） */
  --empty-copy-measure: 380px;

  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  max-width: var(--empty-copy-measure);
}

/* 智能体任务（0.11.0）：一张可读的清单，而不是一行进度徽标。
   每个工具步骤是一行，返回即勾上；关闭后按真实结果收尾（成功全勾、失败/取消留空心）。 */
.task-panel {
  max-width: 860px;
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-lg);
  background: var(--color-surface);
  overflow: hidden;
}

.task-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  padding: var(--space-2xs) var(--space-sm);
  background: var(--color-sunken);
}
.task-head-left,
.task-head-right {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  min-width: 0;
}
.task-title {
  font-size: var(--text-xs);
  font-weight: 600;
  color: var(--color-ink);
}
.task-badge {
  padding: 1px var(--space-3xs);
  border-radius: var(--radius-xs);
  background: var(--color-surface);
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.task-panel.succeeded .task-badge {
  color: var(--color-ok);
}
.task-panel.failed .task-badge,
.task-panel.cancelled .task-badge {
  color: var(--color-danger);
}
.task-step {
  color: var(--color-muted);
  font-size: var(--text-2xs);
  white-space: nowrap;
}
.task-action {
  padding: 0 var(--space-2xs);
  border: 1px solid var(--color-rule-strong);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  color: var(--color-ink);
  font-size: var(--text-2xs);
  line-height: 1.6;
  cursor: pointer;
}
.task-action:hover {
  border-color: var(--color-accent);
  color: var(--color-accent);
}

.task-progress {
  height: 3px;
  background: var(--color-rule-2);
}
.task-progress-fill {
  display: block;
  height: 100%;
  background: var(--color-accent);
  transition: width var(--dur-short) var(--ease-out);
}
.task-panel.succeeded .task-progress-fill {
  background: var(--color-ok);
}
.task-panel.failed .task-progress-fill,
.task-panel.cancelled .task-progress-fill {
  background: var(--color-danger);
}

.task-list {
  list-style: none;
  margin: 0;
  padding: var(--space-2xs) var(--space-sm);
}
.task-item {
  display: flex;
  align-items: flex-start;
  gap: var(--space-2xs);
  padding: var(--space-2xs) 0;
  border-top: 1px dashed var(--color-rule-2);
}
.task-item:first-child {
  border-top: 0;
}
.task-check {
  display: grid;
  place-items: center;
  flex: none;
  width: 16px;
  height: 16px;
  margin-top: 2px;
  border: 1px solid var(--color-rule-strong);
  border-radius: var(--radius-xs);
  background: var(--color-surface);
  color: var(--color-accent-ink);
}
.task-item.succeeded .task-check {
  border-color: var(--color-ok);
  background: var(--color-ok);
}
.task-item.failed .task-check,
.task-item.denied .task-check,
.task-item.timeout .task-check,
.task-item.cancelled .task-check {
  border-color: var(--color-danger);
  color: var(--color-danger);
}
.task-mark {
  font-size: var(--text-2xs);
  font-weight: 700;
  line-height: 1;
}
.task-spinner {
  display: inline-block;
  width: 10px;
  height: 10px;
  border: 1.5px solid var(--color-accent-line);
  border-top-color: var(--color-accent);
  border-radius: 50%;
  animation: task-spin 0.8s linear infinite;
}
@keyframes task-spin {
  to {
    transform: rotate(360deg);
  }
}
.task-item-main {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
.task-item-name {
  color: var(--color-ink);
  font-size: var(--text-xs);
  font-weight: 500;
}
.task-item-summary {
  color: var(--color-muted);
  font-size: var(--text-2xs);
  line-height: 1.5;
  overflow: hidden;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.task-item-meta {
  margin-left: auto;
  color: var(--color-muted);
  font-size: var(--text-2xs);
  white-space: nowrap;
}
.task-planning {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  padding: var(--space-xs) var(--space-sm);
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.task-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  padding: var(--space-2xs) var(--space-sm);
  border-top: 1px solid var(--color-rule-2);
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.task-complete {
  color: var(--color-ok);
}
.task-incomplete {
  color: var(--color-warn);
}

/* 工具调用过程（0.10.x）：一行一次调用；状态用文字，不靠颜色区分（色弱也读得懂） */
.tool-steps {
  max-width: 860px;
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  padding: var(--space-2xs) var(--space-xs);
  border-left: 2px solid var(--color-rule);
  font-size: var(--text-2xs);
}

.tool-step {
  display: flex;
  align-items: baseline;
  gap: var(--space-xs);
  min-width: 0;
}

.tool-name {
  font-weight: 600;
  color: var(--fg-2);
}

.tool-status {
  color: var(--fg-3);
}

.tool-status.failed,
.tool-status.denied,
.tool-status.timeout,
.tool-status.cancelled {
  color: var(--color-danger);
}

.tool-summary {
  color: var(--fg-3);
  min-width: 0;
}

/* 引用角标条 */
.ref-block {
  max-width: 860px;
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
}

/* 引用说明：一句话，克制到与正文同一层的信息量级 —— 它不是警告，只是把
   "为什么没引用"或"省略了几条"从沉默变成可读的。不许用红/黄这类告警色：多数情况下它只是
   "知识库里确实没有"，那是正常结果；省略几条也只是长度取舍，不是错误。 */
.ref-notice {
  max-width: 860px;
  display: flex;
  align-items: baseline;
  gap: var(--space-xs);
  padding-left: var(--space-3xs);
  border-left: 2px solid var(--color-rule);
  padding-block: var(--space-3xs);
}

.ref-notice-label {
  flex: none;
  font-size: var(--text-2xs);
  font-weight: 600;
  letter-spacing: 0;
  color: var(--color-ink-2);
}

.ref-notice-text {
  /* 正文 ≥14px（令牌纪律）：这句话是给人读的，不是元信息 —— 别跟 .label 一样压成 12px。 */
  font-size: var(--text-sm);
  line-height: var(--leading-body);
  color: var(--color-muted);
}

.ref-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-xs);
}

.ref-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
  max-width: 320px;
  border: 1px solid var(--color-rule);
  background: var(--color-surface);
  color: var(--color-ink-2);
  font-family: var(--font-body);
  font-size: var(--text-2xs);
  line-height: var(--leading-tight);
  padding: var(--space-2xs) var(--space-xs);
  border-radius: var(--radius);
  cursor: pointer;
  transition:
    border-color var(--dur-micro) var(--ease-out),
    background var(--dur-micro) var(--ease-out);
}

.ref-chip:hover {
  border-color: var(--color-accent-line);
  background: var(--color-accent-soft);
}

.ref-chip.active {
  border-color: var(--color-accent);
  background: var(--color-accent-soft);
}

.ref-chip .score {
  color: var(--color-accent);
  flex-shrink: 0;
}

.ref-name {
  min-width: 0;
}

/* 操作条 */
.actions {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  flex-wrap: wrap;
  max-width: 860px;
}

.act {
  border: none;
  background: transparent;
  color: var(--color-muted);
  font-size: var(--text-2xs);
  font-family: inherit;
  cursor: pointer;
  padding: var(--space-3xs) var(--space-xs);
  border-radius: var(--radius-sm);
  transition:
    background var(--dur-micro) var(--ease-out),
    color var(--dur-micro) var(--ease-out);
}

.act:hover {
  background: var(--color-hover);
  color: var(--color-ink-2);
}

.act.on {
  color: var(--color-accent);
  font-weight: 500;
}

.meta {
  margin-left: var(--space-2xs);
  font-size: var(--text-2xs);
}

/*
 * 推荐问题（「猜你想问」）
 *
 * ★ 设计取舍（Cobalt 是「圆角紧、像用尺子画的」，`--radius-pill` 明确只给头像与圆点）：
 *   chips 不做成胶囊，用 `--radius`（6px）保持与按钮同一档；
 *   视觉分量靠**发丝线标题行 + hover 反馈**给，不靠形状夸张。
 *
 * ★ 字号从 `--text-2xs` 提到 `--text-sm`(14px)：原先 12px 偏小，
 *   而这一排是"要不要点"的决策点，读不清就等于没有。
 */
.suggestions {
  max-width: 860px;
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  /* 与上面的操作栏拉开，形成"这是另一块东西"的分界 */
  margin-top: var(--space-2xs);
  padding-top: var(--space-sm);
  border-top: 1px solid var(--color-rule);
}

/* 标题行：标签 + 一条延伸到右侧的发丝线 + 一句操作提示 */
.sug-head {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
}

.sug-label {
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink-2);
  white-space: nowrap;
}

.sug-rule {
  flex: 1;
  height: 1px;
  background: var(--color-rule);
}

.sug-hint {
  font-size: var(--text-2xs);
  color: var(--color-muted);
  white-space: nowrap;
}

.chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2xs);
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
  max-width: 100%;
  border: 1px solid var(--color-rule);
  background: var(--color-surface);
  color: var(--color-ink-2);
  font-size: var(--text-sm);
  font-family: inherit;
  line-height: var(--leading-tight);
  padding: var(--space-2xs) var(--space-sm);
  border-radius: var(--radius);
  cursor: pointer;
  text-align: left;
  transition:
    border-color var(--dur-micro) var(--ease-out),
    background var(--dur-micro) var(--ease-out),
    color var(--dur-micro) var(--ease-out),
    transform var(--dur-micro) var(--ease-out),
    box-shadow var(--dur-micro) var(--ease-out);
}

/* 长问题折行时不把箭头挤走 */
.chip-text {
  min-width: 0;
  overflow-wrap: anywhere;
}

/*
 * 箭头：默认是"这里可以走"的弱提示，hover 时才变强调并右移一点点。
 * ★ 不用位移动画做"入场"，只用它做"可点"的反馈 —— `design.md` 禁的是滚动入场，不是 hover 反馈。
 */
.chip-go {
  flex: none;
  color: var(--color-muted);
  transition:
    color var(--dur-micro) var(--ease-out),
    transform var(--dur-micro) var(--ease-out);
}

.chip:hover {
  border-color: var(--color-accent-line);
  background: var(--color-accent-soft);
  color: var(--color-ink);
  transform: translateY(-1px);
  box-shadow: var(--shadow-whisper);
}

.chip:hover .chip-go {
  color: var(--color-accent);
  transform: translateX(2px);
}

.chip:active {
  transform: translateY(0);
  box-shadow: none;
}

/* 键盘可达：焦点环要用强调色，别让 Tab 到这儿看不出来在哪 */
.chip:focus-visible {
  outline: 2px solid var(--color-accent);
  outline-offset: 2px;
}
</style>
