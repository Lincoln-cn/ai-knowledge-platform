<template>
  <div class="chat-page">
    <TopBar
      :title="headerTitle"
      :subtitle="headerSubtitle"
      :app-id="appBrief?.id ?? appId"
      :public-mode="false"
      :show-share="canShare"
      :show-rate="!!activeConversation"
      :show-chat-settings="canViewSettings"
      align-panel
      @back="onBack"
      @share="openShare()"
      @rate="openRate"
    />

    <!-- 应用信息区：仅应用模式展示 -->
    <AppInfoBar v-if="appBrief" :app="appBrief" />

    <div class="body">
      <HistoryPanel
        :groups="history.groups.value"
        :loading="history.loading.value"
        :load-error="history.loadError.value"
        :active-id="activeConversation?.id ?? null"
        @select="openConversation"
        @remove="onRemoveConv"
        @rename="onRenameConv"
        @create="onCreateConv"
        @reload="loadHistory"
      />

      <section class="center panel">
        <MessageList
          ref="msgListRef"
          :messages="chat.messages.value"
          :loading="chat.loadingHistory.value"
          :load-error="chat.loadError.value"
          :empty-text="emptyText"
          :bot-icon="appBrief?.icon || 'AI'"
          :active-ref-index="activeRefIndex"
          :can-share="canShare"
          :has-earlier="chat.hasEarlier.value"
          :loading-earlier="chat.loadingEarlier.value"
          @cite="onCite"
          @copy="onCopy"
          @feedback="onFeedback"
          @regenerate="onRegenerate"
          @continue="onContinue"
          @resume-task="onResumeTask"
          @artifacts="onArtifacts"
          @share="openShare"
          @suggest="onSuggest"
          @retry="reloadMessages"
          @load-earlier="chat.loadEarlier"
        />

        <!--
          空态给"照着问的话"，三个来源按优先级回落（全部为空时整块不显示）：
          ① 应用自带的快捷问题 —— 点即发，它们是"试试这样问"；
          ② 提问模板库 —— 点**只填不发**，因为模板里通常有 {占位} 要改；
          ③ 都没有 —— 不显示这一块，让空态文案独自承担引导（不要多一行"暂无推荐"）。
        -->
        <div v-if="showsQuickAsks && starterQuestions.length" class="quick-asks">
          <span class="micro muted">{{ starterHint }}</span>
          <div class="quick-chips">
            <button
              v-for="q in starterQuestions"
              :key="q.text"
              type="button"
              class="quick-chip"
              :title="q.text"
              @click="onStarter(q)"
            >{{ q.label }}</button>
          </div>
        </div>

        <!--
          显式挂载上一任务的产物（0.14.0 · B2）：
          ★ 只对 AGENT 应用显示 —— SIMPLE 不跑任务，挂载没有落点。
          ★ 默认不挂：不勾 = 本轮明确不带旧产物，不再由服务端"自动把上一轮文件名塞进计划"。
        -->
        <div v-if="isAgentApp && activeConversation" class="mount-bar">
          <el-button size="small" @click="openMountDialog">带上一任务的产物</el-button>
          <template v-if="mountedArtifacts.length">
            <el-tag
              v-for="a in mountedArtifacts"
              :key="a.id"
              size="small"
              closable
              @close="removeMounted(a.id)"
            >{{ a.name }}</el-tag>
            <button type="button" class="mount-clear" @click="clearMounted">清空</button>
          </template>
          <span v-else class="micro muted">可选：让新任务复用这条会话里已经写出的文件</span>
        </div>

        <Composer
          ref="composerRef"
          :generating="chat.generating.value"
          :placeholder="composerPlaceholder"
          :show-thinking="showThinkingToggle"
          :thinking="thinking"
          @update:thinking="thinking = $event"
          @send="onSend"
          @stop="chat.stop"
        />
      </section>

      <!-- 宽屏：右侧引用边注。无引用时不渲染「引用来源」区块（空应用属正常，不是故障） -->
      <aside v-if="wide && activeRefs.length" class="ref-side panel">
        <RefPanel
          :refs="activeRefs"
          :stages="activeRefStages"
          :active-index="activeRefIndex"
          @select="selectRef"
          @back="backToCite"
          @jump="jumpToSegment"
        />
      </aside>
    </div>

    <!-- 窄屏：引用抽屉 -->
    <el-drawer
      v-model="drawerVisible"
      title="引用来源"
      size="360px"
      :before-close="() => (drawerVisible = false)"
    >
      <RefPanel
        :refs="activeRefs"
        :stages="activeRefStages"
        :active-index="activeRefIndex"
        closable
        @close="drawerVisible = false"
        @select="selectRef"
        @back="backToCite"
        @jump="jumpToSegment"
      />
    </el-drawer>

    <ShareDialog
      ref="shareRef"
      :conversation-id="shareConversationId"
      :message-id="shareMessageId"
      :message-text="shareText"
    />

    <!--
      会话产物（0.12）：对话里跑出来的文件在这里下载。
      ★ 入口挂在任务卡上而不是"设置"里 —— 用户是在这一轮看到结果的，下载也应在这一轮找到。
    -->
    <el-dialog v-model="artifactsVisible" title="本轮产物" width="560px" append-to-body>
      <el-skeleton v-if="artifactsLoading" :rows="3" animated />
      <div v-else-if="!artifactRows.length" class="empty-hint">
        这一轮还没有写出文件。让工具把结果写到 /work/out/ 下，再来这里下载。
      </div>
      <ul v-else class="artifact-list">
        <li v-for="a in artifactRows" :key="a.id" class="artifact-row">
          <span class="artifact-name ellipsis">{{ a.name }}</span>
          <span class="micro faint">{{ fmtBytes(a.sizeBytes) }}</span>
          <span class="micro faint">{{ fmtArtifactTime(a.createdAt) }}</span>
          <el-button
            size="small"
            text
            type="primary"
            :loading="downloadingArtifact === a.id"
            @click="downloadArtifact(a)"
          >
            下载
          </el-button>
        </li>
      </ul>
    </el-dialog>

    <!-- 显式挂载：清单按任务分组，用户只选“这一轮要带哪些旧产物” -->
    <el-dialog v-model="mountVisible" title="带上一任务的产物" width="620px" append-to-body>
      <p class="micro muted mount-hint">
        新任务会在计划里看到勾选文件的名字（不复制内容）；智能体需要时再用工具读取。
        不勾选 = 这一轮不带任何旧产物。
      </p>
      <el-skeleton v-if="mountLoading" :rows="3" animated />
      <div v-else-if="!mountGroups.length" class="empty-hint">
        这条会话还没有带任务归属的产物。先让智能体跑出一个任务，再来这里挂载。
      </div>
      <el-checkbox-group v-else v-model="mountSelected" class="mount-list">
        <section v-for="g in mountGroups" :key="g.taskId" class="mount-group">
          <div class="mount-group-title">
            <span class="ellipsis">{{ g.goal }}</span>
            <span class="micro faint">{{ g.items.length }} 件</span>
          </div>
          <el-checkbox v-for="a in g.items" :key="a.id" :value="a.id" class="mount-item">
            <span class="ellipsis">{{ a.name }}</span>
            <span class="micro faint">{{ fmtBytes(a.sizeBytes) }}</span>
          </el-checkbox>
        </section>
      </el-checkbox-group>
      <template #footer>
        <el-button @click="mountVisible = false">取消</el-button>
        <el-button type="primary" @click="confirmMount">带到本轮</el-button>
      </template>
    </el-dialog>

    <!-- 模型在对话中途提问：回答后同一条 SSE 继续出 delta，不是另起一轮 -->
    <el-dialog
      :model-value="!!pendingQuestion"
      width="600px"
      append-to-body
      :close-on-click-modal="false"
      :show-close="false"
      class="ask-dialog"
    >
      <template #header>
        <div class="ask-header">
          <span class="ask-icon" aria-hidden="true">?</span>
          <div class="ask-heading">
            <div class="ask-title">模型需要你确认</div>
            <p class="ask-sub">
              回答后这一轮继续生成；不回答的话，工具最多等 5 分钟。
            </p>
          </div>
        </div>
      </template>

      <div class="ask-body">
        <div v-if="(pendingQuestion?.questions.length ?? 0) > 1" class="ask-progress">
          共 {{ pendingQuestion?.questions.length }} 个问题，按顺序回答即可
        </div>
        <section
          v-for="(q, qi) in pendingQuestion?.questions ?? []"
          :key="qi"
          class="ask-card"
        >
          <div class="ask-card-top">
            <span class="ask-kicker">{{ q.header || `问题 ${qi + 1}` }}</span>
            <span v-if="q.multiSelect" class="ask-mode">可多选</span>
          </div>
          <p class="ask-text">{{ q.question }}</p>

          <div
            v-if="q.options.length"
            class="ask-options"
            :role="q.multiSelect ? 'group' : 'radiogroup'"
            :aria-label="q.question"
          >
            <button
              v-for="o in q.options"
              :key="o.label"
              type="button"
              class="ask-option"
              :class="{ chosen: isChosen(q, o.label) }"
              :role="q.multiSelect ? 'checkbox' : 'radio'"
              :aria-checked="isChosen(q, o.label)"
              @click="chooseOption(q, o.label)"
            >
              <span class="ask-check" aria-hidden="true">
                <svg v-if="isChosen(q, o.label)" viewBox="0 0 16 16" width="11" height="11">
                  <path
                    d="M2.5 8.5 6.2 12l7.3-8"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="2"
                    stroke-linecap="round"
                    stroke-linejoin="round"
                  />
                </svg>
              </span>
              <span class="ask-option-main">
                <span class="ask-option-label">{{ o.label }}</span>
                <span v-if="o.description" class="ask-option-desc">{{ o.description }}</span>
              </span>
            </button>
          </div>

          <div class="ask-divider">
            <span>不满意这些选项？直接写你的想法</span>
          </div>
          <el-input
            v-model="questionOther[q.question]"
            class="ask-free"
            type="textarea"
            :rows="2"
            resize="none"
            maxlength="500"
            show-word-limit
            placeholder="写你真正想说的；提交时会优先于上面的选择"
          />
          <p
            v-if="
              questionOther[q.question]?.trim() &&
              (q.multiSelect ? questionMulti[q.question]?.length : questionAnswers[q.question])
            "
            class="ask-free-note"
          >
            已填写个人回答，提交时会优先于上面的选择。
          </p>
        </section>
      </div>

      <template #footer>
        <div class="ask-footer">
          <button type="button" class="ask-skip" @click="submitQuestion(true)">跳过这题</button>
          <el-button type="primary" size="large" @click="submitQuestion(false)">
            提交回答
          </el-button>
        </div>
      </template>
    </el-dialog>

    <!--
      会话评分（契约 `POST /conversations/{id}/feedback`）。
      ★ 这个入口以前不存在：契约与后端都在，页面零调用 —— S3 的「评分」因此在界面上不可达。
      同一用户对同一会话只有一条评分，再提交是覆盖（后端口径），文案要说清楚。
    -->
    <el-dialog v-model="rateOpen" title="给这次会话评分" width="420px" append-to-body>
      <div class="rate-row">
        <el-rate v-model="rateScore" :max="5" show-score score-template="{value} 分" />
      </div>
      <el-input
        v-model="rateComment"
        type="textarea"
        :rows="3"
        maxlength="500"
        show-word-limit
        placeholder="可选：哪里有用、哪里不对（最多 500 字）"
      />
      <p class="micro muted rate-hint">同一会话再次评分会覆盖上一次，不会产生第二条记录。</p>
      <template #footer>
        <el-button size="small" @click="rateOpen = false">取消</el-button>
        <el-button size="small" type="primary" :loading="rating" @click="submitRate">
          提交评分
        </el-button>
      </template>
    </el-dialog>

    <!-- 生成失败横幅：原因 + 下一步，不静默 -->
    <div v-if="chat.streamError.value" class="stream-fail notice err">
      <span><b>生成中断：</b>{{ chat.streamError.value.reason }}</span>
      <span v-if="chat.streamError.value.hint" class="micro">{{ chat.streamError.value.hint }}</span>
      <el-button size="small" @click="chat.streamError.value = null">知道了</el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { assistantsApi, conversationsApi } from '@/api'
