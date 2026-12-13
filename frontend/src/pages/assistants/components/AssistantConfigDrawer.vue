<template>
  <el-drawer
    v-model="visible"
    :title="assistant ? `配置 · ${assistant.name}` : '配置应用'"
    size="min(1080px, 94vw)"
    :close-on-click-modal="false"
    @closed="reset"
  >
    <div class="top-bar">
      <span class="grow micro muted">
        {{ assistant?.builtin ? '内置应用 · 对话设定只读，仅供对话' : '顶部操作：保存草稿 / 发布' }}
      </span>
      <!-- 分区锚点（`#388` 判据 ①）：抽屉一屏到底时靠它跳；标题本身带 id，是 scrollIntoView 的落点 -->
      <nav class="section-nav" aria-label="配置分区">
        <span class="micro muted">{{ sections.length }} 个分区</span>
        <button
          v-for="s in sections"
          :key="s.key"
          type="button"
          class="section-link"
          @click="scrollToSection(s.key)"
        >{{ s.label }}</button>
      </nav>
      <el-button
        size="small"
        :disabled="!assistant || assistant.builtin || saving"
        :loading="saving"
        @click="saveDraft"
      >保存草稿</el-button>
      <el-button
        size="small"
        type="primary"
        :disabled="!assistant || saving || publishing"
        :loading="publishing"
        @click="publish"
      >发布</el-button>
    </div>

    <div v-loading="loading" class="body">
      <!-- 左：配置表单 -->
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-width="88px"
        class="form"
        :disabled="assistant?.builtin"
      >
        <div id="cfg-sec-identity" class="section-title">身份</div>

        <el-form-item label="对话模型" prop="modelId">
          <el-select v-model="form.modelId" placeholder="仅列出已加载的对话模型" style="width: 100%">
            <el-option
              v-for="m in chatModels"
              :key="m.id"
              :label="`${m.name}（已加载）`"
              :value="m.id"
            />
          </el-select>
          <div class="hint micro">{{ thinkingModeHint }}</div>
        </el-form-item>

        <!-- 思考模式：★ `#185` 已把开关接进 ChatService → ChatStreamPort → 适配器；
             但只有 TOGGLEABLE 的模型能被开关，ALWAYS_ON 只读说明，NONE 不出现。 -->
        <el-form-item v-if="thinkingMode === 'TOGGLEABLE'" label="思考模式">
          <el-switch v-model="form.thinkingEnabled" />
          <div class="hint micro">
            开启时上游收到 <code>reasoning_effort=high</code>，关闭时收到 <code>none</code>；只对当前模型生效。
          </div>
        </el-form-item>

        <el-form-item v-else-if="thinkingMode === 'ALWAYS_ON'" label="思考模式">
          <span class="hint micro">该模型始终思考，无法关闭；本应用不会发送 <code>reasoning_effort</code>。</span>
        </el-form-item>

        <div id="cfg-sec-identity-layer" class="section-title">角色与提示词</div>

        <el-form-item label="角色设定" prop="rolePrompt">
          <el-input
            v-model="form.rolePrompt"
            type="textarea"
            :rows="4"
            resize="none"
            maxlength="2000"
            show-word-limit
            placeholder="定义助手的身份、语气与边界"
          />
          <div class="row gap-8" style="width: 100%; margin-top: var(--space-2xs)">
            <!--
              ★ 原先这里是禁用的，写着「`#184`：/prompt-configs 后端未实现（真栈 404）」。
              那已经过时了 —— 提示词域早已落地（`V47` 建表、`V100` 种 14 条角色指令，
              `GET /prompt-configs` 实测可用）。一个**明明能用却被禁用**的按钮，
              比没有这个按钮更糟：用户只会以为功能没做。
              现在接的是同一个 `PromptPickerDialog`（与对话页共用一个内核）。
            -->
            <el-button size="small" @click="openPromptPicker">从提示词选用</el-button>
            <el-button size="small" @click="form.rolePrompt = ''">清空</el-button>
          </div>
          <div class="hint micro">
            选用的提示词不抄进这里：运行时按「类型 → 名称」排序后拼在角色设定之前，角色设定最后；
            两者冲突时以角色设定为准。下方可查看实际拼接顺序。
          </div>
        </el-form-item>

        <el-form-item label="提示词">
          <div class="prompt-tags">
            <el-tag
              v-for="p in pickedPrompts"
              :key="p.id"
              closable
              size="small"
              @close="removePrompt(p.id)"
            >{{ p.icon }} {{ p.roleName }}</el-tag>
            <span v-if="!pickedPrompts.length" class="micro muted">未选用提示词模板</span>
            <span v-else-if="missingPromptCount > 0" class="micro muted">
              另有 {{ missingPromptCount }} 条已选用但不在当前列表（可能已删除或超出加载范围）
            </span>
          </div>
          <el-collapse v-if="effectivePromptBlocks.length" class="prompt-preview">
            <el-collapse-item
              :title="`查看运行时拼接结果（${effectivePromptBlocks.length} 段，按实际顺序）`"
              name="preview"
            >
              <div v-for="(block, idx) in effectivePromptBlocks" :key="block.key" class="preview-block">
                <div class="preview-label">{{ idx + 1 }} · {{ block.label }}</div>
                <pre class="preview-text">{{ block.text }}</pre>
              </div>
            </el-collapse-item>
          </el-collapse>
          <div v-else class="hint micro">
            还没有可拼接的提示词。选一条模板，或在「角色设定」里写一段。
          </div>
        </el-form-item>

        <div id="cfg-sec-knowledge" class="section-title">知识</div>

        <el-form-item label="知识库">
          <div class="kb-tags">
            <el-tag
              v-for="kb in pickedKbs"
              :key="kb.id"
              closable
              size="small"
              :type="kb.enabled ? '' : 'danger'"
              @close="removeKb(kb.id)"
            >{{ kb.name }}{{ kb.enabled ? '' : '（已停用）' }}</el-tag>
            <span v-if="!pickedKbs.length" class="micro muted">未绑定知识库 —— 答案将无引用</span>
          </div>
          <el-select
            v-model="kbDraft"
            size="small"
            placeholder="添加知识库"
            style="width: 220px; margin-top: var(--space-2xs)"
            @change="addKb"
          >
            <el-option
              v-for="kb in availableKbs"
              :key="kb.id"
              :label="kb.name"
              :value="kb.id"
              :disabled="!kb.enabled"
            />
          </el-select>
        </el-form-item>

        <!-- A3：SIMPLE 的检索参数是主配置；AGENT 默认按知识库口径跑，这里折叠为「高级」 -->
        <el-form-item v-if="isAgent" label="高级检索参数">
          <el-switch v-model="retrievalOpen" />
          <span class="micro muted" style="margin-left: var(--space-xs)">
            默认关闭：AGENT 沿用知识库的检索设置；需要按应用覆盖时再打开
          </span>
        </el-form-item>

        <div v-show="retrievalOpen" class="retrieval-block">
        <!-- 检索模式：机器码（契约 RetrievalMode） -->
        <el-form-item label="检索模式">
          <el-radio-group v-model="form.retrieval.mode">
            <el-radio-button value="FULLTEXT">全文</el-radio-button>
            <el-radio-button value="VECTOR">向量</el-radio-button>
            <el-radio-button value="HYBRID">混合</el-radio-button>
          </el-radio-group>
          <div class="hint micro">
            向量/混合要求知识库已绑定并加载向量模型。向量模式只检索知识库，不含会话附件；
            混合模式的会话附件仍由全文一路覆盖。向量模式缺依赖时本轮零引用，混合模式向量失败时只用全文并留痕。
          </div>
        </el-form-item>

        <el-form-item label="相似度阈值">
          <el-slider
            v-model="form.retrieval.threshold"
            :min="0"
            :max="1"
            :step="0.05"
            style="width: 240px"
            show-input
            :show-input-controls="false"
          />
          <span class="micro muted">只对向量通道生效（全文命中的匹配度不参与）；先过滤后取 TopN —— 顺序反了会把噪声带进上下文</span>
        </el-form-item>

        <el-form-item label="TopN">
          <el-input-number v-model="form.retrieval.topN" :min="1" :max="20" />
          <span class="micro muted" style="margin-left: var(--space-xs)">默认 5</span>
        </el-form-item>

        <!-- 查询理解（第 12 周 · 10 §8.1 / §6.3）：决定一次提问花几次模型调用 -->
        <el-form-item label="查询理解条数">
          <el-input-number v-model="form.retrieval.queryCount" :min="0" :max="5" />
          <span class="micro muted" style="margin-left: var(--space-xs)">
            0 = 不改写，用原句检索；1 = 只改写；默认 3。每多一条查询多一次检索，也更容易命中
          </span>
        </el-form-item>

        <el-form-item label="拆分多意图">
          <el-switch v-model="form.retrieval.decomposeEnabled" />
          <span class="micro muted" style="margin-left: var(--space-xs)">
            关掉它只是"按配置少做一件事"，不算降级（10 §6.3）；低配机器建议关掉
          </span>
        </el-form-item>

        <el-form-item label="子问题上限">
          <el-input-number
            v-model="form.retrieval.maxSubQuestions"
            :min="1"
            :max="5"
            :disabled="!form.retrieval.decomposeEnabled"
          />
          <span class="micro muted" style="margin-left: var(--space-xs)">
            拆分开启时最多拆几个；关掉拆分后这一项不起作用
          </span>
        </el-form-item>

        <el-form-item label="多跳迭代">
          <el-switch v-model="form.retrieval.multiHopEnabled" />
          <span class="micro muted" style="margin-left: var(--space-xs)">
            命中不足时再检一轮（答案跨两段）。★ 每多一轮多一次模型调用 —— 首字延迟会变长，默认关（#283）
          </span>
        </el-form-item>

        <el-form-item label="多跳轮数">
          <el-input-number
            v-model="form.retrieval.maxHops"
            :min="1"
            :max="3"
            :disabled="!form.retrieval.multiHopEnabled"
          />
          <span class="micro muted" style="margin-left: var(--space-xs)"> 含首轮，1～3；默认 2 </span>
        </el-form-item>

        <el-form-item label="无引用策略">
          <el-radio-group v-model="form.retrieval.noRefStrategy">
            <!-- ★ 同上：机器码（契约 NoRefStrategy） -->
            <el-radio-button value="REFUSE">拒答</el-radio-button>
            <el-radio-button value="FREE_ANSWER">自由回答</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item label="列表重排">
          <!-- ★ 三态而不是开关：null = 跟随全局（默认关），false 是"本应用强制关"这个有意义的
               取值，不是"没配过"。把 null 与 false 混用会让"跟随全局"与"强关"无法区分。 -->
          <el-radio-group v-model="form.retrieval.rerankListwise">
            <el-radio-button :value="null">跟随全局</el-radio-button>
            <el-radio-button :value="true">本应用开</el-radio-button>
            <el-radio-button :value="false">本应用关</el-radio-button>
          </el-radio-group>
          <span class="micro muted" style="margin-left: var(--space-xs)">
            用交叉编码器把候选段重新排序（#312）。★ 质量会涨，但每题多 2～8 秒 —— 单跳延迟门槛
            10s 已经很紧，所以全局默认关；部署到算力更好的机器上再打开
          </span>
        </el-form-item>

        </div>

        <!-- 工具（0.10.x · S7；0.11.0 起智能体也走这里）：勾选 = 这个应用允许模型调用的工具集合。
             ★ 一件都不勾 = 不挂工具（与"没绑过"同义），不是"回到全部"。
             ★ 智能体必须至少绑一个（创建时后端会拦），所以这里不额外限制勾选，只提示。 -->
        <div v-if="isAgent" id="cfg-sec-tools" class="section-title">工具</div>

        <el-form-item v-if="isAgent" label="工具">
          <div class="tool-box">
            <!-- 200+ 工具的挑选：搜索 / 按命名空间分组 / 默认折叠 / 组内分页；选包与逐个勾选同一入口。
                 ★ 停用工具不允许新绑定；已绑的会显示出来并允许移除（保存时后端也会拒绝停用项）。 -->
            <ToolPicker
              v-model="boundTools"
              v-model:bundle-ids="boundBundles"
              :tools="availableTools"
              :bundles="availableBundles"
              :disabled="assistant?.builtin"
            />
            <!-- 提示词带入的工具（0.13.2 · A1）：只读。它们与上面勾选的工具**合并**生效，
                 要取消只能去提示词配置里移除，或在这里取消选用那条提示词。 -->
            <div v-if="promptTools.length" class="prompt-tool-row">
              <span class="micro muted">提示词带入（只读）：</span>
              <el-tag
                v-for="pt in promptTools"
                :key="`${pt.promptId}:${pt.code}`"
                size="small"
                type="info"
                effect="plain"
              >{{ pt.name }} <span class="micro">· {{ pt.promptName }}</span></el-tag>
            </div>
            <div v-if="promptTools.length" class="hint micro">
              这些工具来自选用的角色提示词，运行时与应用直接勾选的工具合并生效；
              要取消，去「提示词」里改，或在这里取消选用该提示词。
            </div>
            <div class="hint micro">
              勾选后模型在对话里可以调用它们；一件都不勾 = 这个应用不挂「直接绑定」的工具{{
                promptTools.length ? '（提示词带入的仍生效）' : ''
              }}。
              工具在一次性容器里执行，结果只回给这一轮，不会写进知识库。
              Task 子代理会带着当前应用的工具做有限多轮（最多 5 次工具调用），但 Task 与
              AskUserQuestion 不下放给它；AskUserQuestion 会停下来等用户回答。
            </div>
          </div>
        </el-form-item>

        <div v-if="isAgent" id="cfg-sec-execution" class="section-title">任务执行</div>
        <div v-if="isAgent" class="hint micro">
          配置项与 SIMPLE 相同（身份 / 检索 / 工具命名空间对两者都有效），但<strong>执行形状不同</strong>：
          AGENT 是「规划 → 多步 → 可暂停」，SIMPLE 是单轮问答。下面这些只对 AGENT 生效 ——
          切回 SIMPLE 不会清掉它们，只是不参与执行。
        </div>
        <el-form-item v-if="isAgent" label="任务预算">
          <el-checkbox v-model="form.agentBudgetConfigured">单独配置（关闭 = 跟随部署默认）</el-checkbox>
          <div class="budget-grid" :class="{ 'budget-off': !form.agentBudgetConfigured }">
            <label>
              <span class="micro">最大步数</span>
              <el-input-number
                v-model="form.agentMaxSteps"
                :min="1"
                :max="32"
                :disabled="!form.agentBudgetConfigured"
                controls-position="right"
              />
            </label>
            <label>
              <span class="micro">工具往返轮数</span>
              <el-input-number
                v-model="form.agentMaxToolRounds"
                :min="1"
                :max="16"
                :disabled="!form.agentBudgetConfigured"
                controls-position="right"
              />
            </label>
            <label>
              <span class="micro">单轮工具调用数</span>
              <el-input-number
                v-model="form.agentMaxCallsPerRound"
                :min="1"
                :max="32"
                :disabled="!form.agentBudgetConfigured"
                controls-position="right"
              />
            </label>
            <label>
              <span class="micro">任务总时长（秒）</span>
              <el-input-number
                v-model="form.agentMaxTotalSeconds"
                :min="30"
                :max="3600"
                :step="30"
                :disabled="!form.agentBudgetConfigured"
                controls-position="right"
              />
            </label>
          </div>
          <div class="hint micro">
            最大步数管「计划拆几步」，工具往返与单轮调用数管「实际能调几次」，任务总时长管「整轮最多跑多久」；
            四者都只在 AGENT 应用生效，总时长到点会停止并保留已完成的步骤。
          </div>
        </el-form-item>
        <el-form-item v-if="isAgent" label="工作区">
          <div class="hint micro">
            每个任务使用独立工作区，产物在任务内跨步骤复用；跨任务挂载仍是后续项（交接文档 B2）。
          </div>
        </el-form-item>

        <div id="cfg-sec-output" class="section-title">输出</div>

        <el-form-item label="开场白">
          <el-input
            v-model="form.prologue"
            type="textarea"
            :rows="2"
            resize="none"
            maxlength="300"
            show-word-limit
          />
        </el-form-item>

        <el-form-item label="多轮上下文">
          <el-switch v-model="form.multiTurn" />
          <div class="hint micro">开启后提问会携带当前会话最近的上下文</div>
        </el-form-item>

        <el-form-item label="推荐问题">
          <div v-for="(item, idx) in form.quickQuestions" :key="idx + '-' + item" class="qq-row">
            <el-input v-model="form.quickQuestions[idx]" size="small" maxlength="50" />
            <el-button link size="small" type="danger" @click="form.quickQuestions.splice(idx, 1)">删除</el-button>
          </div>
          <el-button size="small" style="margin-top: 6px" @click="form.quickQuestions.push('')">添加</el-button>
        </el-form-item>
      </el-form>

      <!-- 右：调试区 -->
      <div class="debug-col panel">
        <DebugPanel
          ref="debugRef"
          :app-id="assistant?.id ?? null"
          :published="assistant?.published ?? false"
          :warnings="publishWarnings"
          :dirty="dirty"
          :draft-role-prompt="form.rolePrompt"
          @request-save="onDebugNeedsSave"
        />
      </div>
    </div>

    <!-- 提示词选用：与「提示词 → 角色指令」页同一份数据；只列 ROLE，提问模板不该写进角色设定 -->
    <PromptPickerDialog ref="promptPickerRef" v-model="form.promptIds" />
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import { assistantsApi, modelsApi, knowledgeApi, promptsApi } from '@/api'
import { ApiError, ErrorCode } from '@/api/types'
import type { Assistant, AssistantPromptTool, AssistantToolItem, PublishCheckItem } from '@/api/assistants'
import type { RetrievalMode, RetrievalParams } from '@/api/retrieval'
import type { ModelInfo, ThinkingMode } from '@/api/models'
import type { KnowledgeBase } from '@/api/knowledge'
import type { PromptConfig } from '@/api/prompts'
import { listToolBundles, type ToolBundle } from '@/api/tools'
import ToolPicker from '@/components/ToolPicker.vue'
import DebugPanel from './DebugPanel.vue'
import PromptPickerDialog from './PromptPickerDialog.vue'

