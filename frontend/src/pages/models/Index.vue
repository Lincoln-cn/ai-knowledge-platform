<template>
  <div class="page">
    <PageHeader title="模型" desc="对话、向量化与重排用的模型，都在这里登记、加载与探测。">
      <template #actions>
        <el-button size="small" :icon="Refresh" :loading="loading" @click="fetchList">刷新</el-button>
        <el-button size="small" :icon="Connection" @click="openProviders">服务商</el-button>
        <el-button size="small" type="primary" @click="openCreate">添加模型</el-button>
      </template>
    </PageHeader>

    <div class="filters panel">
      <el-input
        v-model="query.keyword"
        size="small"
        placeholder="搜索模型名称或基础模型"
        style="width: 230px"
        clearable
        @keyup.enter="onFilterChange"
        @clear="onFilterChange"
      />
      <el-select v-model="query.kind" size="small" placeholder="全部类型" style="width: 130px" @change="onFilterChange">
        <el-option label="全部类型" value="" />
        <!-- ★ 取值必须是契约码（SCREAMING_SNAKE），不是小写形态：mock 与后端都是按
             `m.kind === 'CHAT' / 'EMBEDDING'` 比的，传 'chat' 会永远筛出 0 条（issue #23）。 -->
        <el-option label="对话模型" value="CHAT" />
        <el-option label="向量模型" value="EMBEDDING" />
      </el-select>
      <el-select v-model="query.status" size="small" placeholder="全部状态" style="width: 130px" @change="onFilterChange">
        <el-option label="全部状态" value="" />
        <el-option v-for="s in STATUSES" :key="s" :label="labelOf(MODEL_STATUS_LABELS, s)" :value="s" />
      </el-select>
      <el-select v-model="query.providerId" size="small" placeholder="全部服务商" style="width: 150px" @change="onFilterChange">
        <el-option label="全部服务商" value="" />
        <el-option v-for="p in providerOptions" :key="p.id" :label="p.name" :value="p.id" />
      </el-select>
      <span class="micro muted">
        共 {{ total }} 个注册模型
        <template v-if="localOnnx?.enabled"> · 另有 1 个进程内 ONNX 向量模型</template>
        <template v-if="loadingCount">
          · <span class="live">{{ loadingCount }} 个加载中，自动刷新</span>
        </template>
      </span>
    </div>

    <!--
      本地 ONNX 运行时（#191 / #397）：状态与释放属于模型管理，不放在「检索引擎」参数页。
      ★ 三个进程内模型共用一套释放动作；向量化模型常驻（close 是 no-op），只有重排与实体识别可释放。
    -->
    <div class="onnx-release panel">
      <div class="onnx-release-text">
        <div class="card-title">本地 ONNX 运行时</div>
        <div class="micro muted">
          三个进程内模型都是首次用到时加载；释放后下次用到会自动重新加载。向量化模型常驻，不参与释放。
        </div>
      </div>
      <div class="onnx-release-actions">
        <span v-if="onnxError" class="micro err-text">读取失败：{{ onnxError }}</span>
        <span v-else class="micro muted">
          已加载 {{ loadedOnnxCount }} · 可释放 {{ releasableOnnxCount }}
        </span>
        <el-button size="small" :loading="onnxLoading" @click="fetchOnnxModels">刷新</el-button>
        <el-button
          size="small"
          type="warning"
          plain
          :disabled="!releasableOnnxCount"
          :loading="releasingOnnx"
          @click="releaseOnnx"
        >
          释放可释放的
        </el-button>
      </div>
    </div>

    <!--
      本地 ONNX（进程内）向量模型（#191 的说明补齐）。
      ★ 它不是 `ai_model` 里的一行：进程内懒加载，没有上游 load 生命周期。
        所以它不放进模型卡片网格（那张卡片的高度会把整行模型卡都撑高），
        改成网格上方一条紧凑的「运行时模型」条：状态、文件、路径、动作一行看完。
    -->
    <section v-loading="loading" class="onnx-runtime panel">
      <div class="onnx-main">
        <div class="onnx-head">
          <span class="onnx-title ellipsis" :title="localOnnx?.model || '本地 ONNX 向量模型'">
            {{ localOnnx?.model || '本地 ONNX 向量模型' }}
          </span>
          <el-tag size="small" effect="plain" type="info">进程内 ONNX</el-tag>
          <span class="status" :class="localOnnxStateClass">
            <i class="dot" :class="localOnnxDot" />
            {{ localOnnxStateLabel }}
          </span>
        </div>

        <p class="onnx-desc micro muted">
          在本进程里直接做向量化，不用另起服务。第一次用到时才加载；
          「未预热」表示文件在、还没用过。它不参与下方列表的「加载 / 卸载」。
        </p>

        <div class="onnx-facts micro">
          <span><span class="onnx-key">类型</span>向量 · 进程内推理</span>
          <span>
            <span class="onnx-key">文件</span>
            {{ localOnnx ? (localOnnx.filesPresent ? '已就位' : '缺失') : '未知' }}
          </span>
          <span class="onnx-path" :title="localOnnx?.modelPath">
            <span class="onnx-key">模型</span>
            <code>{{ fileOf(localOnnx?.modelPath) }}</code>
          </span>
          <span v-if="localOnnx" class="onnx-path" :title="localOnnx.tokenizerPath">
            <span class="onnx-key">分词器</span>
            <code>{{ fileOf(localOnnx.tokenizerPath) }}</code>
          </span>
        </div>

        <div v-if="localOnnx?.reason" class="onnx-note micro">
          {{ localOnnx.reason }}
        </div>
        <div v-if="localOnnxError" class="onnx-note err micro">
          <b>状态读取失败：</b>{{ localOnnxError }}
          <el-button link size="small" @click="fetchLocalOnnx">重试</el-button>
        </div>
      </div>

      <div class="onnx-actions">
        <el-button
          v-if="localOnnx?.enabled && !localOnnx.ready"
          size="small"
          type="primary"
          :loading="warmingUp"
          @click="warmUp"
        >预热本地模型</el-button>
        <span v-else-if="localOnnx?.ready" class="micro muted">已就绪</span>
        <span v-else class="micro muted">
          {{ localOnnx ? '未启用（走上游）' : '状态读取中' }}
        </span>
      </div>
    </section>

    <!--
      重排（cross-encoder）模型（#352）。
      ★ 和上面那条同样的理由：它不是 `ai_model` 里的一行，`ModelKind` 里也没有 RERANK。
        区别是它**只读** —— 换重排模型 = 换 onnx 文件 + 重启 + 重取 B3 读数，不是改一个字段，
        所以这里只给状态，不给任何按钮（给了按钮就是在暗示"改一下就行"）。
    -->
    <section class="onnx-runtime panel rerank-runtime">
      <div class="onnx-main">
        <div class="onnx-head">
          <span class="onnx-title ellipsis" :title="rerank?.model || 'bge-reranker-base'">
            {{ rerank?.model || 'bge-reranker-base' }}
          </span>
          <el-tag size="small" effect="plain" type="warning">cross-encoder 重排</el-tag>
          <span class="status" :class="rerankStateClass">
            <i class="dot" :class="rerankDot" />
            {{ rerankStateLabel }}
          </span>
        </div>

        <p class="onnx-desc micro muted">
          检索的第二道工序：先粗召回一批，再用这个重排模型按相关性重新排序前
          {{ rerank?.topK ?? 10 }} 条。<b>调「窗口」比换模型有用</b> ——
          窗口小只影响第一名，窗口够大才同时改善命中与引用准确率。
          它不参与下方列表的「加载 / 卸载」。
        </p>

        <div class="onnx-facts micro">
          <span><span class="onnx-key">类型</span>重排 · 检索后处理</span>
          <span>
            <span class="onnx-key">权重</span>
            <el-tooltip
              content="从文件名推断。量化版在窗口 10 上会掉引用准确率，不建议换"
              placement="top"
            >{{ rerank?.weights ?? '未知' }}</el-tooltip>
          </span>
          <span><span class="onnx-key">窗口</span>{{ rerank?.topK ?? '—' }} 条</span>
          <span>
            <span class="onnx-key">文件</span>
            {{ rerank ? (rerank.filesPresent ? '已就位' : '缺失') : '未知' }}
          </span>
          <span class="onnx-path" :title="rerank?.modelPath">
            <span class="onnx-key">模型</span>
            <code>{{ fileOf(rerank?.modelPath) }}</code>
          </span>
          <span v-if="rerank" class="micro muted">
            <span class="onnx-key">二次精排</span>
            {{
              rerank.listwiseEnabled
                ? `已开（前 ${rerank.listwiseTopK} 条）`
                : '关闭'
            }}
          </span>
        </div>

        <div v-if="rerank?.reason" class="onnx-note micro">{{ rerank.reason }}</div>
        <div v-if="rerankError" class="onnx-note err micro">
          <b>状态读取失败：</b>{{ rerankError }}
          <el-button link size="small" @click="fetchRerank">重试</el-button>
        </div>
      </div>

      <div class="onnx-actions">
        <span class="micro muted">只读 · 在「检索引擎」里改</span>
      </div>
    </section>

    <!--
      实体识别（NER）模型（#369）。
      ★ 与重排那条同样：它不在 `ai_model` 里，`ModelKind` 里也没有 NER ——
        它是进程内模型，由 `app.entity.recognizer` + 模型目录决定。
        只读：换它 = 换 onnx 文件 + 改配置 + 重启，不是改一个字段。
    -->
    <section class="onnx-runtime panel ner-runtime">
      <div class="onnx-main">
        <div class="onnx-head">
          <span class="onnx-title ellipsis" :title="ner?.impl || '实体识别（NER）'">
            {{ ner?.impl || '实体识别（NER）' }}
          </span>
          <el-tag size="small" effect="plain" type="info">进程内 · 实体识别</el-tag>
          <span class="status" :class="nerStateClass">
            <i class="dot" :class="nerDot" />
            {{ nerStateLabel }}
          </span>
        </div>

        <p class="onnx-desc micro muted">
          文档入库时抽机构与人名，抽出来的实体进 <code>kb_entity</code>，供「实体」页签查看与归并。
          关系（隶属 / 下设 / 负责 / 释义）由<b>标记词规则</b>给出，不是这个模型给的 ——
          模型只负责认出实体。
        </p>

        <div class="onnx-facts micro">
          <span><span class="onnx-key">类型</span>实体识别 · 抽取阶段</span>
          <span>
            <span class="onnx-key">接口能力</span>
            {{ ner ? ner.supportedTypes.join(' / ') : '未知' }}
          </span>
          <span>
            <span class="onnx-key">配置</span>
            {{ ner?.configured ?? '未知' }}
          </span>
          <span>
            <span class="onnx-key">文件</span>
            {{ nerFilesText }}
          </span>
          <span>
            <span class="onnx-key">已加载</span>
            {{ ner ? (ner.loaded ? '是（已用过）' : '否（首次抽取时才读）') : '未知' }}
          </span>
          <span class="onnx-path" :title="ner?.modelDir">
            <span class="onnx-key">模型</span>
            <code>{{ fileOf(ner?.modelDir) }}</code>
          </span>
        </div>

        <div v-if="ner?.reason" class="onnx-note micro">{{ ner.reason }}</div>
        <div v-if="nerError" class="onnx-note err micro">
          <b>状态读取失败：</b>{{ nerError }}
          <el-button link size="small" @click="fetchNer">重试</el-button>
        </div>
      </div>

      <div class="onnx-actions">
        <span class="micro muted">只读 · 改配置后需重启</span>
      </div>
    </section>

    <div ref="gridEl" v-loading="loading" class="grid">
      <el-card v-for="m in list" :key="m.id" shadow="never" class="model-card" :class="{ failed: m.status === 'LOAD_FAILED' }">
        <div class="mc-head">
          <span class="mc-name ellipsis">{{ m.name }}</span>
          <el-tag v-if="m.builtin" size="small" effect="plain" type="info">内置</el-tag>
          <span class="grow" />
          <span class="status" :class="statusClassOf(m)">
            <el-icon v-if="m.status === 'LOADING'" class="is-loading"><Loading /></el-icon>
            <i v-else class="dot" :class="statusDotOf(m)" />
            {{ statusLabelOf(m) }}
          </span>
        </div>

        <dl class="mc-facts">
          <div class="fact">
            <dt class="label">类型</dt>
            <dd>
              {{ KIND_LABEL[m.kind] }} · {{ labelOf(SUPPLIER_LABELS, m.supplier) }}
              <el-tag v-if="isLocalOnnx(m)" size="small" effect="plain" type="info" class="onnx-tag">
                进程内 ONNX
              </el-tag>
            </dd>
          </div>
          <div class="fact">
            <dt class="label">基础模型</dt>
            <dd class="ellipsis">{{ m.baseModel }}</dd>
          </div>
          <div v-if="m.providerName || m.legacyDirect" class="fact">
            <dt class="label">服务商</dt>
            <dd class="ellipsis">
              <template v-if="m.providerName">
                {{ m.providerName }}
                <el-tag v-if="m.egress === 'LOCAL'" size="small" effect="plain" type="success">不出网</el-tag>
                <el-tag v-else-if="m.egress" size="small" effect="plain" type="warning">出网</el-tag>
              </template>
              <template v-else>
                <span class="micro muted">直连（未走服务商）</span>
              </template>
            </dd>
          </div>
          <div class="fact">
            <dt class="label">{{ m.kind === 'EMBEDDING' ? '向量维度' : '上下文窗口' }}</dt>
            <dd>
              <template v-if="m.kind === 'EMBEDDING'">
                <span class="num">{{ m.dimension }}</span> 维
                <span class="micro muted">（建库时定下，改要重建）</span>
              </template>
              <template v-else>
                <template v-if="m.contextWindow">
                  <span class="num">{{ m.contextWindow.toLocaleString() }}</span> tokens
                </template>
                <span v-else class="micro muted">未探测</span>
              </template>
            </dd>
          </div>
          <div v-if="m.kind === 'CHAT'" class="fact">
            <dt class="label">能力</dt>
            <dd class="caps">
              <span class="cap">
                <i class="dot" :class="CAP_DOT[m.thinking]" />
                思考：{{ THINKING_LABEL[m.thinking] }}
              </span>
              <span class="cap">
                <i class="dot" :class="CAP_DOT[m.tools]" />
                工具：{{ TOOLS_LABEL[m.tools] }}
              </span>
            </dd>
          </div>
        </dl>

        <p v-if="m.remark" class="mc-remark micro muted">{{ m.remark }}</p>

        <div v-if="m.status === 'LOAD_FAILED'" class="notice err mc-fail">
          <el-icon><WarningFilled /></el-icon>
          <span>
            <!-- 可读排查原因（契约 loadError，仅 LOAD_FAILED 有值）；没有原因时才退回静态文案 -->
            <b>{{ labelOf(MODEL_STATUS_LABELS, m.status) }}：</b>{{ m.loadError || '原因未知' }}
            <span class="micro">点「重新加载」可重试。</span>
          </span>
        </div>

        <div class="mc-actions">
          <el-button
            v-if="m.status !== 'LOADING'"
            link size="small" type="primary"
            @click="reload(m)"
          >{{ loadLabelOf(m) }}</el-button>
          <el-button v-else link size="small" disabled>加载中…</el-button>

          <el-button link size="small" type="primary" @click="openEdit(m)">编辑</el-button>

          <!-- 能力探测：后端 2026-10 已有端点，页面此前零消费（#79 的第三格读数之一） -->
          <el-button
            link
            size="small"
            type="primary"
            :loading="probingId === m.id"
            :disabled="probingId !== null && probingId !== m.id"
            @click="probe(m)"
          >
            探测能力
          </el-button>

          <!-- 内置模型不可删 —— 按钮直接不渲染，而不是渲染后报错 -->
          <!-- ★ #300：有引用时按钮上先写出「N 处引用」—— 用户在看到弹框之前就知道这条删不干净；
               点下去不是直接删，而是先列明细、再要求二次确认（禁止"点一下就没"）。 -->
          <el-button
            v-if="!m.builtin"
            link
            size="small"
            type="danger"
            @click="remove(m)"
          >删除<span v-if="m.referenceCount">（{{ m.referenceCount }} 处引用）</span></el-button>
          <span v-else class="micro muted">内置模型不可删除</span>
        </div>
      </el-card>

      <!-- 错误态 ≠ 空态：请求失败不能伪装成「暂无模型」 -->
      <div v-if="error" class="empty panel error-state">
        <div class="empty-title">加载失败</div>
        <hr class="rule-2" />
        <p class="micro muted">{{ error }}</p>
        <el-button size="small" type="primary" @click="onFilterChange">重试</el-button>
      </div>
      <div v-else-if="!loading && !list.length" class="empty panel">
        <div class="empty-title">暂无模型</div>
        <hr class="rule-2" />
        <p class="micro muted">
          {{ query.keyword || query.kind || query.status ? '当前筛选下没有模型' : '还没有注册任何模型' }}
        </p>
        <el-button size="small" type="primary" @click="openCreate">添加模型</el-button>
      </div>
    </div>

    <div v-if="total > pageSize" class="pager">
      <el-pagination
        v-model:current-page="query.page"
        :page-size="pageSize"
        layout="total, prev, pager, next"
        :total="total"
        @current-change="fetchList"
      />
    </div>

    <ModelFormDialog
      ref="formRef"
      :model="editing"
      @saved="onSaved"
    />

    <!--
      ★ #300：有引用时**禁止直接删**，先列明细再二次确认。
        这一层不是"给后端 409 配个好看的弹框"——它是让用户在点下去之前就有判断依据：
        删掉这行会弄坏哪几个应用、哪几个库、多少篇文档、哪个平台默认键。
    -->
    <el-dialog
      v-model="refDialog.visible"
      title="这条模型还有引用"
      width="560px"
      :close-on-click-modal="!refDialog.deleting"
    >
      <div v-if="refDialog.loading" class="ref-loading">正在核对引用…</div>
      <template v-else-if="refDialog.refs">
        <p class="ref-lead">
          「<b>{{ refDialog.model?.name }}</b>」仍被
          <b>{{ refTotal }}</b> 处引用。直接删除会让下面这些功能失效：
        </p>
        <ul class="ref-list">
          <li v-if="refDialog.refs.apps.length">
            <span class="ref-key">应用</span>
            <span class="ref-val">
              {{ refDialog.refs.apps.map((a) => a.name).join('、') }}
              <span class="micro muted">（删除后无法提问）</span>
            </span>
          </li>
          <li v-if="refDialog.refs.knowledgeBases.length">
            <span class="ref-key">知识库</span>
            <span class="ref-val">
              {{ refDialog.refs.knowledgeBases.map((k) => k.name).join('、') }}
              <span class="micro muted">（检索与灌库都会失败）</span>
            </span>
          </li>
          <li v-if="refDialog.refs.documents > 0">
            <span class="ref-key">文档</span>
            <span class="ref-val">
              {{ refDialog.refs.documents.toLocaleString() }} 篇
              <span class="micro muted">（这些库下的未删文档，向量将无法再被检索）</span>
            </span>
          </li>
          <li v-if="refDialog.refs.defaultKeys.length">
            <span class="ref-key">平台默认</span>
            <span class="ref-val">
              {{ refDialog.refs.defaultKeys.join('、') }}
              <span class="micro muted">（新建应用/检索会取不到默认模型）</span>
            </span>
          </li>
        </ul>
        <div class="notice err ref-warn">
          <el-icon><WarningFilled /></el-icon>
          <span>
            <b>强制删除不会自动改绑：</b>上面这些引用会留下一个指向已删模型的 id，
            相关页面会开始报错，需要你事后逐个改绑。
          </span>
        </div>
        <div v-if="refDialog.error" class="ref-error">{{ refDialog.error }}</div>
      </template>

      <template #footer>
        <el-button :disabled="refDialog.deleting" @click="refDialog.visible = false">取消</el-button>
        <el-button
          type="danger"
          :loading="refDialog.deleting"
          :disabled="refDialog.loading"
          @click="forceRemove"
        >我了解后果，强制删除</el-button>
      </template>
    </el-dialog>

  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Connection, Loading, Refresh, WarningFilled } from '@element-plus/icons-vue'