import type { Assistant } from '@/api/assistants'
import type { ChatMessage, ConversationArtifact } from '@/api/conversations'
import type { StreamQuestionItem } from '@/api/stream-types'
import { useSessionStore } from '@/stores/session'
import { PERM } from '@/constants/permissions'
import TopBar from './components/TopBar.vue'
import AppInfoBar from './components/AppInfoBar.vue'
import HistoryPanel from './components/HistoryPanel.vue'
import MessageList from './components/MessageList.vue'
import Composer from './components/Composer.vue'
import RefPanel from './components/RefPanel.vue'
import ShareDialog from './components/ShareDialog.vue'
import {
  errText,
  readAppBrief,
  toRefEx,
  useHistoryPanel,
  useChatSession,
  type AppBrief,
  type AttachmentDraft,
  type ChatMessageEx,
  type ConversationEx,
  type SourceRefEx
} from './composables/useChatSession'

const route = useRoute()
const router = useRouter()
const session = useSessionStore()

const appId = computed(() => (route.query.appId as string) || '')
const history = useHistoryPanel()
const thinking = ref(false)
/*
 * ★ 这里原先有 `rerankListwise`（请求级重排三态）与 `globalListwise`（全局读数），
 *   2026-11-19 评审后撤掉：重排是检索运行参数，终端用户没有判断依据
 *   （不知道 listwise 是什么、不知道开了每题慢 2–8 秒），决策责任已归管理员
 *   （检索引擎页）与配置者（应用 / 知识库面板）。
 *   现在请求里**不传** `rerankListwise`，等于跟随全局；后端字段与优先级一行未改。
 */