const props = defineProps<{ assistant: Assistant | null }>()
const emit = defineEmits<{ saved: []; published: [] }>()

const visible = ref(false)
const loading = ref(false)
const saving = ref(false)
const publishing = ref(false)
const formRef = ref<FormInstance>()
const debugRef = ref<InstanceType<typeof DebugPanel>>()
const promptPickerRef = ref<InstanceType<typeof PromptPickerDialog>>()

const chatModels = ref<ModelInfo[]>([])
const allKbs = ref<KnowledgeBase[]>([])
// ★ 工具（S7）：available = 平台登记的工具；bound = 这个应用勾选的。
//   两者分开存，因为"平台停用了但应用还绑着"要能在界面里显示出来。
const availableTools = ref<AssistantToolItem[]>([])
const boundTools = ref<string[]>([])
const toolsSnapshot = ref<string[]>([])
// ★ 工具包（0.13.x · 1.1）：选包 = 把包内工具并入勾选集；保存时把选过的包一起提交，
//   后端展开成单个工具名落库（运行时仍按工具名判定），界面用"引用数"提示影响面。
const availableBundles = ref<ToolBundle[]>([])
const boundBundles = ref<string[]>([])
const bundleSnapshot = ref<string[]>([])
// ★ 提示词带入（0.13.2 · A1）：只读。运行期 = 应用直接绑定 ∪ 这些工具。
const promptTools = ref<AssistantPromptTool[]>([])
// ★ 0.14.0 · A3：类型决定可见分区。SIMPLE 不看工具/任务执行；AGENT 的检索参数收进「高级」。
const isAgent = computed(() => props.assistant?.type === 'AGENT')
/**
 * 分区锚点（`#388` 判据 ①）。
 *
 * <p>`label` 是界面上看到的标题，`key` 是落到 `.section-title` 上的 id 后缀。★ 只列**这一份表单里真的存在**
 * 的分区：AGENT 才有「工具」「任务执行」，SIMPLE 少这两段 —— 一个点了不动的锚点，比没有锚点更让人怀疑页面坏了。
 */