import { modelsApi, providersApi } from '@/api'
import type { LocalOnnxStatus, ModelInfo, ModelKind, ModelReference, ModelStatus, NerStatus, OnnxModelStatus, RerankStatus } from '@/api/models'
import { ApiError } from '@/api/types'
import PageHeader from '@/components/PageHeader.vue'
import ModelFormDialog from './components/ModelFormDialog.vue'
import { MODEL_STATUS_LABELS, SUPPLIER_LABELS, labelOf } from '@/constants/labels'

const STATUSES: ModelStatus[] = ['NOT_LOADED', 'LOADING', 'LOADED', 'LOAD_FAILED']

const KIND_LABEL: Record<ModelKind, string> = {
  CHAT: '对话',
  EMBEDDING: '向量',
  TTS: '语音合成',
  STT: '语音识别',
  IMAGE: '图像生成'
}
const THINKING_LABEL = {
  NONE: '无',
  TOGGLEABLE: '可开关',
  ALWAYS_ON: '强制开启'
} as const
const TOOLS_LABEL = {
  UNSUPPORTED: '不支持',
  SUPPORTED: '支持',
  PARALLEL: '支持并行'
} as const
const STATUS_CLASS: Record<ModelStatus, string> = {
  NOT_LOADED: 'st-idle',
  LOADING: 'st-loading',
  LOADED: 'st-ok',
  LOAD_FAILED: 'st-err'
}
const STATUS_DOT: Record<ModelStatus, string> = {
  NOT_LOADED: '',
  LOADING: 'warn',
  LOADED: 'ok',
  LOAD_FAILED: 'err'
}
/** 能力三态的点色：不支持=灰、可开关/支持=琥珀、强制/并行=绿 */
const CAP_DOT: Record<string, string> = {
  NONE: '',
  TOGGLEABLE: 'warn',
  ALWAYS_ON: 'ok',
  UNSUPPORTED: '',
  SUPPORTED: 'warn',
  PARALLEL: 'ok'
}