const chat = useChatSession({
  appId: appId.value || undefined,
  thinking
})
const pendingQuestion = chat.pendingQuestion

const activeConversation = ref<ConversationEx | null>(null)
const appBrief = ref<AppBrief | null>(null)
const activeRefIndex = ref<number | null>(null)
const activeMessage = ref<ChatMessage | null>(null)
const drawerVisible = ref(false)
const wide = ref(true)
const shareRef = ref<InstanceType<typeof ShareDialog>>()
const shareText = ref('')
const shareMessageId = ref<string | null>(null)
const rateOpen = ref(false)
const rateScore = ref(5)
const rateComment = ref('')
const rating = ref(false)
const questionAnswers = reactive<Record<string, string>>({})
const questionMulti = reactive<Record<string, string[]>>({})
const questionOther = reactive<Record<string, string>>({})

watch(
  () => pendingQuestion.value,
  (question) => {
    if (!question) return
    for (const key of Object.keys(questionAnswers)) delete questionAnswers[key]
    for (const key of Object.keys(questionMulti)) delete questionMulti[key]
    for (const key of Object.keys(questionOther)) delete questionOther[key]
    for (const item of question.questions) {
      questionAnswers[item.question] = ''
      questionMulti[item.question] = []
      questionOther[item.question] = ''
    }
  }
)

/** 当前选项是否被选中（单选/多选共用一套判断，模板里只关心结果） */
function isChosen(q: StreamQuestionItem, label: string): boolean {
  return q.multiSelect
    ? (questionMulti[q.question] ?? []).includes(label)
    : questionAnswers[q.question] === label
}

/** 点选项：单选替换、多选增删；个人输入框独立存在，提交时优先 */
function chooseOption(q: StreamQuestionItem, label: string) {
  if (!q.multiSelect) {
    questionAnswers[q.question] = label
    return
  }
  const current = questionMulti[q.question] ?? []
  questionMulti[q.question] = current.includes(label)
    ? current.filter((item) => item !== label)
    : [...current, label]
}

async function submitQuestion(skip: boolean) {  const question = pendingQuestion.value
  if (!question) return
  const answers: Record<string, string> = {}
  for (const item of question.questions) {
    if (skip) {
      answers[item.question] = '用户跳过了这个问题（没有回答）'
      continue
    }
    const free = questionOther[item.question]?.trim()
    const picked = item.multiSelect
      ? (questionMulti[item.question] ?? []).join('、')
      : (questionAnswers[item.question] ?? '')
    const answer = free || picked
    if (!answer) {
      ElMessage.warning('每个问题都要选一个或写一句')
      return
    }
    answers[item.question] = answer
  }
  try {
    await chat.answerPendingQuestion(answers)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '回答没送出去')
  }
}
const msgListRef = ref<InstanceType<typeof MessageList>>()
const composerRef = ref<InstanceType<typeof Composer>>()

/** 分享入口按权限点显隐（03 权限点词汇：conversation:share） */
const canShare = computed(() => session.can(PERM.conversationShare))

/** 「对话设置」入口：读权限与页面本身一致（改配置需要 system:manage，在页面内再把一次） */
const canViewSettings = computed(() => session.can(PERM.chatSettings))
const shareConversationId = computed(() => activeConversation.value?.id ?? null)

/* ── 顶栏 ── */

const isPlaceholderTitle = (title: string | undefined | null) =>
  !title || title === '新建会话' || title === '新会话'

const headerTitle = computed(() => {
  if (activeConversation.value && !isPlaceholderTitle(activeConversation.value.title)) {
    return activeConversation.value.title
  }
  return appBrief.value?.name || '通用问答'
})

const headerSubtitle = computed(() => {
  /*
   * 副标题回答的是「这条会话属于哪里」，不是把标题再写一遍。
   *
   *  - 通用问答的空会话：标题已经是「通用问答」⇒ 副标题改说状态与范围；
   *  - 通用问答的已有会话：标题是会话名 ⇒ 副标题回到「通用问答」；
   *  - 应用会话：副标题只说类型（应用名与说明由下方 AppInfoBar 承担），
   *    避免同一个应用名在页头与信息区里各写一遍。
   */
  if (appBrief.value) return appBrief.value.type
  // ★ 原先写「新会话 · 未绑定应用」——「未绑定应用」是实现视角的词：
  //   对提问的人而言，"没有应用"不是一种状态，只是不需要选应用。
  return headerTitle.value === '通用问答' ? '新会话' : '通用问答'
})