const sections = computed<{ key: string; label: string }[]>(() =>
  isAgent.value
    ? [
        { key: 'identity', label: '身份' },
        { key: 'identity-layer', label: '角色与提示词' },
        { key: 'knowledge', label: '知识' },
        { key: 'tools', label: '工具' },
        { key: 'execution', label: '任务执行' },
        { key: 'output', label: '输出' }
      ]
    : [
        { key: 'identity', label: '身份' },
        { key: 'identity-layer', label: '角色与提示词' },
        { key: 'knowledge', label: '知识' },
        { key: 'output', label: '输出' }
      ]
)

/** 滚到某个分区标题。★ 抽屉的滚动容器是 `el-drawer__body`，`scrollIntoView` 会自己找过去。 */
function scrollToSection(key: string) {
  document.getElementById(`cfg-sec-${key}`)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}
// AGENT 的检索参数默认收起（设计：它不是 AGENT 的主配置，折叠为可选）；SIMPLE 展开。
const retrievalOpen = ref(false)
const toolsDirty = computed(
  () =>
    JSON.stringify([...boundTools.value].sort()) !==
      JSON.stringify([...toolsSnapshot.value].sort()) ||
    JSON.stringify([...boundBundles.value].sort()) !==
      JSON.stringify([...bundleSnapshot.value].sort())
)