const route = useRoute()
const router = useRouter()

const list = ref<ModelInfo[]>([])
const total = ref(0)
const loading = ref(false)
const error = ref<string | null>(null)
/** 正在探测能力的模型 id（同一时刻只允许一个，避免并发探测把上游打满）。 */
const probingId = ref<string | null>(null)
const pageSize = ref(12)

/**
 * 每页条数不能写死。
 *
 * ★ 卡片网格是 `auto-fill + minmax(340px, 1fr)`：列数随可用宽度变（常见 3～6 列）。
 * 写死 12 在 5 列时是「2 行 + 2 张」，第三行只坐 2 张，看起来像少了一页。
 * 这里按实际列数 × 固定行数算每页条数，保证除最后一页外每页都排满。
 */
const GRID_MIN_CARD_PX = 340
const GRID_ROWS = 3
const gridEl = ref<HTMLElement | null>(null)
let gridObserver: ResizeObserver | null = null
let resizeTimer: ReturnType<typeof setTimeout> | null = null

/** 从网格的实际列宽反推列数；间距必须读 computed，不能假设 token 值 */
const measurePageSize = () => {
  const el = gridEl.value
  if (!el || !el.clientWidth) return pageSize.value
  const gap = Number.parseFloat(getComputedStyle(el).columnGap) || 0
  const columns = Math.max(1, Math.floor((el.clientWidth + gap) / (GRID_MIN_CARD_PX + gap)))
  return columns * GRID_ROWS
}

