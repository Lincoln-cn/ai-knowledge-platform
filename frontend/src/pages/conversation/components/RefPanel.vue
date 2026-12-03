<template>
  <div class="ref-panel">
    <div class="hd">
      <span class="label">引用来源</span>
      <button v-if="closable" type="button" class="x" title="关闭 (Esc)" @click="emit('close')">×</button>
    </div>

    <!-- ★ 分段耗时放在引用之前：零命中时它同样有意义（"检索跑了 11 秒还是没检到"
         与"根本没检索"是两件事）。没有读数时整块不出现。 -->
    <details v-if="stageList.length" class="stages">
      <summary>
        <span class="micro muted">检索耗时</span>
        <span class="num">{{ totalMsText }}</span>
      </summary>
      <ul class="stage-list">
        <li v-for="stage in stageList" :key="stage.name">
          <span class="stage-name">{{ stage.name }}</span>
          <span class="stage-bar">
            <span class="fill" :style="{ width: stageWidth(stage) }" />
          </span>
          <span class="stage-ms num">{{ stage.ms }} ms</span>
        </li>
      </ul>
      <p class="micro muted stage-hint">
        合计 {{ totalMsText }}；各阶段是并列的，不是串行相加 —— 全文与向量两路并行，取较长的一路。
      </p>
    </details>

    <div v-if="!refs.length" class="empty">
      <p class="micro muted">本条回答没有可回溯的分段。未挂知识库的应用属正常现象，不是故障。</p>
    </div>

    <div v-else class="list scroll-y">
      <div
        v-for="ref in refs"
        :key="ref.index"
        class="ref-card"
        :class="{ active: ref.index === activeIndex }"
        @click="emit('select', ref.index)"
      >
        <div class="row1">
          <span class="idx num">[{{ ref.index }}]</span>
          <span class="name ellipsis">{{ ref.docName }}</span>
          <span class="score num">{{ ref.score.toFixed(2) }}</span>
          <span v-if="sourceLabel(ref.retrievalSource)" class="src micro">{{ sourceLabel(ref.retrievalSource) }}</span>
        </div>
        <div class="title ellipsis">{{ ref.title }}</div>
        <!-- ★ 标签按来源类型切换：知识库来的引用写「知识库：」，会话临时附件写「来源：」。
             会话附件没有知识库行，写成「知识库：会话附件」读起来是错的。 -->
        <div class="kb micro muted">{{ isConversationDomain(ref) ? '来源：' : '知识库：' }}{{ ref.kbName }}</div>
        <div v-if="ref.full" class="full micro" :class="{ clamp: !expandedRefs.has(ref.index) }">
          {{ ref.full }}
        </div>
        <!-- ★「可展开分段全文」（清单 §二 L46）：正文默认 5 行，够长才给开关 ——
             直接铺满会把引用边注变成正文。`full` 是契约 `SourceRef` 的字段，
             后端落库时原样进 `cv_message.reference_snapshot`，所以历史消息也能展开。 -->
        <button
          v-if="ref.full && ref.full.length > 140"
          type="button"
          class="more"
          @click.stop="toggleFull(ref.index)"
        >
          {{ expandedRefs.has(ref.index) ? '收起' : '展开全文' }}
        </button>
        <div v-else-if="!isConversationDomain(ref)" class="full micro muted">
          （这一轮没有保存分段全文，可跳转到分段管理查看原文）
        </div>
        <div v-else class="full micro muted">（这类引用不提供分段全文）</div>
        <div class="row-actions">
          <button type="button" class="jump" @click.stop="emit('back', ref.index)">
            回到原句
          </button>
          <!-- ★ 会话域引用不出现这个按钮：它没有知识库，跳过去只会是空页 ——
               本项目最防的静默 no-op（#91 同族）。「回到原句」仍然有意义，保留。 -->
          <button
            v-if="!isConversationDomain(ref)"
            type="button"
            class="jump"
            @click.stop="emit('jump', ref)"
          >
            跳转到分段管理
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import type { RetrievalStage, SourceRef } from '@/api/stream-types'
import type { SourceRefEx } from '../composables/useChatSession'