/**
 * 拉这个应用的工具绑定。
 *
 * <p>失败不阻断配置编辑：工具区留在空态，保存时 `syncTools()` 看到没脏就不写它 ——
 * 不会被一次读失败顺手清空用户已有的绑定。
 */
async function loadTools() {
  if (!props.assistant?.id) {
    availableTools.value = []
    boundTools.value = []
    toolsSnapshot.value = []
    availableBundles.value = []
    boundBundles.value = []
    bundleSnapshot.value = []
    promptTools.value = []
    return
  }
  try {
    const [view, bundles] = await Promise.all([
      assistantsApi.getAssistantTools(props.assistant.id),
      listToolBundles().catch(() => [] as ToolBundle[]),
    ])
    availableTools.value = view.available
    boundTools.value = [...view.bound]
    toolsSnapshot.value = [...view.bound]
    availableBundles.value = bundles ?? []
    boundBundles.value = [...(view.boundBundleIds ?? [])]
    bundleSnapshot.value = [...(view.boundBundleIds ?? [])]
    promptTools.value = [...(view.promptTools ?? [])]
  } catch {
    availableTools.value = []
    boundTools.value = []
    toolsSnapshot.value = []
    availableBundles.value = []
    boundBundles.value = []
    bundleSnapshot.value = []
    promptTools.value = []
  }
}

