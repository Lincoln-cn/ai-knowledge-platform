<template>
  <NodeContainer :nodeModel="nodeModel">
    <!-- 画布卡片的只读摘要：这个节点最该一眼看到的是「要收几项」 -->
    <template #essential>
      表单 ·
      <template v-if="fieldCount">{{ fieldCount }} 个字段</template>
      <template v-else>未定义字段</template>
    </template>

    <h5 class="title-decoration-1 mb-8">节点设置</h5>
    <el-card shadow="never" class="card-never">
      <el-form @submit.prevent :model="form_data" label-position="top">
        <el-form-item label="表单字段">
          <div v-if="!fieldCount" class="empty-hint">还没有字段。加一个，用户运行时才会被问到。</div>
          <div v-for="(field, index) in form_data.formFields" :key="index" class="field-block">
            <!--
              ★★ 两行、每格带固定小标题（`#386` 判据 4）。

              原先五个控件挤在一行 flex 里（label / key / 类型 / 必填 / 删除），而"字段名"和"变量名"
              只靠 placeholder 区分 —— 一旦用户输入，placeholder 就消失，两个框看起来一模一样：
              他不知道哪个是"运行时问用户的那句话"、哪个是"后面节点里 `form_data.xxx` 引用的名字"。
              判据要的是"配置项名称与运行时输入框一一对齐"，而 placeholder 不是名称。
            -->
            <div class="field-row">
              <div class="field-cell">
                <span class="field-cap">字段名（运行时问用户的那句话）</span>
                <el-input
                  :model-value="field.label"
                  placeholder="例如：入住日期"
                  class="field-label"
                  @update:model-value="updateField(index, 'label', $event)"
                />
              </div>
              <div class="field-cell">
                <span class="field-cap">变量名（后续节点用 form_data.xxx 引用）</span>
                <el-input
                  :model-value="field.key"
                  placeholder="例如：checkin_date"
                  class="field-key"
                  @update:model-value="updateField(index, 'key', $event)"
                />
              </div>
            </div>
            <div class="field-row">
              <div class="field-cell field-type">
                <span class="field-cap">类型</span>
                <el-select
                  :model-value="field.type"
                  class="field-type-sel"
                  @change="updateField(index, 'type', $event)"
                >
                  <el-option label="单行文本" value="text" />
                  <el-option label="多行文本" value="textarea" />
                  <el-option label="数字" value="number" />
                  <el-option label="日期" value="date" />
                  <el-option label="下拉选择" value="select" />
                </el-select>
              </div>
              <div class="field-cell field-req">
                <span class="field-cap">是否必填</span>
                <el-checkbox
                  :model-value="field.required"
                  @change="updateField(index, 'required', $event)"
                >
                  必填
                </el-checkbox>
              </div>
              <el-button link type="danger" @click="removeField(index)">删除</el-button>
            </div>
            <el-input
              :model-value="field.placeholder"
              placeholder="输入框提示（可空，例如：例如：杭州 3 天）"
              class="field-placeholder"
              @update:model-value="updateField(index, 'placeholder', $event)"
            />
          </div>
          <el-button class="mt-8" @click="addField">添加字段</el-button>
        </el-form-item>

        <el-form-item label="引导文案">
          <el-input
            :model-value="form_data.contentFormat"
            type="textarea"
            :rows="4"
            placeholder="填表格前对用户说的话"
            @update:model-value="updateContentFormat"
          />
          <div class="doc-hint">
            <code v-pre>{{form}}</code> 会被替换成表单本身，别删它。
          </div>
        </el-form-item>

        <el-form-item label="提交即结束">
          <el-switch :model-value="form_data.asResult" @change="updateAsResult" />
          <div class="doc-hint">
            <template v-if="form_data.asResult">用户提交这份表单后，流程直接结束，不再往下走。</template>
            <template v-else>用户提交后继续走后面的节点，填的内容写进 form_data。</template>
          </div>
        </el-form-item>
      </el-form>
    </el-card>
  </NodeContainer>
</template>

<script setup lang="ts">
import { set } from 'lodash-es'
import NodeContainer from '@/pages/workflow/components/common/NodeContainer.vue'
import { ref, computed } from 'vue'

