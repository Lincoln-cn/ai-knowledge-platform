<script setup lang="ts">
/**
 * 实体归并（第二档，§11.36.1 的 D 项）。
 *
 * ★ 这一档**不自动合并**：属性重叠只是「可能」相同（`{department: 财务}` 的两个实体可以是
 * 「财务部」和「财务共享中心」），而并入哪一边会直接改权限归属。候选清单给人看，人点了才动。
 *
 * ★ 确认的动作是**写一条别名**，不删任何行 —— 合并必须可拆。所以这个面板
 * 没有「删除」按钮，只有「确认合并」。
 */
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  confirmEntityMerge,
  dismissEntityMergePair,
  listEntityMergeCandidates,
  listEntityMerges,
  revokeEntityMerge,
  type EntityMergedAlias,
  type EntityMergeCandidate
} from '@/api/knowledge'

const props = defineProps<{ kbId: string }>()

const rows = ref<EntityMergeCandidate[]>([])
const merged = ref<EntityMergedAlias[]>([])
const loading = ref(false)
const mergedLoading = ref(false)
const busy = ref('')

const load = async () => {
  loading.value = true
  mergedLoading.value = true
  try {
    rows.value = await listEntityMergeCandidates(props.kbId)
  } catch (e) {
    ElMessage.error((e as Error).message || '加载候选失败')
    rows.value = []
  } finally {
    loading.value = false
  }
  try {
    merged.value = await listEntityMerges(props.kbId)
  } catch {
    // 撤销列表取不到不该拖垮候选清单：候选才是这个面板的主功能
    merged.value = []
  } finally {
    mergedLoading.value = false
  }
}

const confirmOne = async (row: EntityMergeCandidate) => {
  try {
    await ElMessageBox.confirm(
      `把「${row.mergeName}」记成「${row.keepName}」的别名。\n\n` +
        '★ 不会删除任何实体行 —— 合并可拆，别名表里多一行而已。\n' +
        `依据：${row.reason}`,
      '确认合并',
      { type: 'warning', confirmButtonText: '确认合并', cancelButtonText: '再想想' }
    )
  } catch {
    return
  }
  busy.value = row.mergeId
  try {
    const res = await confirmEntityMerge(props.kbId, row.keepId, row.mergeName)
    ElMessage.success(res.added > 0 ? '已记入别名表' : '这条别名之前已经记过，没有新增')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '确认失败')
  } finally {
    busy.value = ''
  }
}

/**
 * 反过来合并：把 keepName 记成 mergeName 的别名。
 *
 * ★ 为什么要有这个按钮：名字包含这类候选里，长名未必是「该保留」的那一边 ——
 * 「中华人民共和国公司法」与「公司法」谁留是人的判断，后端只给出一组默认配对。
 */
const swapOne = async (row: EntityMergeCandidate) => {
  try {
    await ElMessageBox.confirm(
      `反过来：把「${row.keepName}」记成「${row.mergeName}」的别名。\n\n` +
        '同样只写一条别名，不删除任何实体行。',
      '反过来合并',
      { type: 'warning', confirmButtonText: '确认', cancelButtonText: '再想想' }
    )
  } catch {
    return
  }
  busy.value = row.mergeId
  try {
    const res = await confirmEntityMerge(props.kbId, row.mergeId, row.keepName)
    ElMessage.success(res.added > 0 ? '已记入别名表' : '这条别名之前已经记过，没有新增')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '确认失败')
  } finally {
    busy.value = ''
  }
}

/**
 * 判这一对「完全无关」：以后不再出现在候选里。
 *
 * ★ 不弹确认框：这是清理噪声的高频动作，每条都弹一次会让「逐条看完」变得比忽略更累。
 * 代价是误点没有撤销入口（留缝：清 `kb_entity_merge_dismiss` 里那一行即可，见提交说明）。
 * 所以提示语要把后果说清，而不是只说「成功」。
 */
const dismissOne = async (row: EntityMergeCandidate) => {
  busy.value = row.mergeId
  try {
    await dismissEntityMergePair(props.kbId, row.keepId, row.mergeId)
    ElMessage.success(`已判为无关：「${row.keepName}」与「${row.mergeName}」不会再出现在这里`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '标记失败')
  } finally {
    busy.value = ''
  }
}

/**
 * 撤销一条人工合并：删掉那一行别名。
 *
 * ★ 这是「合错可撤销」的写侧。确认框要写清后果 —— 撤销会立刻改变检索时「这个名字解析成谁」，
 * 不是只从列表里抹掉一行。
 */