/** 宽度变化时只在列数真的变了才重拉，避免拖窗口时连打接口 */
const applyResponsivePageSize = () => {
  const next = measurePageSize()
  if (next === pageSize.value) return
  pageSize.value = next
  const maxPage = Math.max(1, Math.ceil(total.value / next))
  if (query.page > maxPage) query.page = maxPage
  fetchList().then(schedule)
}

const onGridResize = () => {
  if (resizeTimer) clearTimeout(resizeTimer)
  resizeTimer = setTimeout(applyResponsivePageSize, 120)
}

/**
 * 本地 ONNX（进程内）状态。
 *
 * ★ 它与 `m.status` 是两套状态：ONNX 由进程内懒加载，不走上游 load 生命周期。
 * 这里读后端 `/models/local-onnx`，不能拿 `NOT_LOADED` 冒充（#191）。
 */
const localOnnx = ref<LocalOnnxStatus | null>(null)
const localOnnxError = ref<string | null>(null)
const warmingUp = ref(false)
/** 重排模型状态（#352）：只读，不参与列表与加载生命周期 */
const rerank = ref<RerankStatus | null>(null)
const rerankError = ref<string | null>(null)
const ner = ref<NerStatus | null>(null)
const nerError = ref<string | null>(null)

/** 三个运行时模型的加载/可释放状态（#397：释放是运维动作，归模型管理） */
const onnxModels = ref<OnnxModelStatus[]>([])
const onnxError = ref<string | null>(null)
const onnxLoading = ref(false)
const releasingOnnx = ref(false)
const loadedOnnxCount = computed(() => onnxModels.value.filter((m) => m.loaded).length)
const releasableOnnxCount = computed(
  () => onnxModels.value.filter((m) => m.loaded && m.releasable).length
)

/** 筛选/分页入 URL —— 刷新与直链不丢状态（一.2） */
const query = reactive({
  keyword: (route.query.keyword as string) ?? '',
  kind: ((route.query.kind as string) ?? '') as ModelKind | '',
  status: ((route.query.status as string) ?? '') as ModelStatus | '',
  // ★ 服务商页的「N 个模型」就是靠这个直达的：点了要能看到那 N 条，而不是"跳过来自己找"
  providerId: (route.query.providerId as string) ?? '',
  page: Number(route.query.page) || 1
})

/** 把当前筛选/分页写回 URL（replace 不产生历史记录） */
const syncUrl = () => {
  router.replace({
    query: {
      ...(query.keyword ? { keyword: query.keyword } : {}),
      ...(query.kind ? { kind: query.kind } : {}),
      ...(query.status ? { status: query.status } : {}),
      ...(query.providerId ? { providerId: query.providerId } : {}),
      ...(query.page > 1 ? { page: String(query.page) } : {})
    }
  })
}