/** 绑定有改动才写（PUT 是全量替换；不 dirty 就不发请求）。 */
async function syncTools() {
  if (!props.assistant || !toolsDirty.value) return
  const view = await assistantsApi.setAssistantTools(
    props.assistant.id,
    boundTools.value,
    boundBundles.value
  )
  boundTools.value = [...view.bound]
  toolsSnapshot.value = [...view.bound]
  boundBundles.value = [...(view.boundBundleIds ?? [])]
  bundleSnapshot.value = [...(view.boundBundleIds ?? [])]
}
// ★ 角色指令目录（只在打开抽屉时拉一次，size 200 足够覆盖当前规模）。
//   选中的名字**从目录里查**，不另存一份 —— 两份状态迟早对不上：
//   原先 pickedPrompts 是独立的 ref，而 fillForm 只填了 form.promptIds，
//   于是打开已有应用时"提示词"一栏永远显示"未选用"（promptIds 明明有值）。
const allPrompts = ref<PromptConfig[]>([])
const kbDraft = ref('')
const publishWarnings = ref<string[]>([])

const form = reactive({
  modelId: '',
  rolePrompt: '',
  promptIds: [] as string[],
  // ★ 0.14.0 A3：AGENT 任务预算。关闭 = 三格清空、跟随部署；开启后三格各自可空（空 = 跟随该格默认）。
  agentBudgetConfigured: false,
  agentMaxSteps: 8 as number | null,
  agentMaxToolRounds: 4 as number | null,
  agentMaxCallsPerRound: 5 as number | null,
  agentMaxTotalSeconds: 300 as number | null,
  kbIds: [] as string[],
  retrieval: {
    mode: 'HYBRID' as RetrievalMode,
    threshold: 0.6,
    topN: 5,
    noRefStrategy: 'REFUSE' as RetrievalParams['noRefStrategy'],
    // ★ 查询理解（10 §8.1）：后端 AssistantView.RetrievalView 一直回这三个字段，
    //   但页面从第 12 周做完起就没有入口 ⇒ 用户只能吃平台默认值，改不了。
    queryCount: 3,
    decomposeEnabled: true,
    maxSubQuestions: 3,
    // ★ 多跳（#283）：应用级也有一份，默认关 —— 与知识库级同样的口径（谁配谁生效，应用优先）
    multiHopEnabled: false,
    maxHops: 2,
    // ★ 三态：null = 跟随全局（默认关）；false = 本应用强制关 —— 与 null 语义不同，不能合并
    rerankListwise: null as boolean | null
  },
  prologue: '',
  multiTurn: true,
  thinkingEnabled: false,
  quickQuestions: [] as string[]
})

const rules: FormRules = {
  modelId: [{ required: true, message: '请选择对话模型', trigger: 'change' }],
  // ★ 0.14.0 · A2：角色设定不再必填 —— 只要选用了提示词，运行时也有身份约束。
  //   两者都空才拦（与发布校验同一口径，避免"保存能过、发布被拦"）。
  rolePrompt: [
    {
      trigger: 'blur',
      validator: (_rule, _value, callback) => {
        if (form.rolePrompt.trim() || form.promptIds.length) callback()
        else callback(new Error('请填写角色设定或选用至少一条提示词'))
      }
    }
  ]
}

const thinkingMode = computed<ThinkingMode>(() => {
  const model = chatModels.value.find((m) => m.id === form.modelId)
  return model?.thinking ?? 'NONE'
})

/** 模型声明的思考能力 → 配置页文案；开关只在 TOGGLEABLE 时出现。 */
const THINKING_MODE_LABEL: Record<ThinkingMode, string> = {
  NONE: '无',
  TOGGLEABLE: '可开关',
  ALWAYS_ON: '强制开启'
}

