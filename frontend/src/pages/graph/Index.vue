<template>
  <div class="page">
    <PageHeader
      title="图谱"
      desc="实体与关系：抽取结果、合并确认、质量巡检；检索扩召回与 Agent 多跳都从这张图取邻居"
    >
      <template #actions>
        <el-select
          v-model="kbId"
          class="kb-select"
          filterable
          placeholder="选择知识库"
          :loading="loading"
        >
          <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
        </el-select>
      </template>
    </PageHeader>

    <div v-if="error" class="panel empty error-state">
      <div class="empty-title">知识库列表加载失败</div>
      <p class="micro muted">{{ error }}</p>
    </div>
    <div v-else-if="!loading && !kbs.length" class="panel empty">
      <div class="empty-title">还没有可看的知识库</div>
      <p class="micro muted">先到「知识库」建一个并上传文档，图谱会在抽取完成后出现。</p>
    </div>
    <div v-else-if="!kbId" class="panel empty">
      <div class="empty-title">选一个知识库</div>
      <p class="micro muted">实体、关系与合并记录都按知识库分开；右上角换库。</p>
    </div>
    <!-- 复用知识库详情里的面板：同一份读数、同一套合并/复核动作，不在两处维护两套 -->
    <EntityGraphPanel v-else :kb-id="kbId" :can-manage="canManage" />
  </div>
</template>

<script setup lang="ts">
/**
 * 图谱独立页：先选库，再复用 `EntityGraphPanel`。
 *
 * <p>为什么不再造一个"图谱组件"：面板里已经有抽取读数、实体/关系列表、合并确认与质量巡检，
 * 独立页缺的只是"选库"这一层壳。复制一份会让两边的合并逻辑慢慢分叉。
 */
import { computed, onMounted, ref } from 'vue'
import PageHeader from '@/components/PageHeader.vue'
import EntityGraphPanel from '@/pages/knowledge/components/EntityGraphPanel.vue'
import { listKnowledgeBases } from '@/api/knowledge'
import type { KnowledgeBase } from '@/api/knowledge'
import { PERM } from '@/constants/permissions'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const kbs = ref<KnowledgeBase[]>([])
const kbId = ref('')
const loading = ref(false)
const error = ref('')

const canManage = computed(() => session.can(PERM.knowledgeManage))

onMounted(async () => {
  loading.value = true
  try {
    const page = await listKnowledgeBases({ size: 200 })
    kbs.value = page.list
    // 只有一个库时直接选中：从菜单进来的人不必再点一次
    if (kbs.value.length === 1) kbId.value = kbs.value[0].id
  } catch (e) {
    error.value = e instanceof Error ? e.message : '未知错误'
  } finally {
    loading.value = false
  }
})
</script>

<style scoped>
.kb-select {
  width: 240px;
}
</style>