/** 服务商下拉的候选（`#289` 打磨：服务商页点「N 个模型」跳过来时要能看见是哪个服务商） */
const providerOptions = ref<{ id: string; name: string }[]>([])

/** 全平台「加载中」的模型数 —— 跨页统计，不是只看当前页 */
const globalLoadingCount = ref(0)
const loadingCount = computed(() =>
  Math.max(globalLoadingCount.value, list.value.filter((m) => m.status === 'LOADING').length)
)

const fetchList = async () => {
  loading.value = true
  error.value = null
  try {
    const result = await modelsApi.listModels({
      keyword: query.keyword || undefined,
      kind: query.kind || undefined,
      status: query.status || undefined,
      providerId: query.providerId || undefined,
      page: query.page,
      size: pageSize.value
    })
    list.value = result.list
    total.value = result.total
    // 页长改成响应式后，旧 URL 里的页码可能已经越界（例如 5 页变 4 页）——夹回最后一页
    const lastPage = Math.max(1, Math.ceil(result.total / pageSize.value))
    if (query.page > lastPage) {
      query.page = lastPage
      await fetchList()
    }
  } catch (e) {
    // 错误态 ≠ 空态：请求失败不能伪装成「暂无模型」（一.1）
    error.value = e instanceof ApiError ? e.message : '加载模型列表失败，请检查网络后重试'
    list.value = []
    total.value = 0
  } finally {
    loading.value = false
  }
}

/**
 * 本地 ONNX 状态：后端 `/models/local-onnx`。
 * ★ 失败时置 null，但**不隐藏整块**（#191 的说明补齐）：错误写进 `localOnnxError`，
 * 卡片照常显示「状态未知 + 原因 + 重试」。整块消失会让"接口 404 / 403"看起来像"这台机器没有 ONNX"。
 */
const fetchLocalOnnx = async () => {
  try {
    localOnnx.value = await modelsApi.getLocalOnnxStatus()
    localOnnxError.value = null
  } catch (e) {
    localOnnx.value = null
    localOnnxError.value =
      e instanceof ApiError ? e.message : '读取本地 ONNX 状态失败（接口不可达）'
  }
}

const isLocalOnnx = (m: ModelInfo) =>
  Boolean(localOnnx.value?.enabled && m.baseModel === localOnnx.value.model)

/**
 * 只取文件名，不把整条绝对路径摊在界面上。
 *
 * ★ 盘符与目录结构是运维要看的东西，不是所有人每天必读的；完整路径仍留在
 * `title` 里（鼠标停一下就出来），而界面上只回答"是不是它"这一个问题。
 */
const fileOf = (path?: string | null) => {
  if (!path) return '读取中…'
  const parts = path.split(/[\\/]/)
  return parts[parts.length - 1] || path
}

/**
 * 重排模型状态：后端 `/models/rerank`（#352）。
 *
 * ★ 与上面同样的口径：读失败时**保留整块**并把原因写进 `rerankError` ——
 * 整块消失会让"接口不可达"看起来像"这台机器没有重排"。
 */
const fetchRerank = async () => {
  try {
    rerank.value = await modelsApi.getRerankStatus()
    rerankError.value = null
  } catch (e) {
    rerank.value = null
    rerankError.value =
      e instanceof ApiError ? e.message : '读取重排模型状态失败（接口不可达）'
  }
}

const rerankStateLabel = computed(() => {
  const s = rerank.value
  if (!s) return rerankError.value ? '状态未知（读取失败）' : '读取中…'
  if (!s.enabled) return '未启用'
  if (!s.filesPresent) return '模型文件缺失'
  return '可用'
})

const rerankStateClass = computed(() => {
  const s = rerank.value
  if (!s) return rerankError.value ? 'st-err' : 'st-idle'
  if (!s.enabled) return 'st-idle'
  return s.filesPresent ? 'st-ok' : 'st-err'
})

const rerankDot = computed(() => {
  const s = rerank.value
  if (!s) return rerankError.value ? 'err' : ''
  if (!s.enabled) return ''
  return s.filesPresent ? 'ok' : 'err'
})

/**
 * 实体识别（NER）状态：后端 `/models/ner`（#369）。
 *
 * ★ 与重排那条同一口径：读失败时保留整块、把原因写进 `nerError` ——
 * 整块消失会让"接口不可达"看起来像"这台机器没有 NER"。
 */
const fetchNer = async () => {
  try {
    ner.value = await modelsApi.getNerStatus()
    nerError.value = null
  } catch (e) {
    ner.value = null
    nerError.value = e instanceof ApiError ? e.message : '读取实体识别状态失败（接口不可达）'
  }
}

const nerStateLabel = computed(() => {
  const s = ner.value
  if (!s) return nerError.value ? '状态未知（读取失败）' : '读取中…'
  if (s.reason) return '不可用'
  return s.loaded ? '可用' : '可用（未加载）'
})

const nerStateClass = computed(() => {
  const s = ner.value
  if (!s) return nerError.value ? 'st-err' : 'st-idle'
  return s.reason ? 'st-err' : 'st-ok'
})

const nerDot = computed(() => {
  const s = ner.value
  if (!s) return nerError.value ? 'err' : ''
  return s.reason ? 'err' : 'ok'
})

/** 三个文件的状态合成一句 —— 缺哪个要能一眼看出来，而不是笼统一个「缺失」。 */
const nerFilesText = computed(() => {
  const s = ner.value
  if (!s) return '未知'
  const missing = [
    s.modelFilePresent ? '' : 'model.onnx',
    s.tokenizerPresent ? '' : 'tokenizer.json',
    s.configFilePresent ? '' : 'config.json'
  ].filter(Boolean)
  return missing.length ? `缺 ${missing.join(' / ')}` : '已就位'
})

/**
 * 三个运行时模型的状态（#397）。
 *
 * ★ 释放是**运维动作**：后端一次释放所有可释放的模型，常驻的跳过。
 * 所以这里只给一个动作，不给每个模型单独的「释放」——那会暗示可以只放一个。
 */
const fetchOnnxModels = async () => {
  onnxLoading.value = true
  try {
    onnxModels.value = await modelsApi.getOnnxModels()
    onnxError.value = null
  } catch (e) {
    onnxModels.value = []
    onnxError.value = e instanceof ApiError ? e.message : '读取运行状态失败（接口不可达）'
  } finally {
    onnxLoading.value = false
  }
}