const thinkingModeHint = computed(() => {
  const model = chatModels.value.find((m) => m.id === form.modelId)
  if (!model) return '选择模型后按其思考能力呈现说明'
  if (model.thinking === 'NONE') return '该模型未声明思考能力，本应用不会发送 reasoning_effort'
  if (model.thinking === 'ALWAYS_ON') return '该模型始终思考、无法关闭，本应用不会发送 reasoning_effort'
  return `该模型可开关思考（${THINKING_MODE_LABEL[model.thinking]}）：开启发 high，关闭发 none`
})

const pickedKbs = computed(() =>
  form.kbIds
    .map((id) => allKbs.value.find((k) => k.id === id))
    .filter((k): k is KnowledgeBase => Boolean(k))
)

const availableKbs = computed(() => allKbs.value.filter((k) => !form.kbIds.includes(k.id)))

/**
 * 选用的提示词，按运行期顺序展示。
 *
 * <p>★ 后端 `AppBindingAdapter.promptTexts()` 的排序口径是 `typeId → roleName` 的稳定排序；
 * 这里必须逐字对齐，否则「配置页看到的顺序」与「模型收到的顺序」会不一致 —— 而那种不一致
 * 不会报错，只会让"为什么答案和预览不一样"无法归因（`#215`）。
 */
const pickedPrompts = computed(() =>
  form.promptIds
    .map((id) => allPrompts.value.find((p) => p.id === id))
    .filter((p): p is PromptConfig => Boolean(p))
    .sort((a, b) => {
      const byType = (a.typeId ?? '').localeCompare(b.typeId ?? '')
      return byType !== 0 ? byType : (a.roleName ?? '').localeCompare(b.roleName ?? '')
    })
)

/**
 * 运行期实际拼出的提示词块：先选用的模板（按上面的稳定顺序），最后是应用自己写的角色设定。
 *
 * <p>`rolePrompt` 放在最后是 `#215` 定下的口径：它是作者在这个应用上手写的最具体一段，
 * 与模板冲突时它赢；两者逐字相同时后端只留一份，这里也按同样规则展示。
 */
const effectivePromptBlocks = computed(() => {
  const blocks: { key: string; label: string; text: string }[] = []
  for (const p of pickedPrompts.value) {
    const text = (p.callWord ?? '').trim()
    if (!text || blocks.some((b) => b.text === text)) continue
    blocks.push({ key: p.id, label: `${p.icon ?? ''} ${p.roleName}`.trim(), text })
  }
  const own = form.rolePrompt.trim()
  if (own && !blocks.some((b) => b.text === own)) {
    blocks.push({ key: 'role-prompt', label: '角色设定（本应用）', text: own })
  }
  return blocks
})

const missingPromptCount = computed(
  () => form.promptIds.length - pickedPrompts.value.length
)

const removePrompt = (id: string) => {
  // 只解除"引用"：已经写进角色设定的文字不撤 —— 用户可能已经改过它，
  // 悄悄删掉那段话比留着更难解释。要改就手工改。
  form.promptIds = form.promptIds.filter((x) => x !== id)
}

const openPromptPicker = () => promptPickerRef.value?.open()

const addKb = (id: string) => {
  if (id && !form.kbIds.includes(id)) form.kbIds.push(id)
  kbDraft.value = ''
}

const removeKb = (id: string) => {
  form.kbIds = form.kbIds.filter((x) => x !== id)
}

const loadOptions = async () => {
  const [modelResult, kbResult, promptResult] = await Promise.all([
    modelsApi.listModels({ kind: 'CHAT', status: 'LOADED', size: 50 }),
    knowledgeApi.listKnowledgeBases({ size: 50 }).catch(() => ({ list: [], total: 0, page: 1, size: 50 })),
    // kind: 'ROLE' —— 提问模板是给用户看的问法示例，写进角色设定会把"身份"变成"问题"。
    // 拉失败不挡抽屉：提示词只是可选引用，缺它时按钮点了会各自报错（见 PromptPickerDialog）
    promptsApi
      .listPromptConfigs({ kind: 'ROLE', size: 200 })
      .catch(() => ({ list: [], total: 0, page: 1, size: 200 }))
  ])
  chatModels.value = modelResult.list
  allKbs.value = kbResult.list
  allPrompts.value = promptResult.list
}

const fillForm = (a: Assistant) => {
  // 这个抽屉只服务**简单应用**（编排应用走画布），所以 modelId 一定有；
  // 契约上它是可选的（编排没有），这里给空串兜底，交给下面的 onModelChange 走「未选」分支
  form.modelId = a.modelId ?? ''
  form.rolePrompt = a.rolePrompt
  form.promptIds = [...a.promptIds]
  // ★ 0.14.0 A3：预算三格「全空」= 跟随部署；只要有一格非空，就认为用户开过"单独配置"。
  //   空白格在输入框里回落到该格默认值，避免出现"已启用但输入框是空的"。
  const hasBudget =
    a.agentMaxSteps != null ||
    a.agentMaxToolRounds != null ||
    a.agentMaxCallsPerRound != null ||
    a.agentMaxTotalSeconds != null
  form.agentBudgetConfigured = hasBudget
  form.agentMaxSteps = a.agentMaxSteps ?? 8
  form.agentMaxToolRounds = a.agentMaxToolRounds ?? 4
  form.agentMaxCallsPerRound = a.agentMaxCallsPerRound ?? 5
  form.agentMaxTotalSeconds = a.agentMaxTotalSeconds ?? 300
  form.kbIds = [...a.kbIds]
  // ★ 查询理解三项在契约里是**可选**（第 12 周才加，老后端不回），而这里是无选项
  //   ⇒ 显式兜底成与后端 RetrievalBody.toDraft() 一致的默认值（3 / true / 3），
  //   否则保存时会把 undefined 发出去，语义变成"请后端按默认值重置"。
  form.retrieval = {
    ...a.retrieval,
    queryCount: a.retrieval.queryCount ?? 3,
    decomposeEnabled: a.retrieval.decomposeEnabled ?? true,
    maxSubQuestions: a.retrieval.maxSubQuestions ?? 3,
    multiHopEnabled: a.retrieval.multiHopEnabled ?? false,
    maxHops: a.retrieval.maxHops ?? 2,
    rerankListwise: a.retrieval.rerankListwise ?? null
  }
  form.prologue = a.prologue
  form.multiTurn = a.multiTurn
  form.thinkingEnabled = a.thinkingEnabled
  form.quickQuestions = [...a.quickQuestions]
  // AGENT 的检索参数是"高级/可选"，默认收起；SIMPLE 是主配置，始终展开。
  retrievalOpen.value = a.type !== 'AGENT'
  snapshot.value = JSON.stringify(toBody())
}