const props = defineProps<{ nodeModel: any }>()

/**
 * `props.nodeModel` 是 LogicFlow 的模型对象，不是 Vue 的响应式对象：
 * 只改 `properties.node_data` 里的字段，模板不会重渲染（同 search-dataset-node 的坑）。
 * 这里同样用版本号 `tick` 建依赖。
 *
 * ★ 数组一律**换新引用**后再写回：原地 push/splice 不会让 computed 重算，
 *   而"看起来改了、保存下去还是旧的"是这一片最容易出的错。
 */
const tick = ref(0)

const defaultContentFormat = '你好，请先填写下面的内容：\n{{form}}\n填写后点击【提交】。'

const form_data = computed({
  get: () => {
    void tick.value
    const existing = props.nodeModel.properties.node_data
    if (existing) return existing
    set(props.nodeModel.properties, 'node_data', {
      formFields: [],
      contentFormat: defaultContentFormat,
      asResult: true
    })
    return props.nodeModel.properties.node_data
  },
  set: (value) => {
    set(props.nodeModel.properties, 'node_data', value)
    tick.value++
  }
})

const fieldCount = computed(() => {
  void tick.value
  return Array.isArray(form_data.value.formFields) ? form_data.value.formFields.length : 0
})

function writeFields(fields: any[]) {
  // 换新数组再写回：原地改元素不会触发重渲染
  set(props.nodeModel.properties.node_data, 'formFields', fields)
  tick.value++
}

function nextKey(): string {
  const taken = new Set(
    (props.nodeModel.properties.node_data?.formFields ?? []).map((f: any) => f?.key)
  )
  let n = 1
  while (taken.has(`field_${n}`)) n += 1
  return `field_${n}`
}

function addField() {
  const fields = [...(props.nodeModel.properties.node_data?.formFields ?? [])]
  fields.push({
    key: nextKey(),
    label: `字段 ${fields.length + 1}`,
    type: 'text',
    required: false,
    placeholder: ''
  })
  writeFields(fields)
}

function removeField(index: number) {
  const fields = [...(props.nodeModel.properties.node_data?.formFields ?? [])]
  fields.splice(index, 1)
  writeFields(fields)
}

function updateField(index: number, key: string, value: unknown) {
  const fields = (props.nodeModel.properties.node_data?.formFields ?? []).map(
    (f: any, i: number) => (i === index ? { ...f, [key]: value } : f)
  )
  writeFields(fields)
}

function updateContentFormat(value: string) {
  set(props.nodeModel.properties.node_data, 'contentFormat', value)
  tick.value++
}

function updateAsResult(value: boolean) {
  set(props.nodeModel.properties.node_data, 'asResult', value)
  tick.value++
}
</script>

<style lang="scss" scoped>
:deep(.el-form-item--label-top .el-form-item__label) {
  padding-right: 0;
}

.empty-hint,
.doc-hint {
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}

.empty-hint {
  margin-bottom: 4px;
}

.field-block {
  margin-bottom: 10px;
  padding-bottom: 10px;
  border-bottom: 1px dashed var(--border);
}
.field-block:last-of-type {
  border-bottom: none;
}
.field-row {
  display: flex;
  /* ★ 允许折行：窄侧栏（节点设置面板本来就窄）上不折行会把两个输入框压成 40px */
  flex-wrap: wrap;
  gap: 8px;
  /* ★ 对齐到"底"而不是"中"：每格上面多一行小标题，居中对齐会让输入框上下错位 */
  align-items: flex-end;
  margin-bottom: 6px;
}

/* 一格 = 一行小标题 + 一个控件；两格并排就各占一半 */
.field-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1 1 140px;
  /* ★ 必须写：flex 子项的默认 min-width 是 auto，长 placeholder 会把整格撑破 */
  min-width: 0;
}

.field-cap {
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}

.field-type {
  flex: 0 0 110px;
}
.field-req {
  flex: 0 0 auto;
}
.field-type-sel {
  width: 100%;
}

.field-placeholder {
  width: 100%;
}
</style>