const emptyText = computed(() => {
  if (appBrief.value?.prologue) return appBrief.value.prologue
  // 不要在空态文案里写「引用来源」四字 —— 文本断言会把说明当成引用块假阳
  // ★ 三句话各回答一件事：能做什么（问 / 传文件）、附件会怎样（参与这一轮）、
  //   没有库时会怎样（只用模型自身知识，不是出错）。原来只有后一句。
  return '直接提问就行。也可以把文件拖到下面，它会参与这一轮的检索。没有挂知识库时，回答只用到模型自身的知识 —— 这不算出错。'
})

/**
 * 推荐问题的显示判据（`#286` 判据 ②）。
 *
 * ★ 以前判的是「消息流为空」；现在开场白本身就是一条消息 ⇒ 那个判据会让推荐问题
 * 在新建会话里**立刻消失**（回归）。这里改成它真正想表达的意思：
 * 「这一段会话里还没有真实问答」—— 即消息全是开场白（空数组也满足）。
 *
 * ★ 明确的口径：**推荐问题是输入辅助，不是消息**。它不进 `cv_message`、不计入 `turnCount`、
 * 不参与刷新后的历史回放 —— 刷新后能复原的只有开场白那一条。
 */
const showsQuickAsks = computed(
  () =>
    !chat.loadingHistory.value && chat.messages.value.every((m) => m.kind === 'PROLOGUE')
)

const composerPlaceholder = computed(
  () => '输入问题，Enter 发送 / Shift+Enter 换行'
)

/**
 * 思考模式开关（★ `#185`：会话页不再展示）。
 *
 * <p>思考已改为应用级配置：配置页按模型能力决定是否给开关，`ChatTurnWriter` 把
 * {@code app.thinkingEnabled} 带进每一轮，`/chat/stream` 的 {@code thinking} 字段仍只是形状兼容、不消费。
 * 会话页再放一个临时开关，只会让用户以为它能覆盖应用配置 —— 实际不会。
 */
const showThinkingToggle = computed(() => false)

/* ── 引用 ── */

const activeRefs = computed(() => {
  const msg = activeMessage.value ?? chat.lastAssistant.value
  return (msg?.refs ?? []).map(toRefEx)
})

/**
 * 这一轮检索的分段耗时。
 *
 * ★ 只在**本轮流式过程**里存在（`ChatMessageEx.refsStages`），刷新后从库里读回来的是
 *   `reference_snapshot`，它不含分段读数 —— 那时这里是 `null`，面板上就不出现「检索耗时」。
 *   这条"刷新后看不到"是已知的，写在这里而不是留给读者猜。
 */
const activeRefStages = computed(() => {
  const msg = (activeMessage.value ?? chat.lastAssistant.value) as ChatMessageEx | null
  return msg?.refsStages ?? null
})

const onCite = (msg: ChatMessage, index: number) => {
  activeMessage.value = msg
  activeRefIndex.value = index
  if (!wide.value) drawerVisible.value = true
}

const selectRef = (index: number) => {
  activeRefIndex.value = index
}

/**
 * 「回到原句」：把正文里那枚 `[N]` 角标滚进视野并亮一下。
 *
 * ★★ 这条链此前是**两端都在、接缝没有**：`RefPanel` 会 `emit('back')`，
 *   `AnswerBody` 也 `defineExpose({ scrollToCite })` —— 但页面没监听 `back`，
 *   而 `MessageList` 从没把调用转给 `AnswerBody` ⇒ 按钮点下去**什么都不发生、也不报错**
 *   （`#91` 同族：用户只会以为"这个按钮是装饰"）。
 *   A4「引用能点开回到原文」缺的就是这一格，所以它归在闸门 `check_refs_jump_e2e.py` 里断。
 *
 * ★ 用 `activeMessage` 而不是"当前最后一条回答"：引用面板可能是用户点**历史某条**回答的 `[N]` 打开的，
 *   那时"最后一条"是别人。
 */
const backToCite = (index: number) => {
  activeRefIndex.value = index
  const msg = activeMessage.value ?? chat.lastAssistant.value
  if (!msg) return
  msgListRef.value?.scrollToCite(msg.id, index)
  if (!wide.value) drawerVisible.value = false
}

const jumpToSegment = (ref: SourceRefEx) => {
  // 契约 SourceRef 未强制带 segmentId/documentId/kbId；有则深链，无则进知识库列表
  const query: Record<string, string> = {}
  if (ref.documentId) query.doc = ref.documentId
  if (ref.segmentId) query.segment = ref.segmentId
  if (ref.kbId) query.kb = ref.kbId
  router.push({ path: '/knowledge', query })
}

const onEsc = (e: KeyboardEvent) => {
  if (e.key === 'Escape') drawerVisible.value = false
}

/* ── 响应式：宽屏右侧边注 / 窄屏抽屉 ── */

const mq = window.matchMedia('(min-width: 1100px)')
const syncWide = () => {
  wide.value = mq.matches
  if (wide.value) drawerVisible.value = false
}
mq.addEventListener('change', syncWide)

/* ── 会话 ── */

const loadHistory = () => {
  // ★★ 历史面板**永远按域过滤**，域由"这两个页面是哪一种"决定：
  //
  //   通用问答页（无 appId）  ⇒ 只要通用问答的会话（`genericOnly`）
  //   应用页（有 appId）      ⇒ 只要该应用的会话
  //
  //   ★ 为什么通用页要 `genericOnly` 而不能靠"不传 appId"：不传 = **全部**，
  //     于是通用页会列出「法务专家」的会话 —— 用户原话「应用的对话是不是不应该出现在这里」。
  //   ★ 也曾经反过来试过"有 conversationId 就不过滤"（想在点开会话时显示全部），
  //     那会把应用会话又混进通用页，方向不对，已撤。
  return appId.value
    ? history.load(appId.value)
    : history.load(undefined, true)
}

/**
 * 契约里 Conversation 没有 app 展示字段（C7），真后端只回 appId / 空 appName。
 * 应用页因此补一次 getAssistant，把图标 / 描述 / 开场白 / 推荐问题 / 思考能力补齐；
 * mock 的 conv.app 仍优先，不需要多打一次。
 */