/**
 * 表单里有没有未保存的改动。
 *
 * ★ 用"快照 + 序列化比较"而不是逐字段判：字段会越加越多，逐字段判总会漏一个，
 * 而漏掉的那个恰好就是"改了但以为保存了"的那一个。`toBody()` 已经是提交形状，
 * 比它自己就够了。
 */
const snapshot = ref('')
const dirty = computed(() => !!props.assistant && JSON.stringify(toBody()) !== snapshot.value)

const loadPublishWarnings = async () => {
  if (!props.assistant?.id) {
    publishWarnings.value = []
    return
  }
  try {
    const check = await assistantsApi.checkAssistantBeforePublish(props.assistant.id)
    publishWarnings.value = check.items
      .filter((i: PublishCheckItem) => !i.passed)
      .map((i: PublishCheckItem) => `${i.label}${i.detail ? '：' + i.detail : ''}`)
  } catch {
    publishWarnings.value = []
  }
}

const toBody = () => ({
  name: props.assistant?.name ?? '',
  icon: props.assistant?.icon ?? '🤖',
  description: props.assistant?.description ?? '',
  modelId: form.modelId,
  kbIds: form.kbIds,
  rolePrompt: form.rolePrompt,
  promptIds: form.promptIds,
  retrieval: { ...form.retrieval },
  multiTurn: form.multiTurn,
  // ★ `#185`：思考开关已接入；这里原样回写用户的选择，模型是否接受由模板的 TOGGLEABLE 判定
  thinkingEnabled: form.thinkingEnabled,
  prologue: form.prologue,
  quickQuestions: form.quickQuestions.filter((q) => q.trim()),
  // ★ 0.14.0 A3：预算只对 AGENT 有意义。关闭时显式发 false + 三个 null，
  //   后端才会把库里已有的覆盖值清掉；不传则 PUT 的语义是"保持原值"。
  agentBudgetConfigured: props.assistant?.type === 'AGENT' && form.agentBudgetConfigured,
  agentMaxSteps:
    props.assistant?.type === 'AGENT' && form.agentBudgetConfigured ? form.agentMaxSteps : null,
  agentMaxToolRounds:
    props.assistant?.type === 'AGENT' && form.agentBudgetConfigured
      ? form.agentMaxToolRounds
      : null,
  agentMaxCallsPerRound:
    props.assistant?.type === 'AGENT' && form.agentBudgetConfigured
      ? form.agentMaxCallsPerRound
      : null,
  agentMaxTotalSeconds:
    props.assistant?.type === 'AGENT' && form.agentBudgetConfigured
      ? form.agentMaxTotalSeconds
      : null
})

watch(
  () => form.agentBudgetConfigured,
  (on) => {
    // 从"跟随部署"切到"单独配置"时，给三格一个可读的起点；用户仍可改。
    if (!on) return
    if (form.agentMaxSteps == null) form.agentMaxSteps = 8
    if (form.agentMaxToolRounds == null) form.agentMaxToolRounds = 4
    if (form.agentMaxCallsPerRound == null) form.agentMaxCallsPerRound = 5
    if (form.agentMaxTotalSeconds == null) form.agentMaxTotalSeconds = 300
  }
)

const saveDraft = async () => {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid || !props.assistant) return false
  saving.value = true
  try {
    await assistantsApi.updateAssistant(props.assistant.id, toBody())
    // ★ 工具是独立端点（全量替换）：只有勾选变化时才写，避免每次保存都重写一遍绑定。
    await syncTools()
    // ★ 提示词引用变了，它带入的工具也会变；必须重读，否则「来自提示词」停在旧快照 ——
    //   用户会以为提示词工具没生效（或已取消），而实际运行时是新的。
    await loadTools()
    snapshot.value = JSON.stringify(toBody())
    ElMessage.success('草稿已保存')
    emit('saved')
    await loadPublishWarnings()
    return true
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '保存失败')
    return false
  } finally {
    saving.value = false
  }
}

/**
 * 调试面板发现表单脏了、用户选择「保存并调试」：存成功后立刻把那一问发出去。
 *
 * ★ 不这样做的话用户要连点两下（保存 → 再点发送），而中间那一下很容易忘 ——
 * 忘了就又回到"测的是旧配置"，和没修一样。
 */
const onDebugNeedsSave = async () => {
  const ok = await saveDraft()
  if (ok) {
    await debugRef.value?.sendNow()
  }
}