const props = defineProps<{
  refs: SourceRef[]
  /**
   * 这一轮检索的分段耗时。
   *
   * ★ `null` / 空数组都表示"没有读数"——前者是没测，后者是测了没阶段
   *   （例如通用问答没开召回）。两种都在界面上不出现「检索耗时」，因为
   *   "0 毫秒"与"没测"对使用者是同一件事：他看不到任何时间。
   */
  stages?: RetrievalStage[] | null
  activeIndex?: number | null
  closable?: boolean
}>()

/** 有读数的阶段（`ms` 为 0 的也留着：它说明这一段真的跑过、只是很快）。 */
const stageList = computed<RetrievalStage[]>(() => props.stages ?? [])

/**
 * 哪些引用展开了全文。
 *
 * ★ 按 `index` 记而不是按数组下标：`index` 是正文角标 `[N]` 的编号，重渲染后稳定；
 *   数组下标会随"引用被省略/补发"漂移，展开状态就会跑到另一条引用上。
 */
const expandedRefs = ref<Set<number>>(new Set())

function toggleFull(index: number) {
  const next = new Set(expandedRefs.value)
  if (next.has(index)) next.delete(index)
  else next.add(index)
  expandedRefs.value = next
}

/**
 * 各阶段里最慢的那个 —— 条形图的基准。
 *
 * ★ 不按总和算：总耗时会被"并列的几路"重复计入，用它当基准会让每一条都显得很短。
 */
const slowestMs = computed(() => Math.max(1, ...stageList.value.map((stage) => stage.ms)))

const totalMsText = computed(() => {
  const ms = stageList.value.reduce((sum, stage) => sum + stage.ms, 0)
  return ms >= 1000 ? `${(ms / 1000).toFixed(1)} 秒` : `${ms} 毫秒`
})

/** 条形宽度：相对最慢的一段，最短留 2% 让"很快但也有"能看出来。 */
const stageWidth = (stage: RetrievalStage): string => {
  const ratio = stage.ms / slowestMs.value
  return `${Math.max(2, Math.round(ratio * 100))}%`
}

const emit = defineEmits<{
  close: []
  select: [index: number]
  jump: [ref: SourceRefEx]
  /** 回到原句：滚回正文里的 [N] 角标 */
  back: [index: number]
}>()

/**
 * ★ 会话域判据（本文件唯一一处实现）—— **结构性**，不是拿 `kbName` 去比字符串。
 *
 * 会话临时附件**没有知识库行**（`kb_document.scope_kind = 'CONVERSATION'`，库 id 为空），
 * 所以它的引用永远拿不到 `kbId`；而真有某个知识库叫「会话附件」时，它的引用照样带着自己的
 * `kbId` ⇒ 用「缺 kbId」判会话域不会误判，而字符串判据会（那是这条口径唯一的坑）。
 *
 * ★ 前提（本批实测，逐字见交付报告）：**知识库来的引用必须真的带上 `kbId`**。
 *   契约 `SourceRef.kbId?` 是**可选**字段，后端自己的测试夹具都填了它
 *   （`StreamFixture` / `MessagePersistenceTest`），但生产装配点 `ChatService.retrieve`
 *   目前把 `documentId` / `kbId` 一起传了 `null` ⇒ 这条判据要等后端在装配处补上 `kbId`
 *   （左连接里 `k.id` 已经是现成的）才在真栈上成立。
 */
const isConversationDomain = (ref: SourceRef): boolean => !ref.kbId

/**
 * 命中通道 → 展示用短名（0.12.3）。
 *
 * <p>★ 只在**多通道**时合并成一个短名（「混合」）；单通道给出具体名字 ——
 * 「混合」本身不告诉用户"为什么这条没被阈值砍掉"，而「全文」会。
 * ★ 未知通道原样返回：口径变多时界面不该把它吃掉。
 */
const SOURCE_LABELS: Record<string, string> = {
  vector: '向量',
  text: '全文',
  entity: '图谱',
  relation: '图谱',
  qa: '问答对',
}

const sourceLabel = (raw?: string): string => {
  if (!raw) return ''
  const parts = raw
    .split(',')
    .map((p) => p.trim())
    .filter(Boolean)
  if (parts.length === 0) return ''
  const labels = [...new Set(parts.map((p) => SOURCE_LABELS[p] ?? p))]
  if (labels.length > 1) return '混合'
  return labels[0] ?? ''
}
</script>

<style scoped>
.ref-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.hd {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: var(--space-sm) var(--space-md);
  border-bottom: 1px solid var(--color-rule);
  flex-shrink: 0;
}