const assistantToBrief = (a: Assistant): AppBrief => ({
  id: a.id,
  name: a.name,
  icon: a.icon || '🤖',
  description: a.description,
  type: a.type === 'WORKFLOW' ? '编排应用' : '知识应用',
  modelName: a.modelName || '',
  modelId: a.modelId || '',
  prologue: a.prologue,
  quickQuestions: a.quickQuestions || [],
  kbNames: [],
  multiTurn: a.multiTurn,
  thinkingEnabled: a.thinkingEnabled,
  hasKnowledge: (a.kbIds?.length ?? 0) > 0
})

let appBriefRequested = ''
const loadAppBrief = async (fallbackAppId = appId.value) => {
  const id = fallbackAppId || appBrief.value?.id || ''
  if (!id || appBrief.value?.id === id || appBriefRequested === id) return
  appBriefRequested = id
  try {
    const assistant = await assistantsApi.getAssistant(id)
    // 切换应用/会话后，晚到的响应不能覆盖当前页
    if ((appBrief.value?.id || appId.value) === id) appBrief.value = assistantToBrief(assistant)
  } catch {
    // 应用已删除 / 不可见：保持通用上下文，不阻塞会话；不弹错（页面已有自己的错误态）
  } finally {
    if (appBriefRequested === id) appBriefRequested = ''
  }
}

const applyAppBrief = (conv: ConversationEx | null, fallbackAppId?: string) => {
  const fromConv = readAppBrief(conv?.app)
  if (fromConv) {
    appBrief.value = fromConv
    thinking.value = fromConv.thinkingEnabled && fromConv.modelName.includes('8b')
    return
  }
  // 会话上没有应用信息时，用 appId 对应的简要信息（mock 附加字段）
  if (conv?.appId && conv.app) {
    appBrief.value = readAppBrief(conv.app)
    return
  }
  if (!conv?.appId && !fallbackAppId) {
    appBrief.value = null
    return
  }
  // 保持上次的应用简要（若同 appId）
  if (appBrief.value && (appBrief.value.id === conv?.appId || appBrief.value.id === fallbackAppId)) {
    return
  }
  appBrief.value = null
}

const openConversation = async (conv: ConversationEx, opts: { aroundMessageId?: string } = {}) => {
  if (chat.generating.value) chat.stop()
  activeConversation.value = conv
  applyAppBrief(conv)
  await loadAppBrief(conv.appId || appId.value)
  activeMessage.value = null
  activeRefIndex.value = null
  // ★★ 切换会话必须清空输入框草稿（用户报：「提示词选中后，切换会话，不会清空对话框」）。
  //   输入框里的是**这一条会话**的草稿（含「提示词」插进去的那段文字与待发附件）——
  //   带到另一条会话里，用户会在错误的上下文里发出去，而且很可能没注意到。
  composerRef.value?.reset()
  await chat.loadHistory(conv.id, opts.aroundMessageId ? { around: opts.aroundMessageId } : {})
  // 深链定位：消息加载完再滚/高亮，否则目标节点还不存在
  if (opts.aroundMessageId) {
    await nextTick()
    msgListRef.value?.scrollToMessage(opts.aroundMessageId)
  }
  // 同步 URL，便于刷新后回到同一会话；深链保留 messageId，普通打开清掉它
  router.replace({
    path: '/conversation',
    query: {
      ...(conv.appId ? { appId: conv.appId } : {}),
      conversationId: conv.id,
      ...(opts.aroundMessageId ? { messageId: opts.aroundMessageId } : {})
    }
  })
}

const reloadMessages = () => {
  if (activeConversation.value) chat.loadHistory(activeConversation.value.id)
}

const onCreateConv = async () => {
  if (chat.generating.value) chat.stop()
  try {
    const conv = (await conversationsApi.createConversation({
      appId: appId.value || undefined
    })) as ConversationEx
    if (!conv.app && appId.value) {
      // createConversation mock 会带 app；若无则尝试从现有列表找同应用简要
      const sibling = history.list.value.find((c) => c.appId === appId.value && c.app)
      if (sibling?.app) conv.app = sibling.app
    }
    history.prepend(conv)
    activeConversation.value = conv
    applyAppBrief(conv, appId.value)
    await loadAppBrief(conv.appId || appId.value)
    /*
     * ★ 开场白现在是真正的第一条消息（`#286`）—— 建完会话必须把它**读回来**。
     *
     * 以前这里是 `chat.messages.value = []`：那时开场白只是空态里的一段静态文案，
     * 消息流本来就是空的。现在后端在建会话时已把开场白落进 `cv_message`，
     * 清空消息会让它"看不见"—— 症状正好等于"开场白没落库"，而且刷新后才出现。
     */
    await chat.loadHistory(conv.id)
    activeMessage.value = null
    activeRefIndex.value = null
    // ★ 新建会话同样清空草稿（草稿属于「上一条会话」）
    composerRef.value?.reset()
    router.replace({
      path: '/conversation',
      query: {
        ...(conv.appId ? { appId: conv.appId } : {}),
        conversationId: conv.id
      }
    })
    composerRef.value?.focus()
  } catch (error) {
    const { reason, hint } = errText(error, '新建会话失败')
    ElMessage.error(hint ? `${reason}（${hint}）` : reason)
  }
}

const onRemoveConv = async (conv: ConversationEx) => {
  try {
    await ElMessageBox.confirm(
      `删除后该会话的全部消息将不可恢复。确认删除「${conv.title}」？`,
      '确认删除会话',
      { type: 'warning', confirmButtonText: '删除' }
    )
  } catch {
    return
  }
  try {
    await history.remove(conv.id)
    ElMessage.success('已删除')
    if (activeConversation.value?.id === conv.id) {
      activeConversation.value = null
      chat.messages.value = []
    }
  } catch (error) {
    const { reason, hint } = errText(error, '删除失败')
    ElMessage.error(hint ? `${reason}（${hint}）` : reason)
  }
}

const onRenameConv = async (conv: ConversationEx, title: string) => {
  try {
    await history.rename(conv.id, title)
    if (activeConversation.value?.id === conv.id) activeConversation.value.title = title
    ElMessage.success('已重命名')
  } catch (error) {
    const { reason, hint } = errText(error, '重命名失败')
    ElMessage.error(hint ? `${reason}（${hint}）` : reason)
  }
}