const releaseOnnx = async () => {
  releasingOnnx.value = true
  try {
    const result = await modelsApi.releaseOnnxModels()
    onnxModels.value = result.models
    if (result.released > 0) {
      ElMessage.success(`已释放 ${result.released} 个模型；下次用到时会自动重新加载`)
    } else if (result.skipped > 0) {
      ElMessage.warning(`${result.skipped} 个模型正在使用中，已跳过；等这次任务跑完再试`)
    } else {
      ElMessage.info('没有可释放的模型（都没加载，或都常驻）')
    }
    // 重排 / 实体识别的卡片也读「已加载」，释放后一起刷新，避免卡片还写着"已用过"
    await Promise.all([fetchRerank(), fetchNer()])
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '释放失败')
  } finally {
    releasingOnnx.value = false
  }
}

const localOnnxStateLabel = computed(() => {
  const s = localOnnx.value
  if (!s) return localOnnxError.value ? '状态未知（读取失败）' : '读取中…'
  if (!s.enabled) return '未启用（走上游）'
  if (s.ready) return '已就绪'
  if (!s.filesPresent) return '模型文件缺失'
  if (s.reason && s.reason.includes('失败')) return '预热失败'
  return '未预热'
})

const localOnnxStateClass = computed(() => {
  const s = localOnnx.value
  if (!s) return localOnnxError.value ? 'st-err' : 'st-idle'
  if (!s.enabled) return 'st-idle'
  if (s.ready) return 'st-ok'
  if (!s.filesPresent || (s.reason && s.reason.includes('失败'))) return 'st-err'
  return 'st-idle'
})

const localOnnxDot = computed(() => {
  const s = localOnnx.value
  if (!s) return localOnnxError.value ? 'err' : ''
  if (!s.enabled) return ''
  if (s.ready) return 'ok'
  if (!s.filesPresent || (s.reason && s.reason.includes('失败'))) return 'err'
  return 'warn'
})

const statusLabelOf = (m: ModelInfo) =>
  isLocalOnnx(m) ? localOnnxStateLabel.value : labelOf(MODEL_STATUS_LABELS, m.status)

const statusClassOf = (m: ModelInfo) =>
  isLocalOnnx(m) ? localOnnxStateClass.value : STATUS_CLASS[m.status]

const statusDotOf = (m: ModelInfo) => {
  if (!isLocalOnnx(m)) return STATUS_DOT[m.status]
  const s = localOnnx.value
  if (!s || !s.enabled) return ''
  if (s.ready) return 'ok'
  if (!s.filesPresent || (s.reason && s.reason.includes('失败'))) return 'err'
  return 'warn'
}

/** 本地 ONNX 的「加载」应叫「预热」—— 它不是问上游，而是初始化进程内 session。 */
const loadLabelOf = (m: ModelInfo) => {
  if (isLocalOnnx(m)) return localOnnx.value?.ready ? '重新预热' : '预热'
  return m.status === 'LOADED' ? '重新加载' : '加载'
}

const warmUp = async () => {
  warmingUp.value = true
  try {
    localOnnx.value = await modelsApi.warmUpLocalOnnx()
    ElMessage.success('本地 ONNX 已预热')
    await fetchList()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '预热本地 ONNX 失败')
  } finally {
    warmingUp.value = false
  }
}

/**
 * 跨页刷新：轮询时另外查一次「全部加载中」的 total，保证第 2 页的
 * "加载中"也能被感知 —— 否则 loadingCount 只看当前页，翻页后轮询就停了。
 */
const fetchGlobalLoadingCount = async () => {
  try {
    const result = await modelsApi.listModels({ status: 'LOADING', size: 1 })
    globalLoadingCount.value = result.total
  } catch {
    // 静默：计数失败不影响主列表
  }
}

/**
 * 轮询：加上限与退避（P2 文档 §8.5「加上限与退避，但不要改成 SSE」）。
 * - 最多 30 次（约 30×(1.5→8s) ≈ 3 分钟），之后自动停并提示
 * - 间隔从 1.5s 线性退避到 8s，避免后端卡住时无限每 1.5s 打一枪
 */
const MAX_POLLS = 30
const BASE_INTERVAL = 1500
const MAX_INTERVAL = 8000
let pollCount = 0
let timer: ReturnType<typeof setTimeout> | null = null

const clearTimer = () => {
  if (timer) clearTimeout(timer)
  timer = null
}

const nextInterval = () =>
  Math.min(BASE_INTERVAL + pollCount * 250, MAX_INTERVAL)

const schedule = () => {
  clearTimer()
  if (!loadingCount.value || document.hidden) {
    pollCount = 0
    return
  }
  if (pollCount >= MAX_POLLS) {
    ElMessage.info('模型加载较慢，自动刷新已暂停。可手动点「刷新」继续跟踪')
    pollCount = 0
    return
  }
  const interval = nextInterval()
  pollCount += 1
  timer = setTimeout(async () => {
    await Promise.all([
      fetchList(),
      fetchGlobalLoadingCount(),
      fetchLocalOnnx(),
      fetchRerank(),
      fetchNer(),
      fetchOnnxModels()
    ])
    schedule()
  }, interval)
}

const onVisibility = () => {
  if (document.hidden) {
    clearTimer()
    return
  }
  // 回到前台立即补一次，不等下一个周期
  Promise.all([
    fetchList(),
    fetchGlobalLoadingCount(),
    fetchLocalOnnx(),
    fetchRerank(),
    fetchNer(),
    fetchOnnxModels()
  ]).then(schedule)
}

/** 服务商下拉的候选（`#289` 打磨：从服务商页点「N 个模型」跳过来时，得能看出筛的是哪个） */
const fetchProviders = async () => {
  try {
    providerOptions.value = (await providersApi.listProviders()).map((p) => ({ id: p.id, name: p.name }))
  } catch {
    // 候选拉不到不算致命：筛选条少一个选项，不影响列表本身
  }
}

onMounted(() => {
  document.addEventListener('visibilitychange', onVisibility)
  // 首次渲染就按当前列数定页长，避免先按 12 拉一次再改成 15（会闪一下）
  pageSize.value = measurePageSize()
  if (gridEl.value) {
    gridObserver = new ResizeObserver(onGridResize)
    gridObserver.observe(gridEl.value)
  }
  Promise.all([
    fetchList(),
    fetchGlobalLoadingCount(),
    fetchLocalOnnx(),
    fetchRerank(),
    fetchNer(),
    fetchOnnxModels()
  ]).then(schedule)
  fetchProviders()
})

onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', onVisibility)
  clearTimer()
  gridObserver?.disconnect()
  gridObserver = null
  if (resizeTimer) clearTimeout(resizeTimer)
  resizeTimer = null
})

/* ── 筛选切换时重置 page（否则停在空页）+ 同步 URL ── */
const onFilterChange = () => {
  query.page = 1
  syncUrl()
  fetchList().then(schedule)
}