.x {
  border: none;
  background: transparent;
  font-size: var(--text-md);
  line-height: 1;
  cursor: pointer;
  color: var(--color-muted);
  padding: var(--space-3xs) var(--space-xs);
  border-radius: var(--radius-sm);
}

.x:hover {
  background: var(--color-hover);
  color: var(--color-ink);
}

.empty {
  padding: var(--space-lg) var(--space-md);
}

/* ── 检索耗时（折叠） ──
   ★ 默认收起：绝大多数人只关心"引用对不对"，不关心每一段花了多久；
     但一旦回答慢得可疑，它必须是**点一下就能看到**的那一层，而不是要开日志。 */
.stages {
  margin: 0 var(--space-sm) var(--space-sm);
  padding: var(--space-sm) var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-md);
  background: var(--color-surface-2);
}

.stages > summary {
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  cursor: pointer;
  list-style: none;
}

.stages > summary::-webkit-details-marker {
  display: none;
}

.stages > summary::before {
  content: '▸';
  color: var(--color-muted);
  font-size: var(--font-sm);
}

.stages[open] > summary::before {
  content: '▾';
}

.stage-list {
  margin: var(--space-sm) 0 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
}

.stage-list li {
  display: grid;
  grid-template-columns: 5.5em 1fr auto;
  align-items: center;
  gap: var(--space-sm);
  font-size: var(--font-sm);
}

.stage-name {
  color: var(--color-ink-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.stage-bar {
  display: block;
  height: 4px;
  border-radius: 2px;
  background: var(--color-rule);
  overflow: hidden;
}

.stage-bar .fill {
  display: block;
  height: 100%;
  background: var(--color-accent);
  border-radius: inherit;
}

.stage-ms {
  color: var(--color-muted);
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.stage-hint {
  margin: var(--space-sm) 0 0;
}

.list {
  padding: var(--space-sm);
  display: flex;
  flex-direction: column;
  gap: var(--space-xs);
  min-height: 0;
}

/* 仪器读数：文档名 / 相似度 / 页码走 mono + 等宽数字 */
.ref-card {
  border: 1px solid var(--color-rule);
  border-radius: var(--radius);
  padding: var(--space-sm) var(--space-md);
  cursor: pointer;
  background: var(--color-surface);
  transition:
    border-color var(--dur-micro) var(--ease-out),
    background var(--dur-micro) var(--ease-out);
}

.ref-card:hover {
  border-color: var(--color-accent-line);
}

.ref-card.active {
  border-color: var(--color-accent);
  background: var(--color-accent-soft);
}

.row1 {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  font-size: var(--text-2xs);
}

.idx {
  color: var(--color-accent);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}

.name {
  flex: 1;
  color: var(--color-ink-2);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: var(--text-2xs);
}

/* 命中通道标注（0.12.3）：跟相似度同一行，弱化但可读 —— 它回答的是"这条为什么没被阈值砍掉" */
.src {
  flex: none;
  padding: 1px var(--space-2xs);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius-xs);
  color: var(--color-muted);
  white-space: nowrap;
}

.score {
  color: var(--color-accent);
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: var(--text-2xs);
  flex-shrink: 0;
}

.title {
  margin-top: var(--space-2xs);
  font-size: var(--text-xs);
  font-weight: 500;
  color: var(--color-ink);
}

.kb {
  margin-top: var(--space-3xs);
}

.full {
  margin-top: var(--space-xs);
  line-height: var(--leading-body);
  color: var(--color-ink-2);
}

/* 默认 5 行；展开时去掉 clamp（`-webkit-line-clamp` 只在需要折叠时声明，
   否则去掉 class 之后 `display:-webkit-box` 仍会把多段文字压成一行） */
.full.clamp {
  display: -webkit-box;
  -webkit-line-clamp: 5;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.more {
  margin-top: var(--space-3xs);
  padding: 0;
  border: none;
  background: transparent;
  color: var(--color-accent);
  font-size: var(--text-2xs);
  cursor: pointer;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: var(--space-md);
  margin-top: var(--space-xs);
}

.jump {
  border: none;
  background: transparent;
  color: var(--color-accent);
  font-size: var(--text-2xs);
  font-family: inherit;
  cursor: pointer;
  padding: 0;
}

.jump:hover {
  text-decoration: underline;
}
</style>