/* ── 发送 / 停止 / 重生成 ── */

const ensureConversation = async (): Promise<ConversationEx | null> => {
  if (activeConversation.value) return activeConversation.value
  const conv = (await conversationsApi.createConversation({
    appId: appId.value || undefined
  })) as ConversationEx
  if (!conv.app && appId.value) {
    const sibling = history.list.value.find((c) => c.appId === appId.value && c.app)
    if (sibling?.app) conv.app = sibling.app
  }
  history.prepend(conv)
  activeConversation.value = conv
  applyAppBrief(conv, appId.value)
  // ★ 同 onCreateConv：新会话里可能已有开场白消息（`#286`），发送前先读回来，避免它被第一轮覆盖掉
  await chat.loadHistory(conv.id)
  return conv
}

const onSend = async (text: string, _attachments: AttachmentDraft[]) => {
  try {
    const conv = await ensureConversation()
    if (!conv) return
    history.touch(conv)
    // 多轮上下文：同一 conversationId 连续提问，后端按会话组装历史
    // ★ 0.14.0 · B2：显式挂载 —— 传空数组也发（表示“明确不带”），与旧客户端的 undefined 区分开。
    const mountedIds = mountedArtifacts.value.map((a) => a.id)
    await chat.send({
      conversationId: conv.id,
      question: text,
      attachments: _attachments,
      mountedArtifactIds: mountedIds
    })
    mountedArtifacts.value = []
  } catch (error) {
    const { reason, hint } = errText(error, '发送失败')
    ElMessage.error(hint ? `${reason}（${hint}）` : reason)
  }
}

const onRegenerate = (msg: ChatMessage) => {
  activeMessage.value = msg
  chat.regenerate(msg)
}

const onContinue = (msg: ChatMessage) => {
  activeMessage.value = msg
  chat.continueGenerate(msg)
}

/**
 * 续跑被暂停的智能体任务（`0.11.0` · A6）。
 *
 * ★ 与「继续生成（CONTINUE）」不是一回事：那个接着写同一条回答，这个把任务从计划的断点
 *   重新跑一轮（多一条问答、任务表 `resume_count` 加一）。
 */
/* ───────────── 会话产物（0.12） ───────────── */
const artifactsVisible = ref(false)
const artifactsLoading = ref(false)
const artifactRows = ref<ConversationArtifact[]>([])
const downloadingArtifact = ref('')

/* ── 显式挂载产物（0.14.0 · B2） ── */
const isAgentApp = computed(() => appBrief.value?.type === 'AGENT')
const mountVisible = ref(false)
const mountLoading = ref(false)
const mountChoices = ref<ConversationArtifact[]>([])
const mountSelected = ref<string[]>([])
const mountedArtifacts = ref<ConversationArtifact[]>([])

const mountGroups = computed(() => {
  const groups = new Map<string, { taskId: string; goal: string; items: ConversationArtifact[] }>()
  for (const a of mountChoices.value) {
    const taskId = a.taskId ?? ''
    if (!taskId) continue
    const group = groups.get(taskId) ?? {
      taskId,
      goal: a.taskGoal?.trim() || '未命名任务',
      items: []
    }
    group.items.push(a)
    groups.set(taskId, group)
  }
  return [...groups.values()]
})

const openMountDialog = async () => {
  const convId = activeConversation.value?.id
  if (!convId) {
    ElMessage.warning('先打开一条会话，再挂载它的产物')
    return
  }
  mountSelected.value = mountedArtifacts.value.map((a) => a.id)
  mountVisible.value = true
  mountLoading.value = true
  try {
    const rows = await conversationsApi.listConversationArtifacts(convId)
    mountChoices.value = rows.filter((a) => a.taskId)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载产物清单失败')
    mountChoices.value = []
  } finally {
    mountLoading.value = false
  }
}

const confirmMount = () => {
  const picked = new Set(mountSelected.value)
  mountedArtifacts.value = mountChoices.value.filter((a) => picked.has(a.id))
  mountVisible.value = false
}

const removeMounted = (id: string) => {
  mountedArtifacts.value = mountedArtifacts.value.filter((a) => a.id !== id)
}

const clearMounted = () => {
  mountedArtifacts.value = []
}

// 切换会话时清空：产物 id 属于上一条会话，带过去只会变成服务端的“不属于本会话”而被丢掉。
watch(
  () => activeConversation.value?.id,
  () => {
    mountedArtifacts.value = []
    mountVisible.value = false
  }
)

const fmtBytes = (n: number) =>
  n >= 1024 * 1024 ? `${(n / 1024 / 1024).toFixed(1)} MB` : `${Math.max(1, Math.round(n / 1024))} KB`

const fmtArtifactTime = (iso: string) =>
  new Date(iso).toLocaleString('zh-CN', { hour12: false })

const onArtifacts = async (_msg: ChatMessage) => {
  const convId = activeConversation.value?.id
  if (!convId) {
    ElMessage.warning('先打开一条会话，再查看它的产物')
    return
  }
  artifactsVisible.value = true
  artifactsLoading.value = true
  artifactRows.value = []
  try {
    artifactRows.value = await conversationsApi.listConversationArtifacts(convId)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载产物失败')
  } finally {
    artifactsLoading.value = false
  }
}

const downloadArtifact = async (a: ConversationArtifact) => {
  const convId = activeConversation.value?.id
  if (!convId) return
  downloadingArtifact.value = a.id
  try {
    const blob = await conversationsApi.downloadConversationArtifact(convId, a.id, a.name)
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = a.name
    anchor.click()
    URL.revokeObjectURL(url)
    ElMessage.success(`已下载 ${a.name}`)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '下载失败')
  } finally {
    downloadingArtifact.value = ''
  }
}

const onResumeTask = (msg: ChatMessage) => {
  activeMessage.value = msg
  void chat.resumeTask(msg)
}

const onFeedback = async (msg: ChatMessage, type: 'UP' | 'DOWN') => {
  try {
    await chat.toggleFeedback(msg, type)
  } catch (error) {
    const { reason, hint } = errText(error, '反馈失败')
    ElMessage.error(hint ? `${reason}（${hint}）` : reason)
  }
}