const publish = async () => {
  if (!props.assistant) return
  publishing.value = true
  try {
    // 先存草稿再校验，避免用旧配置校验
    await assistantsApi.updateAssistant(props.assistant.id, toBody())
    await syncTools()
    // 发布前也要刷新：发布的是这份配置，提示词带入工具同样以最新引用为准。
    await loadTools()
    const check = await assistantsApi.checkAssistantBeforePublish(props.assistant.id)
    if (!check.passed) {
      publishWarnings.value = check.items
        .filter((i) => !i.passed)
        .map((i) => `${i.label}${i.detail ? '：' + i.detail : ''}`)
      const failed = check.items.filter((i) => !i.passed)
      await ElMessageBox.confirm(
        `发布前校验有 ${failed.length} 项未通过：\n${failed.map((i) => `· ${i.label}`).join('\n')}`,
        '无法发布',
        { type: 'warning', confirmButtonText: '去修改', showCancelButton: false }
      ).catch(() => undefined)
      return
    }
    await assistantsApi.setAssistantPublished(props.assistant.id, true)
    ElMessage.success('已发布')
    emit('published')
    emit('saved')
  } catch (error) {
    if (error instanceof ApiError) {
      if (error.code === ErrorCode.PUBLISH_CHECK_FAILED) {
        ElMessage.warning({ message: `${error.message}${error.hint ? '。' + error.hint : ''}`, duration: 6000 })
        await loadPublishWarnings()
      } else {
        ElMessage.error(error.message)
      }
    } else {
      ElMessage.error('发布失败')
    }
  } finally {
    publishing.value = false
  }
}

const reset = () => {
  formRef.value?.clearValidate()
  debugRef.value?.reset()
  publishWarnings.value = []
}

const open = async () => {
  visible.value = true
  loading.value = true
  try {
    await loadOptions()
    if (props.assistant) fillForm(props.assistant)
    await Promise.all([loadPublishWarnings(), loadTools()])
  } finally {
    loading.value = false
  }
}

watch(() => props.assistant, () => {
  if (visible.value && props.assistant) {
    fillForm(props.assistant)
    void loadTools()
  }
})

defineExpose({ open })
</script>

<style scoped>
.top-bar {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  margin-bottom: var(--space-md);
  padding-bottom: var(--space-sm);
  border-bottom: 1px solid var(--color-rule-2);
}

.body {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(280px, 340px);
  gap: var(--space-md);
  align-items: start;
}

.form {
  min-width: 0;
}

/* 表单密集：标签 12px、输入 14px、行间节奏统一到 --space-* */
.form :deep(.el-form-item__label) {
  font-size: var(--text-2xs);
  line-height: var(--leading-tight);
  color: var(--color-muted);
}

.form :deep(.el-form-item) {
  margin-bottom: var(--space-md);
}

.form :deep(.el-form-item__content) {
  font-size: var(--text-sm);
  line-height: var(--leading-body);
}

.hint {
  width: 100%;
  color: var(--color-muted);
  line-height: var(--leading-body);
}

.prompt-tags,
.kb-tags {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2xs);
  width: 100%;
}

.qq-row {
  display: flex;
  gap: var(--space-2xs);
  width: 100%;
  margin-bottom: var(--space-2xs);
}

.debug-col {
  padding: var(--space-md);
  position: sticky;
  top: 0;
}

.tool-box {
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
}

.prompt-tool-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2xs);
  margin-top: var(--space-2xs);
}

/* 0.14.0 · A2/A3：配置分区标题 —— 让「这一屏在配什么」可扫读，而不是一条长表单 */
.section-title {
  margin: var(--space-lg) 0 var(--space-sm);
  padding-bottom: var(--space-2xs);
  border-bottom: 1px solid var(--color-rule-2);
  font-size: var(--text-sm);
  font-weight: 600;
  color: var(--color-ink);
  /* 锚点跳过来时，别让标题贴到抽屉顶边（`#388` 判据 ①） */
  scroll-margin-top: var(--space-md);
}
.section-title:first-of-type {
  margin-top: 0;
}
/* 分区锚点：顶部一排 chip，点一下跳到对应分区（`#388` 判据 ①） */
.section-nav {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2xs);
  margin-right: var(--space-sm);
}
.section-link {
  padding: 1px 8px;
  border: 1px solid var(--color-rule-2);
  border-radius: 999px;
  background: transparent;
  color: var(--color-muted);
  font-size: var(--text-xs);
  line-height: 1.6;
  cursor: pointer;
}
.section-link:hover {
  color: var(--color-ink);
  border-color: var(--color-rule);
}
.prompt-preview {
  width: 100%;
  margin-top: var(--space-2xs);
}
.preview-block {
  margin-bottom: var(--space-sm);
}
.preview-label {
  font-size: var(--text-2xs);
  color: var(--color-muted);
  margin-bottom: var(--space-2xs);
}
.preview-text {
  margin: 0;
  padding: var(--space-xs);
  max-height: 180px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--color-sunken);
  border-radius: var(--radius-sm);
  font-family: inherit;
  font-size: var(--text-xs);
  line-height: var(--leading-body);
  color: var(--color-ink);
}
.budget-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: var(--space-sm);
  width: 100%;
  margin-top: var(--space-2xs);
}
.budget-grid label {
  display: flex;
  flex-direction: column;
  gap: var(--space-3xs);
}
.budget-off {
  opacity: 0.55;
}
</style>