const revokeOne = async (row: EntityMergedAlias) => {
  try {
    await ElMessageBox.confirm(
      `撤销「${row.aliasName}」→「${row.entityName}」这条合并？\n\n` +
        '撤销只删这一行别名，两个实体行都保留。之后检索里这个名字不再解析成后者。',
      '撤销合并',
      { type: 'warning', confirmButtonText: '撤销', cancelButtonText: '再想想' }
    )
  } catch {
    return
  }
  busy.value = row.id
  try {
    await revokeEntityMerge(props.kbId, row.id)
    ElMessage.success(`已撤销：${row.aliasName} 不再并到 ${row.entityName}`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '撤销失败')
  } finally {
    busy.value = ''
  }
}

onMounted(load)
</script>

<template>
  <section class="merge-panel">
    <header class="head">
      <div>
        <h3>实体归并候选</h3>
        <p class="hint">
          候选来自两种依据：<strong>描述属性一致</strong>，或<strong>一个名字包含另一个</strong>
          （简称与全称、带限定词的写法）。两者都只说明<strong>可能</strong>是同一个实体。
          确认后只写一条别名，<strong>不删除任何实体行</strong> —— 合错了把别名去掉就行。
          看着不相干的点<strong>无关</strong>，这一对以后不再出现。
        </p>
      </div>
      <el-button size="small" :loading="loading" @click="load">刷新</el-button>
    </header>

    <el-skeleton v-if="loading && rows.length === 0" :rows="4" animated />

    <el-empty
      v-else-if="rows.length === 0"
      description="没有需要归并的候选：库里还没有两个实体的描述性属性完全一致"
    >
      <template #description>
        <p class="empty-hint">
          没有需要归并的候选。这一档挑两种对：<strong>描述属性完全一致</strong>的，
          以及<strong>名字互为包含</strong>的（短名还要自己在库里被提到过两段以上，否则
          「行政部」这种切碎的残片会把清单灌满）。
        </p>
        <p class="empty-hint">
          下一步：先上传文档让实体被抽出来，或在文档里写清归属（「财务资产部是……的归口管理部门」）。
        </p>
      </template>
    </el-empty>

    <el-table v-else :data="rows" size="small" row-key="mergeId">
      <template #empty>
        <div class="empty-hint">没有需要归并的候选。</div>
      </template>
      <el-table-column label="保留" min-width="160">
        <template #default="{ row }">{{ row.keepName }}</template>
      </el-table-column>
      <el-table-column label="并入" min-width="160">
        <template #default="{ row }">{{ row.mergeName }}</template>
      </el-table-column>
      <el-table-column label="依据" min-width="220">
        <template #default="{ row }">
          <span class="reason">{{ row.reason }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="268" align="right">
        <template #default="{ row }">
          <el-button
            size="small"
            type="primary"
            :loading="busy === row.mergeId"
            @click="confirmOne(row)"
          >
            确认合并
          </el-button>
          <el-button size="small" :loading="busy === row.mergeId" @click="swapOne(row)">
            反过来
          </el-button>
          <el-button
            size="small"
            text
            :loading="busy === row.mergeId"
            @click="dismissOne(row)"
          >
            无关
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- ★ 已确认的合并（可撤销）。放在候选清单外：候选为空时它仍然要在 ——
         「没有候选」不等于「没有合并过」，而撤销的入口只在这里。 -->
    <section class="merged">
      <div class="merged-hd">
        <h3>已确认的合并</h3>
        <span class="micro muted">只列人工确认的（导入时强键归并不在内：撤销它下次导入会写回来）</span>
      </div>
      <el-skeleton v-if="mergedLoading && merged.length === 0" :rows="2" animated />
      <el-empty
        v-else-if="merged.length === 0"
        :image-size="60"
        description="还没有人工确认过的合并"
      />
      <el-table v-else :data="merged" size="small" row-key="id">
        <el-table-column label="并入" min-width="160">
          <template #default="{ row }">{{ row.entityName }}</template>
        </el-table-column>
        <el-table-column label="别名" min-width="160">
          <template #default="{ row }">{{ row.aliasName }}</template>
        </el-table-column>
        <el-table-column label="时间" width="150">
          <template #default="{ row }">
            <span class="micro muted">{{ row.createdAt }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110" align="right">
          <template #default="{ row }">
            <el-button
              size="small"
              type="danger"
              text
              :loading="busy === row.id"
              @click="revokeOne(row)"
            >
              撤销
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>
  </section>
</template>

<style scoped>
.merge-panel {
  padding: 4px 2px;
}
.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}
.head h3 {
  margin: 0 0 4px;
  font-size: 15px;
  font-weight: 600;
  letter-spacing: 0;
}
.hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--el-text-color-secondary);
}
.reason {
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.empty-hint {
  margin: 0 0 4px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--el-text-color-secondary);
}
.merged {
  margin-top: 20px;
  padding-top: 12px;
  border-top: 1px solid var(--el-border-color-lighter);
}
.merged-hd {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin-bottom: 8px;
}
.merged-hd h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  letter-spacing: 0;
}
</style>