watch(() => query.page, () => {
  syncUrl()
})

// URL → 筛选/分页：浏览器前进/后退、页内改 hash 时界面跟随。
// 值比较后再赋值，避免与 syncUrl 互写成环；只在真变了时才拉列表。
watch(
  () => [route.query.keyword, route.query.kind, route.query.status, route.query.providerId, route.query.page],
  () => {
    const kw = route.query.keyword ? String(route.query.keyword) : ''
    const kind = route.query.kind ? String(route.query.kind) : ''
    const status = route.query.status ? String(route.query.status) : ''
    const providerId = route.query.providerId ? String(route.query.providerId) : ''
    const pg = route.query.page ? Number(route.query.page) || 1 : 1
    if (
      kw === query.keyword &&
      kind === query.kind &&
      status === query.status &&
      providerId === query.providerId &&
      pg === query.page
    )
      return
    query.keyword = kw
    query.kind = kind as ModelKind | ''
    query.status = status as ModelStatus | ''
    query.providerId = providerId
    query.page = pg
    fetchList().then(schedule)
  }
)

/* ── 操作 ── */
const formRef = ref<InstanceType<typeof ModelFormDialog>>()
const editing = ref<ModelInfo | null>(null)

// ★ 服务商不再是从模型页弹出来的一个抽屉：它有自己的页面（`/settings/providers`）。
//   同一条功能只留一个落点 —— 否则「模型页的抽屉」与「配置页的列表」会各自漂移。
const openProviders = () => router.push('/settings/providers')

const openCreate = () => {
  editing.value = null
  formRef.value?.open()
}

const openEdit = (model: ModelInfo) => {
  editing.value = model
  formRef.value?.open()
}

const onSaved = () => {
  fetchList().then(schedule)
}

const reload = async (model: ModelInfo) => {
  try {
    const local = isLocalOnnx(model)
    await modelsApi.loadModel(model.id)
    ElMessage.success(
      local
        ? `已提交预热「${model.name}」，本地 ONNX 需要一点时间初始化`
        : `已提交加载「${model.name}」，加载需要一点时间`
    )
    await Promise.all([fetchList(), fetchLocalOnnx()])
    schedule()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '提交加载失败')
  }
}

/**
 * 能力探测（契约 `POST /models/:id/probe`）。
 *
 * ★ 这个按钮以前不存在：后端端点落了、页面零消费，用户只能靠"手工声明"填能力三态。
 * ★ 探测只回答"上游现在报什么"，**不回写模型行**（`source` 由后端决定；本端点不落库），
 *   所以成功后不重新拉列表 —— 拉回来也是同一行，反而让人以为改过了。
 */
const probe = async (model: ModelInfo) => {
  probingId.value = model.id
  try {
    const cap = await modelsApi.probeModelCapability(model.id)
    const parts = [`思考 ${THINKING_LABEL[cap.thinking]}`, `工具 ${TOOLS_LABEL[cap.tools]}`]
    if (cap.contextWindow) parts.push(`上下文 ${cap.contextWindow.toLocaleString()} tokens`)
    if (cap.dimension) parts.push(`${cap.dimension} 维`)
    parts.push(cap.source === 'PROBED' ? '探测' : '手工声明')
    ElMessage.success(`探测完成：${parts.join(' · ')}（未改动已保存的配置）`)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '探测失败，请检查服务商是否可达')
  } finally {
    probingId.value = null
  }
}

/**
 * 引用面弹框（`#300`）。
 *
 * ★ 为什么不是"弹个 confirm 就够"：一句"还有引用，删不了"没有信息量 —— 用户不知道该先去改绑哪个应用。
 *   这里把后端 409 里的明细（应用/库/文档/默认键）直接摊开，并且**把后果写在同一屏**：
 *   "强制删除不会自动改绑，这些引用会悬空"。没有这句话，强制删除就只是"点两次的普通删除"。
 */
const refDialog = reactive({
  visible: false,
  loading: false,
  deleting: false,
  model: null as ModelInfo | null,
  refs: null as ModelReference | null,
  error: null as string | null
})

/** 弹框里那句"仍被 N 处引用"用的总数：与卡片上的 `referenceCount` 同一个口径。 */
const refTotal = computed(() => {
  const r = refDialog.refs
  if (!r) return 0
  return r.apps.length + r.knowledgeBases.length + r.documents + r.defaultKeys.length + r.models
})

/** 把 409 的 `details` 收窄成引用面；不是那个形状就返回 null（不能把 unknown 直接当真）。 */
const asReference = (details: unknown): ModelReference | null => {
  if (!details || typeof details !== 'object') return null
  const maybe = details as Partial<ModelReference>
  if (!Array.isArray(maybe.apps) || !Array.isArray(maybe.knowledgeBases)) return null
  return {
    apps: maybe.apps,
    knowledgeBases: maybe.knowledgeBases,
    documents: maybe.documents ?? 0,
    defaultKeys: maybe.defaultKeys ?? [],
    models: maybe.models ?? 0,
    modelNames: maybe.modelNames ?? []
  }
}

/**
 * 打开引用面弹框。`known` 有值时直接用（409 带回来的那份，已经是最新的），
 * 否则现拉一次 —— 列表里的 `referenceCount` 只说明"有"，说明不了"是谁"。
 */
const openReferenceDialog = async (model: ModelInfo, known?: ModelReference) => {
  refDialog.model = model
  refDialog.refs = known ?? null
  refDialog.error = null
  refDialog.visible = true
  if (known) return
  refDialog.loading = true
  try {
    refDialog.refs = await modelsApi.getModelReferences(model.id)
  } catch (e) {
    refDialog.error = e instanceof ApiError ? e.message : '读取引用失败，仍可尝试强制删除'
  } finally {
    refDialog.loading = false
  }
}

