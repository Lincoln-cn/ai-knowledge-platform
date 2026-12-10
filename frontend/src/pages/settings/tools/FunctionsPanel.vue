<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createFunction,
  deleteFunction,
  listFunctions,
  updateFunction,
  type FunctionDefinition,
} from '@/api/functionLibrary'

/**
 * 函数库（0.19.0 · C3）。
 *
 * ★ 这里写的是“平台侧会执行的代码”，所以只给 system:manage；界面也把边界写在明处：
 *   无网络、只读根文件系统、不挂载会话工作区、默认 10 秒、最多 30 秒。
 * ★ 参数 Schema 单独编辑而不是做表单生成器：C3 先把能力与安全边界做实，
 *   等函数真的多起来再做“按 Schema 生成表单”这一层。
 */
const rows = ref<FunctionDefinition[]>([])
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const editing = ref<FunctionDefinition | null>(null)
const form = ref({
  name: '',
  displayName: '',
  description: '',
  parametersText: '{"type":"object","properties":{}}',
  code: 'import json, sys\n\ndata = json.load(sys.stdin)\nprint(data.get("text", ""))',
  timeoutMs: 10_000,
  enabled: true,
})

const title = computed(() => (editing.value ? `编辑函数 · ${editing.value.displayName}` : '新建函数'))
const enabledCount = computed(() => rows.value.filter((row) => row.enabled).length)

const load = async () => {
  loading.value = true
  try {
    rows.value = (await listFunctions()) ?? []
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '函数库读取失败')
  } finally {
    loading.value = false
  }
}

const openCreate = () => {
  editing.value = null
  form.value = {
    name: '',
    displayName: '',
    description: '',
    parametersText: '{"type":"object","properties":{}}',
    code: 'import json, sys\n\ndata = json.load(sys.stdin)\nprint(data.get("text", ""))',
    timeoutMs: 10_000,
    enabled: true,
  }
  dialogVisible.value = true
}

const openEdit = (row: FunctionDefinition) => {
  editing.value = row
  form.value = {
    name: row.name,
    displayName: row.displayName,
    description: row.description,
    parametersText: JSON.stringify(row.parameters, null, 2),
    code: row.code,
    timeoutMs: row.timeoutMs,
    enabled: row.enabled,
  }
  dialogVisible.value = true
}