const onCopy = async (msg: ChatMessage) => {
  try {
    await navigator.clipboard.writeText(msg.content)
    ElMessage.success('已复制')
  } catch {
    ElMessage.warning('复制失败，请手动选中复制')
  }
}

const openShare = (msg?: ChatMessage) => {
  // 消息级分享带上 messageId + 正文；顶栏入口是会话级，不带 messageText
  shareText.value = msg?.content ?? ''
  shareMessageId.value = msg?.id ?? null
  if (!shareConversationId.value) {
    ElMessage.warning('请先选择或发送一条消息，再生成分享链接')
    return
  }
  shareRef.value?.open()
}

const openRate = () => {
  if (!activeConversation.value) {
    ElMessage.warning('先开始一次对话，再给这次会话评分')
    return
  }
  rateScore.value = 5
  rateComment.value = ''
  rateOpen.value = true
}

const submitRate = async () => {
  if (!activeConversation.value) return
  if (rateScore.value < 1) {
    ElMessage.warning('请先选一个分数')
    return
  }
  rating.value = true
  try {
    await conversationsApi.submitConversationFeedback(activeConversation.value.id, {
      score: rateScore.value,
      comment: rateComment.value.trim() || null
    })
    ElMessage.success('评分已记录（再提交会覆盖上一次）')
    rateOpen.value = false
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '评分失败，请稍后重试')
  } finally {
    rating.value = false
  }
}

const onSuggest = (text: string) => {
  composerRef.value?.sendText(text)
}

/**
 * 通用问答空态平铺的引导问题 —— **按问法形态固化**，不从模板库拉。
 *
 * ★ 为什么固化而不是读库：这四条的作用是教用户"可以这样问"（总结 / 比较 / 判断 / 解释），
 *   形态本身就是产品设计的一部分。若改成读模板库，运营往里加一条"比较型"就会与第二条
 *   重复，而空态能放几条、放哪几种形态就没人决定了 —— 那是把产品决定交给数据。
 *   模板库仍然有用：它在「提示词 → 提问模板」里由运营维护，供应用配置者挑选。
 *
 * ★ 专用应用那条路不读这里：应用自带 `quick_questions`，有就用（那是应用配置者
 *   针对这个应用写的，比任何通用示例都贴题）；没有就整块不显示。
 */
const GENERAL_ASK_SAMPLES = [
  '这份资料的主要结论是什么？',
  '这两个方案有什么差别？',
  '按制度，这种情况该怎么处理？',
  '这个概念是什么意思，用一句话说清'
]

const starterQuestions = computed<{ label: string; text: string; fromApp: boolean }[]>(() => {
  const quick = appBrief.value?.quickQuestions ?? []
  if (quick.length) return quick.map((q) => ({ label: q, text: q, fromApp: true }))
  // 有应用但没配快捷问题：这是应用作者的决定，不该由平台替他编问题
  if (appBrief.value) return []
  return GENERAL_ASK_SAMPLES.map((q) => ({ label: q, text: q, fromApp: false }))
})

const starterHint = computed(() => (appBrief.value ? '试试这些问题' : '试试这样问'))

/**
 * 应用快捷问题是"试试这样问"，点即发；通用问答的示例是一句话骨架，
 * 通常还要换成自己的对象 ⇒ 只填进输入框，留一步可改。
 */
const onStarter = (q: { label: string; text: string; fromApp: boolean }) => {
  if (q.fromApp) onSuggest(q.text)
  else composerRef.value?.fillText(q.text)
}

const onBack = () => {
  router.push('/')
}

/* ── 启动：按 URL 恢复 ── */

onMounted(async () => {
  syncWide()
  document.addEventListener('keydown', onEsc)
  await loadHistory()

  // ★ 真后端 Conversation 不带 app 展示字段（C7）⇒ 应用页补一次 getAssistant
  await loadAppBrief()

  const convId = route.query.conversationId as string
  // 深链定位：URL 带 messageId 时用 around 取窗口，再滚/高亮到那条消息
  const deepMessageId = (route.query.messageId as string) || ''
  if (convId) {
    // 深链：不在前 50 条也要打开那一条 —— 直接按 id 取，不再在列表里找
    const found = history.list.value.find((c) => c.id === convId)
    if (found) {
      await openConversation(found, deepMessageId ? { aroundMessageId: deepMessageId } : {})
      return
    }
    try {
      const conv = (await conversationsApi.getConversation(convId)) as ConversationEx
      history.prepend(conv)
      await openConversation(conv, deepMessageId ? { aroundMessageId: deepMessageId } : {})
      return
    } catch (error) {
      // 真的不存在 / 无权访问：给可读提示并回落到空态，
      // **不**静默改开「同 appId 第一条」——那会打开别人的会话
      const { reason, hint } = errText(error, '打开会话失败')
      ElMessage.error(hint ? `${reason}（${hint}）` : reason)
      applyAppBrief(null, appId.value || undefined)
      return
    }
  }
  if (appId.value) {
    // 应用模式（无深链）：从同应用历史会话取一条，或保持空会话并展示应用信息
    const same = history.list.value.find((c) => c.appId === appId.value)
    if (same) {
      await openConversation(same)
      return
    }
    applyAppBrief(null, appId.value)
    // 无历史时创建一条，保证应用简要可用
    await onCreateConv()
  }
})

watch(
  () => route.query.appId,
  async () => {
    // 切换应用时重载
    if (route.name !== 'conversation') return
    appBrief.value = null
    await loadHistory()
    await loadAppBrief()
  }
)

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onEsc)
  mq.removeEventListener('change', syncWide)
  if (chat.generating.value) chat.stop()
})
</script>

<style scoped>
.rate-row {
  margin-bottom: var(--space-sm);
}

.rate-hint {
  margin-top: var(--space-xs);
}

.chat-page {
  /* 三栅的列宽真源：页头（TopBar）与历史面板都读它，
     改一处即可保持「返回列 / 会话面板左缘」对齐。 */
  --history-w: 220px;
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
  position: relative;
}

/* 三栅不等宽：左 220 / 中自适应（输入区，给足）/ 右 280 */
.body {
  flex: 1;
  min-height: 0;
  display: flex;
  gap: var(--space-sm);
  padding: var(--space-sm);
}