const remove = async (model: ModelInfo) => {
  // ★ #300：有引用 ⇒ 不弹删除确认，改弹引用面。用户必须先看到"哪几个应用会坏"，
  //   再决定要不要强制 —— 这一步替掉了原来那句"删除后使用该模型的应用将无法提问"的空话。
  if (model.referenceCount && model.referenceCount > 0) {
    await openReferenceDialog(model)
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除后使用该模型的应用将无法提问。确认删除「${model.name}」？`,
      '确认删除模型',
      { type: 'warning', confirmButtonText: '删除' }
    )
  } catch {
    // 用户点了取消 —— 不是错误，静默返回
    return
  }
  try {
    await modelsApi.deleteModel(model.id)
    ElMessage.success('已删除')
    await fetchList()
  } catch (e) {
    // ★ 列表里的 referenceCount 可能是几分钟前的：这期间新绑定了一条应用 ⇒ 后端 409。
    //   这时不能只说"删除失败"，要把明细接过来弹出来（否则用户永远不知道该改绑什么）。
    const refs = e instanceof ApiError ? asReference(e.details) : null
    if (refs) {
      await openReferenceDialog(model, refs)
      return
    }
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}

/** 二次确认之后的强制删除。★ 后端不会替我们改绑任何行 —— 弹框里已经把后果写清楚了。 */
const forceRemove = async () => {
  const model = refDialog.model
  if (!model) return
  refDialog.deleting = true
  try {
    await modelsApi.deleteModel(model.id, true)
    refDialog.visible = false
    ElMessage.success(`已强制删除「${model.name}」，记得把上面列出的引用改绑到别的模型`)
    await fetchList()
  } catch (e) {
    refDialog.error = e instanceof ApiError ? e.message : '强制删除失败'
  } finally {
    refDialog.deleting = false
  }
}
</script>

<style scoped>
.filters {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  flex-wrap: wrap;
  padding: var(--space-sm) var(--space-md);
}

.live {
  color: var(--color-accent);
  font-weight: 500;
}

/* 本地 ONNX 运行时：状态与释放的入口（#397），放在三张运行时卡片之前 */
.onnx-release {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-md);
  margin-bottom: var(--space-sm);
  padding: var(--space-sm) var(--space-md);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius);
  background: var(--color-sunken);
}

.onnx-release-text {
  min-width: 0;
}

.onnx-release-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--space-xs);
  flex-wrap: wrap;
}

.err-text {
  color: var(--color-danger);
}

/* 本地 ONNX：网格上方的一条「运行时模型」，不参与模型卡片的行高 */
.onnx-runtime {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-md);
  margin-bottom: var(--space-sm);
  padding: var(--space-sm) var(--space-md);
  border: 1px solid var(--color-accent-line);
  border-radius: var(--radius);
  background: var(--color-accent-soft);
}

.onnx-main {
  min-width: 0;
  flex: 1;
}

.onnx-head {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  min-width: 0;
}

.onnx-title {
  max-width: 320px;
  font-family: var(--font-mono);
  font-size: var(--text-sm);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.onnx-desc {
  margin: var(--space-2xs) 0 0;
  line-height: var(--leading-body);
}

.onnx-facts {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-3xs) var(--space-md);
  margin-top: var(--space-2xs);
  color: var(--color-ink-2);
}

.onnx-facts > span {
  display: inline-flex;
  align-items: baseline;
  gap: var(--space-2xs);
  min-width: 0;
}

.onnx-key {
  color: var(--color-muted);
}

.onnx-path {
  max-width: 420px;
}

.onnx-path code {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--text-2xs);
}

.onnx-note {
  margin-top: var(--space-2xs);
  padding: var(--space-2xs) var(--space-xs);
  border-radius: var(--radius-sm);
  background: var(--color-surface);
  color: var(--color-ink-2);
}

.onnx-note.err {
  color: var(--color-danger);
}

.onnx-actions {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  padding-top: var(--space-3xs);
}

.onnx-tag {
  margin-left: var(--space-2xs);
  vertical-align: middle;
}

.grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: var(--space-sm);
  min-height: 120px;
}

.model-card {
  border-radius: var(--radius);
  display: flex;
  flex-direction: column;
}

.model-card :deep(.el-card__body) {
  padding: var(--space-md);
  height: 100%;
  display: flex;
  flex-direction: column;
}

.model-card.failed {
  border-color: color-mix(in oklch, var(--color-danger) 30%, var(--color-rule));
}

.mc-head {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
}

.mc-name {
  font-family: var(--font-mono);
  font-size: var(--text-sm);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  max-width: 62%;
}

.status {
  display: inline-flex;
  align-items: center;
  flex-shrink: 0;
  gap: var(--space-2xs);
  font-size: var(--text-2xs);
  white-space: nowrap;
}

.st-idle {
  color: var(--color-muted);
}

.st-loading {
  color: var(--color-accent);
}

.st-ok {
  color: var(--color-ok);
}

.st-err {
  color: var(--color-danger);
}

.mc-facts {
  margin: var(--space-sm) 0 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2xs);
  flex: 1;
}

.fact {
  display: flex;
  align-items: baseline;
  gap: var(--space-xs);
  font-size: var(--text-2xs);
  line-height: var(--leading-body);
}

.fact dt {
  width: 72px;
  flex-shrink: 0;
  color: var(--color-muted);
}

.fact dd {
  margin: 0;
  min-width: 0;
  color: var(--color-ink-2);
  font-variant-numeric: tabular-nums;
}

.caps {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-xs) var(--space-sm);
}

.cap {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3xs);
  font-size: var(--text-2xs);
}

.mc-remark {
  margin: var(--space-xs) 0 0;
  line-height: var(--leading-body);
}

.mc-fail {
  display: flex;
  align-items: flex-start;
  gap: var(--space-2xs);
  margin-top: var(--space-xs);
  font-size: var(--text-2xs);
}

.mc-actions {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  margin-top: var(--space-sm);
  padding-top: var(--space-xs);
  border-top: 1px solid var(--color-rule-2);
}

.empty {
  grid-column: 1 / -1;
  padding: var(--space-xl) var(--space-md);
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-xs);
}

.error-state {
  border-color: color-mix(in oklch, var(--color-danger) 30%, var(--color-rule));
}

.empty .rule-2 {
  width: 48px;
}

.pager {
  display: flex;
  justify-content: flex-end;
}

/* ── 引用面弹框（#300）──
   版式：左边固定宽度的"类别"，右边是一整行名字。名字可能很长（应用名），
   所以用 min-width: 0 + overflow-wrap，否则 flex 子项会被撑破而不是折行。 */
.ref-loading {
  padding: var(--space-md) 0;
  color: var(--color-muted);
  font-size: 14px;
}

.ref-lead {
  margin: 0 0 var(--space-sm);
  line-height: 1.6;
}

.ref-list {
  margin: 0 0 var(--space-sm);
  padding: 0;
  list-style: none;
}

.ref-list li {
  display: flex;
  gap: var(--space-sm);
  padding: 6px 0;
  border-bottom: 1px dashed var(--color-rule);
}

.ref-key {
  flex: 0 0 68px;
  color: var(--color-muted);
  font-size: 13px;
}

.ref-val {
  min-width: 0;
  flex: 1;
  overflow-wrap: anywhere;
  line-height: 1.6;
}

.ref-warn {
  margin-top: var(--space-sm);
}

.ref-error {
  margin-top: var(--space-xs);
  color: var(--color-danger);
  font-size: var(--text-sm);
}
</style>