const save = async () => {
  const f = form.value
  if (!f.name.trim() || !f.displayName.trim() || !f.description.trim()) {
    ElMessage.warning('标识、显示名、说明都不能为空')
    return
  }
  let parameters: Record<string, unknown>
  try {
    const parsed: unknown = JSON.parse(f.parametersText)
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error('根必须是对象')
    }
    parameters = parsed as Record<string, unknown>
  } catch {
    ElMessage.warning('参数 Schema 必须是合法的 JSON 对象')
    return
  }
  if (!f.code.trim()) {
    ElMessage.warning('函数代码不能为空')
    return
  }
  saving.value = true
  try {
    const body = {
      name: f.name.trim(),
      displayName: f.displayName.trim(),
      description: f.description.trim(),
      parameters,
      code: f.code,
      timeoutMs: f.timeoutMs,
      enabled: f.enabled,
    }
    if (editing.value) {
      await updateFunction(editing.value.id, body)
      ElMessage.success('函数已更新，下一轮对话生效')
    } else {
      await createFunction(body)
      ElMessage.success('函数已创建；到应用里勾选它才会被模型看到')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

const toggle = async (row: FunctionDefinition, next: boolean) => {
  try {
    await updateFunction(row.id, {
      name: row.name,
      displayName: row.displayName,
      description: row.description,
      parameters: row.parameters,
      code: row.code,
      timeoutMs: row.timeoutMs,
      enabled: next,
    })
    ElMessage.success(next ? `已启用「${row.displayName}」` : `已停用「${row.displayName}」`)
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
    await load()
  }
}

const remove = async (row: FunctionDefinition) => {
  try {
    await ElMessageBox.confirm(
      `删除「${row.displayName}」后，已绑定它的应用下一轮就看不到这个工具；脚本本身不可恢复。`,
      '删除函数',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
    await deleteFunction(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

onMounted(load)
</script>

<template>
  <section class="panel" role="tabpanel" aria-label="函数库">
    <div class="fn-head">
      <div>
        <p class="fn-lead">
          函数是“你写 Python、模型按 <code>fn_&lt;标识&gt;</code> 调用”。执行在无网络、只读、不挂载会话工作区的容器里；
          默认 10 秒，最多 30 秒。
        </p>
        <p class="fn-meta">共 {{ rows.length }} 个函数 · 已启用 {{ enabledCount }} 个</p>
      </div>
      <el-button type="primary" @click="openCreate">新建函数</el-button>
    </div>

    <el-table v-loading="loading" :data="rows" size="small" class="fn-table">
      <el-table-column label="函数" min-width="210">
        <template #default="{ row }">
          <div class="fn-name">{{ row.displayName }}</div>
          <code class="fn-code">{{ row.name }}</code>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="说明" min-width="260" show-overflow-tooltip />
      <el-table-column label="超时" width="96" align="right">
        <template #default="{ row }">{{ row.timeoutMs / 1000 }}s</template>
      </el-table-column>
      <el-table-column label="状态" width="88" align="center">
        <template #default="{ row }">
          <el-switch
            :model-value="row.enabled"
            size="small"
            @change="(value: string | number | boolean) => toggle(row, Boolean(value))"
          />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="120" align="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <p class="fn-empty">还没有函数。先建一个只做纯计算的函数，再到应用里勾选它。</p>
      </template>
    </el-table>

    <div class="fn-note">
      ★ 函数库不是文件工具：脚本拿不到会话工作区，也不会产生产物。要读写文件请用 Read/Write/Edit，
      要临时跑一段带文件的 Python 请用 python 工具。
    </div>

    <el-dialog v-model="dialogVisible" :title="title" width="760px" destroy-on-close>
      <el-form label-position="top" class="fn-form">
        <div class="fn-grid">
          <el-form-item label="标识（模型看到 fn_ 前缀）" required>
            <el-input v-model="form.name" placeholder="extract_amount" />
          </el-form-item>
          <el-form-item label="显示名" required>
            <el-input v-model="form.displayName" placeholder="提取金额" />
          </el-form-item>
        </div>
        <el-form-item label="说明（模型靠它判断何时调用）" required>
          <el-input v-model="form.description" placeholder="从一段文本里提取金额，返回数字" />
        </el-form-item>
        <div class="fn-grid">
          <el-form-item label="超时（毫秒，1000–30000）">
            <el-input-number v-model="form.timeoutMs" :min="1000" :max="30000" :step="1000" />
          </el-form-item>
          <el-form-item label="启用">
            <el-switch v-model="form.enabled" />
          </el-form-item>
        </div>
        <el-form-item label="参数 Schema（JSON，根必须是 object）">
          <el-input v-model="form.parametersText" type="textarea" :rows="5" class="fn-editor" />
        </el-form-item>
        <el-form-item label="Python 代码（stdin 读 JSON，stdout 写结果）">
          <el-input v-model="form.code" type="textarea" :rows="12" class="fn-editor" />
        </el-form-item>
        <p class="fn-boundary">
          边界：<code>--network none</code> · 只读根文件系统 · 无工作区挂载 · 非 root · 128MB / 0.5 CPU / 32 进程。
          失败与耗时统一进 <code>tool.invoke</code> 审计。
        </p>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.fn-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-md);
  padding: var(--space-md) var(--space-md) var(--space-sm);
}
.fn-lead {
  margin: 0;
  max-width: 760px;
  line-height: var(--leading-body);
  color: var(--text-2);
}
.fn-lead code,
.fn-boundary code {
  font-size: 12px;
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--surface-2);
}
.fn-meta {
  margin: 6px 0 0;
  color: var(--text-3);
  font-size: 12px;
}
.fn-table {
  padding: 0 var(--space-md);
}
.fn-name {
  font-weight: 600;
}
.fn-code {
  font-size: 12px;
  color: var(--text-3);
}
.fn-empty {
  margin: 0;
  color: var(--text-3);
}
.fn-note {
  margin: var(--space-sm) var(--space-md) var(--space-md);
  padding: 8px 10px;
  border-left: 2px solid var(--border-2);
  color: var(--text-3);
  font-size: 12px;
  line-height: 1.7;
}
.fn-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-md);
}
.fn-editor :deep(textarea) {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.6;
}
.fn-boundary {
  margin: 0;
  color: var(--text-3);
  font-size: 12px;
  line-height: 1.7;
}
@media (max-width: 720px) {
  .fn-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