.center {
  flex: 1 1 0;
  min-width: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.ref-side {
  width: 280px;
  flex-shrink: 0;
  min-height: 0;
  overflow: hidden;
}

/* 应用开场推荐问题：只在空会话出现；点一下填入输入框（不直接发送） */
.quick-asks {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  padding: 0 var(--space-lg) var(--space-sm);
}

.quick-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-xs);
}

.quick-chip {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius);
  background: var(--color-surface);
  color: var(--color-ink-2);
  font-family: inherit;
  font-size: var(--text-xs);
  line-height: var(--leading-tight);
  padding: var(--space-2xs) var(--space-sm);
  cursor: pointer;
  transition:
    background var(--dur-micro) var(--ease-out),
    border-color var(--dur-micro) var(--ease-out),
    color var(--dur-micro) var(--ease-out);
}

.quick-chip:hover {
  background: var(--color-accent-soft);
  border-color: var(--color-accent-line);
  color: var(--color-accent);
}

.stream-fail {
  /* ★ 从「浮在输入框上方」改成「消息区顶部」。
   *
   *   原来 `bottom: var(--space-3xl)` 让它浮在 Composer 正上方，而同一件事在消息气泡里
   *   已经显示过一次（「生成失败：…」+ 重新生成）⇒ 两处重复，且底部浮动条盖住输入框上沿，
   *   看起来就是「异常提示位置不正确」。
   *   放在 `.center` 顶部：错误属于这条消息流，视线第一时间落在那里。 */
  position: absolute;
  left: 50%;
  transform: translateX(-50%);
  top: var(--space-sm);
  z-index: var(--z-sticky);
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  box-shadow: var(--shadow-float);
  max-width: 80%;
}
.artifact-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.artifact-row {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  padding: var(--space-2xs) 0;
  border-bottom: 1px solid var(--color-rule);
}

.artifact-row:last-child {
  border-bottom: none;
}

.artifact-name {
  flex: 1;
  min-width: 0;
}

.mount-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-xs);
  padding: var(--space-2xs) var(--space-sm) 0;
}

.mount-clear {
  border: none;
  background: none;
  color: var(--color-accent);
  font-size: var(--text-2xs);
  cursor: pointer;
  padding: 0;
}

.ask-header {
  display: flex;
  align-items: flex-start;
  gap: var(--space-sm);
  padding-right: var(--space-lg);
}
.ask-icon {
  display: grid;
  place-items: center;
  flex: none;
  width: 34px;
  height: 34px;
  border-radius: var(--radius-lg);
  background: var(--color-accent-soft);
  color: var(--color-accent);
  font-size: var(--text-lg);
  font-weight: 600;
  line-height: 1;
}
.ask-heading {
  min-width: 0;
}
.ask-title {
  font-size: var(--text-lg);
  font-weight: 600;
  color: var(--color-ink);
  letter-spacing: 0;
}
.ask-sub {
  margin: var(--space-3xs) 0 0;
  color: var(--color-muted);
  font-size: var(--text-xs);
  line-height: 1.6;
}
.ask-body {
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
}
.ask-progress {
  padding: var(--space-2xs) var(--space-sm);
  border-radius: var(--radius-sm);
  background: var(--color-sunken);
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.ask-card {
  padding: var(--space-sm);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-lg);
  background: var(--color-surface);
}
.ask-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
}
.ask-kicker {
  color: var(--color-accent);
  font-size: var(--text-2xs);
  font-weight: 600;
  letter-spacing: 0.04em;
}
.ask-mode {
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.ask-text {
  margin: var(--space-2xs) 0 var(--space-sm);
  color: var(--color-ink);
  font-size: var(--text-md);
  line-height: 1.65;
}
.ask-options {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
}
.ask-option {
  display: flex;
  align-items: flex-start;
  gap: var(--space-2xs);
  width: 100%;
  padding: var(--space-2xs) var(--space-sm);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface);
  color: var(--color-ink);
  text-align: left;
  cursor: pointer;
  transition:
    border-color var(--dur-micro) var(--ease-out),
    background var(--dur-micro) var(--ease-out);
}
.ask-option:hover {
  border-color: var(--color-accent);
  background: var(--color-accent-soft);
}
.ask-option.chosen {
  border-color: var(--color-accent);
  background: var(--color-accent-soft);
}
.ask-check {
  display: grid;
  place-items: center;
  flex: none;
  width: 18px;
  height: 18px;
  margin-top: 1px;
  border: 1px solid var(--color-rule-strong);
  border-radius: var(--radius-pill);
  background: var(--color-surface);
  color: var(--color-accent-ink);
}
.ask-option.chosen .ask-check {
  border-color: var(--color-accent);
  background: var(--color-accent);
}
.ask-option-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.ask-option-label {
  font-size: var(--text-sm);
  line-height: 1.5;
}
.ask-option-desc {
  color: var(--color-muted);
  font-size: var(--text-2xs);
  line-height: 1.5;
}
.ask-divider {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  margin: var(--space-sm) 0 var(--space-2xs);
  color: var(--color-faint);
  font-size: var(--text-2xs);
}
.ask-divider::before,
.ask-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--color-rule-2);
}
.ask-free-note {
  margin: var(--space-3xs) 0 0;
  color: var(--color-muted);
  font-size: var(--text-2xs);
}
.ask-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
}
.ask-skip {
  border: none;
  background: none;
  padding: var(--space-3xs) 0;
  color: var(--color-muted);
  font-size: var(--text-xs);
  cursor: pointer;
}
.ask-skip:hover {
  color: var(--color-ink);
}
.mount-hint {
  margin: 0 0 var(--space-sm);
  line-height: 1.6;
}

.mount-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-sm);
  max-height: 46vh;
  overflow: auto;
}

.mount-group {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-sm);
  padding: var(--space-2xs) var(--space-sm);
}

.mount-group-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  padding: var(--space-2xs) 0;
  border-bottom: 1px solid var(--color-rule);
  margin-bottom: var(--space-2xs);
  font-weight: 600;
}

.mount-item {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  width: 100%;
  margin-right: 0;
}

.mount-item :deep(.el-checkbox__label) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-sm);
  flex: 1;
  min-width: 0;
}

</style>
