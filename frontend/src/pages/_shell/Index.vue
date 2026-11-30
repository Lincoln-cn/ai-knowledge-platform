<template>
  <div class="shell">
    <header class="topbar" :class="{ scrolled }">
      <router-link to="/" class="brand">
        <BrandMark :size="22" />
        <span class="brand-name">{{ APP_TITLE }}</span>
      </router-link>

      <span class="brand-rule" aria-hidden="true" />

      <nav ref="navEl" class="nav" aria-label="功能导航">
        <router-link to="/" class="nav-item" :class="{ active: route.path === '/' }">
          工作台
        </router-link>

        <div v-for="(group, index) in shownGroups" :key="group.title" class="nav-group">
          <button
            class="nav-item nav-trigger"
            type="button"
            aria-haspopup="true"
            :aria-expanded="openGroup === group.title"
            :aria-controls="menuId(index)"
            :class="{ active: activeGroup === group.title, open: openGroup === group.title }"
            @click="toggleGroup(group.title)"
            @keydown="onTriggerKeydown($event, group.title)"
          >
            <span>{{ group.title }}</span>
            <el-icon class="caret" aria-hidden="true"><ArrowDown /></el-icon>
          </button>

          <div
            v-if="openGroup === group.title"
            :id="menuId(index)"
            class="menu"
            role="menu"
            :aria-label="group.title"
          >
            <router-link
              v-for="(item, itemIndex) in group.items"
              :key="item.path"
              :to="item.path"
              class="menu-item"
              role="menuitem"
              :class="{ active: activePath === item.path }"
              @click="closeGroup()"
              @keydown="onMenuKeydown($event, itemIndex)"
            >
              <el-icon aria-hidden="true"><component :is="item.icon" /></el-icon>
              <span class="menu-label">{{ item.label }}</span>
              <span v-if="activePath === item.path" class="menu-flag">当前</span>
            </router-link>
          </div>
        </div>

        <!-- 顶栏放不下的组收在这里（从尾部折叠，见 relayoutNav）。
             触发器与普通组同形，菜单里按原组名分段列出 —— 折叠不该让人「找不到」，只该少一次悬停。 -->
        <div v-if="overflowGroups.length" class="nav-group">
          <button
            class="nav-item nav-trigger"
            type="button"
            :aria-expanded="openGroup === MORE_TITLE"
            :aria-controls="menuId(shownGroups.length)"
            :class="{ open: openGroup === MORE_TITLE }"
            @click="toggleGroup(MORE_TITLE)"
            @keydown="onTriggerKeydown($event, MORE_TITLE)"
          >
            <span>{{ MORE_TITLE }}</span>
            <el-icon class="caret" aria-hidden="true"><ArrowDown /></el-icon>
          </button>

          <div
            v-if="openGroup === MORE_TITLE"
            :id="menuId(shownGroups.length)"
            class="menu"
            role="menu"
            :aria-label="MORE_TITLE"
          >
            <template v-for="(group, groupIndex) in overflowGroups" :key="group.title">
              <div class="menu-cap">{{ group.title }}</div>
              <router-link
                v-for="(item, itemIndex) in group.items"
                :key="item.path"
                :to="item.path"
                class="menu-item"
                role="menuitem"
                :class="{ active: activePath === item.path }"
                @click="closeGroup()"
                @keydown="onMenuKeydown($event, moreOffsets[groupIndex] + itemIndex)"
              >
                <el-icon aria-hidden="true"><component :is="item.icon" /></el-icon>
                <span class="menu-label">{{ item.label }}</span>
                <span v-if="activePath === item.path" class="menu-flag">当前</span>
              </router-link>
            </template>
          </div>
        </div>
      </nav>

      <div class="grow" />

      <!-- 模拟数据角标（#340）：dev 默认 VITE_USE_MOCK=true 时界面跑在夹具上。
           登录页底部那句「当前走 mock」只在登录页，进来就看不见了 —— 这里常驻一个。 -->
      <span
        v-if="USE_MOCK"
        class="mode-badge"
        role="note"
        data-mock-badge
        :title="DATA_MODE_HINT"
        :aria-label="`${DATA_MODE_BADGE}：${DATA_MODE_HINT}`"
      >
        <span class="mode-dot" aria-hidden="true" />
        {{ DATA_MODE_BADGE }}
      </span>

      <button
        ref="hintEl"
        class="hint"
        type="button"
        :aria-keyshortcuts="shortcutKeys"
        :aria-label="`打开命令面板（${shortcutLabel}）`"
        @click="openPalette"
      >
        <kbd class="hint-key">{{ modKey }}</kbd>
        <span class="hint-k">K</span>
      </button>

      <el-button type="primary" @click="router.push('/conversation')">开始对话</el-button>

      <el-dropdown @command="onCommand">
        <button class="user">
          <span class="avatar">{{ session.displayName.slice(0, 1) || '—' }}</span>
          <span class="u-name">{{ session.displayName || '未登录' }}</span>
          <!-- 角色与姓名相同时不重复显示 —— mock 里 displayName 与 roleName 都是
               「管理员」，并排出现读起来像 bug。信息重复不是信息。 -->
          <span v-if="session.roleName && session.roleName !== session.displayName" class="u-role">
            {{ session.roleName }}
          </span>
          <el-icon><ArrowDown /></el-icon>
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="my-account">我的账号</el-dropdown-item>
            <el-dropdown-item command="change-password">修改密码</el-dropdown-item>
            <el-dropdown-item command="about">关于</el-dropdown-item>
            <el-dropdown-item command="logout">退出登录</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </header>

    <main class="main scroll-y" @scroll.passive="onScroll">
      <router-view />
    </main>

    <CommandPalette v-model="paletteOpen" />
    <AccountDialog ref="accountRef" />
    <AboutDialog ref="aboutRef" />
    <AgreementDialog ref="agreementRef" />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import BrandMark from '@/components/BrandMark.vue'
import CommandPalette from '@/components/CommandPalette.vue'
import AccountDialog from './AccountDialog.vue'
import AboutDialog from './AboutDialog.vue'
import AgreementDialog from './AgreementDialog.vue'
import { complianceApi } from '@/api'
import { AGREEMENT_VERSION } from '@/constants/agreement'

/** 协议状态拉不到时的已提示过标记（每个会话只提示一次）。 */
const CONSENT_WARNED_KEY = 'agreement-consent-warned'
import { APP_TITLE, DATA_MODE_BADGE, DATA_MODE_HINT, USE_MOCK } from '@/config/env'
import { canReach } from '@/lib/reach'
import { navGroups } from '@/router/routes'
import { useSessionStore } from '@/stores/session'

const route = useRoute()
const router = useRouter()
const session = useSessionStore()

const paletteOpen = ref(false)
const openGroup = ref('')
const scrolled = ref(false)
const navEl = ref<HTMLElement | null>(null)
const hintEl = ref<HTMLButtonElement | null>(null)
const accountRef = ref<InstanceType<typeof AccountDialog>>()
const aboutRef = ref<InstanceType<typeof AboutDialog>>()
const agreementRef = ref<InstanceType<typeof AgreementDialog>>()

/* ⌘K 提示按平台写字 —— Windows 上画一个 ⌘ 是骗人。 */
const isMac = /mac/i.test(navigator.userAgent)
const modKey = isMac ? '⌘' : 'ctrl'
const shortcutLabel = isMac ? '⌘K' : 'Ctrl+K'
const shortcutKeys = isMac ? 'Meta+K' : 'Control+K'

/* 取最长匹配的那个导航项为高亮项。
   否则 /assistants/prompts 会让 /assistants 与它同时高亮。 */
const activePath = computed(() => {
  const all = navGroups.flatMap((g) => g.items.map((i) => i.path))
  return (
    all
      .filter((p) => route.path === p || route.path.startsWith(p + '/'))
      .sort((a, b) => b.length - a.length)[0] ?? ''
  )
})

const activeGroup = computed(
  () => visibleGroups.value.find((g) => g.items.some((i) => i.path === activePath.value))?.title ?? ''
)

/* 菜单只列「进得去」的项。
   判据走 `canReach()` —— 外壳、命令面板、403 页、工作台入口共用同一个函数，
   不再各写一份（漂移的表现是「某入口在 A 处隐藏、在 B 处仍可见」）。
   它同时管两维：权限点（meta.permission）与数据范围（meta.scopeForms，07 §五）——
   所以消费者看不到「知识库」这一项，而不是进去之后少几个按钮。
   分组空了就连标题一起去掉。 */
const visibleGroups = computed(() =>
  navGroups
    .map((group) => ({ ...group, items: group.items.filter((i) => canReach(router, i.path)) }))
    .filter((group) => group.items.length > 0)
)

/* 顶栏宽度不够时，把尾部若干组折进「更多」。
   判据用**实测宽度**而不是断点：组标题长度会随命名变（「组织与权限」5 字、「对话」2 字），
   断点写死会在下一次改名前失效，失效的表现是顶栏把右侧按钮压住（1024 实测如此，静默劣化）。
   折叠从尾部开始：前部是对话/知识这类高频入口，尾部是运维/审计类低频入口。
   不给 `.nav` 加 overflow:hidden —— 下拉菜单绝对定位在组内，裁可视区会把菜单一起裁掉。 */
const MORE_TITLE = '更多'
type NavGroup = (typeof navGroups)[number]
const shownGroups = ref<NavGroup[]>([])
const overflowGroups = ref<NavGroup[]>([])
const moreOffsets = computed(() => {
  let start = 0
  return overflowGroups.value.map((group) => {
    const offset = start
    start += group.items.length
    return offset
  })
})

async function relayoutNav() {
  const visible = visibleGroups.value
  // 先全量渲染量一次：放得下就完全不动（少一次闪动）
  shownGroups.value = visible
  overflowGroups.value = []
  await nextTick()
  const el = navEl.value
  if (!el) return
  if (el.scrollWidth <= el.clientWidth) return

  // 从尾部逐组收进「更多」；至少留一组在顶栏，否则顶栏就只剩一个「更多」
  let cut = visible.length - 1
  while (cut > 0) {
    shownGroups.value = visible.slice(0, cut)
    overflowGroups.value = visible.slice(cut)
    await nextTick()
    if (el.scrollWidth <= el.clientWidth) return
    cut -= 1
  }
}

let navResizeTimer: number | undefined
function scheduleRelayout() {
  window.clearTimeout(navResizeTimer)
  navResizeTimer = window.setTimeout(() => void relayoutNav(), 80)
}

onMounted(() => {
  void relayoutNav()
  window.addEventListener('resize', scheduleRelayout)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', scheduleRelayout)
  window.clearTimeout(navResizeTimer)
})
watch(visibleGroups, () => void relayoutNav())

function menuId(index: number) {
  return `topbar-menu-${index}`
}
function toggleGroup(title: string) {
  openGroup.value = openGroup.value === title ? '' : title
}

function closeGroup() {
  openGroup.value = ''
}

/* 菜单里的锚点不需要各自的 ref：从触发按钮所在的 .nav-group 里查就够了，
   少一层模板 ref 就少一处"v-for 里 ref 变成数组"这类惊喜。 */
function focusMenuItem(trigger: HTMLElement, index: number) {
  const items = Array.from(trigger.parentElement?.querySelectorAll<HTMLElement>('a.menu-item') ?? [])
  if (!items.length) return
  items[(index + items.length) % items.length].focus()
}

async function onTriggerKeydown(event: KeyboardEvent, title: string) {
  // Esc 必须在这里也接住：鼠标点开菜单后焦点留在触发按钮上，
  // 只给菜单项写 Esc 的话，用户按 Esc 会以为"关不掉"（实测确实关不掉）。
  if (event.key === 'Escape') {
    closeGroup()
    return
  }

  if (event.key !== 'ArrowDown') return
  event.preventDefault()
  // currentTarget 在 await 之后就为 null 了，先抓住元素
  const trigger = event.currentTarget as HTMLElement
  if (openGroup.value !== title) {
    openGroup.value = title
    await nextTick()
  }
  focusMenuItem(trigger, 0)
}

function onMenuKeydown(event: KeyboardEvent, index: number) {
  const link = event.currentTarget as HTMLElement
  const trigger = link.closest('.nav-group')?.querySelector<HTMLElement>('.nav-trigger')

  if (event.key === 'ArrowDown') {
    event.preventDefault()
    focusMenuItem(link, index + 1)
  } else if (event.key === 'ArrowUp') {
    event.preventDefault()
    if (index === 0) {
      closeGroup()
      trigger?.focus()
    } else {
      focusMenuItem(link, index - 1)
    }
  } else if (event.key === 'Escape') {
    event.preventDefault()
    closeGroup()
    trigger?.focus()
  } else if (event.key === 'Tab') {
    // 菜单不吸住焦点：Tab 走人，菜单关掉
    closeGroup()
  }
}

function onDocumentPointerdown(event: PointerEvent) {
  if (!openGroup.value) return
  if (navEl.value?.contains(event.target as Node)) return
  closeGroup()
}

function onScroll(event: Event) {
  scrolled.value = (event.target as HTMLElement).scrollTop > 4
}

function openPalette() {
  hintEl.value?.focus()
  paletteOpen.value = true
}

onMounted(() => {
  document.addEventListener('pointerdown', onDocumentPointerdown)
  // 刷新页面后把登录态找回来。失败说明令牌已过期 —— 给提示并回登录页，
  // 不能 `.catch(() => {})` 吞掉（那会留下「未登录」的坏壳：菜单塌掉、无提示、不跳转）
  session.loadProfile().then(() => {
    // ★ #83 第九条/第十条：首次使用弹服务协议与适用人群；同意过当前版本的不再弹。
    //   同意记录落 platform_agreement_consent（V84）—— 检查失败静默放行，
    //   不能让协议检查把外壳打挂。
    complianceApi
      .getAgreementConsent()
      .then((consent) => {
        if (consent?.version !== AGREEMENT_VERSION) agreementRef.value?.open()
      })
      .catch((error: unknown) => {
        // ★ 这里不能 `.catch(() => {})`：协议状态拉不到时，“没弹窗”与“已经同意过”长得一模一样，
        //   用户永远不知道自己的同意记录到底有没有落地。所以必须说出来 —— 但不能把外壳打挂
        //   （那会让菜单塌掉、导航失效，比漏一个弹窗严重）。
        //   每个会话只提示一次：它每次登录都会重试，不该变成骚扰。
        if (sessionStorage.getItem(CONSENT_WARNED_KEY) === '1') return
        sessionStorage.setItem(CONSENT_WARNED_KEY, '1')
        const message = error instanceof Error && error.message ? error.message : '未知原因'
        ElMessage.warning(
          `无法加载服务协议状态（${message}）—— 不影响使用，但这次可能不会再提示你阅读协议`
        )
      })
  }).catch((error: unknown) => {
    const message =
      error instanceof Error && error.message ? error.message : '登录已过期，请重新登录'
    ElMessage.warning(message)
    session.reset()
    router.push('/login')
  })
})

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onDocumentPointerdown)
})

watch(
  () => route.path,
  () => closeGroup()
)

const onCommand = async (command: string) => {
  if (command === 'my-account') {
    accountRef.value?.open()
    return
  }
  if (command === 'about') {
    aboutRef.value?.open()
    return
  }
  if (command === 'change-password') {
    router.push('/change-password')
    return
  }
  if (command !== 'logout') return
  await session.logout()
  ElMessage.success('已退出登录')
  router.push('/login')
}
</script>

<style scoped>
.shell {
  height: 100%;
  display: flex;
  flex-direction: column;
}

/* 带框顶栏（Cobalt 签名 5）：通栏 + 单条底部发丝线。
   全工程唯一允许 backdrop-filter 的位置。
   ★ 左右内边距与 `.page` 相同（--space-lg）：顶栏的通栏底边会让两侧留白显得更宽，
     若这里用 --space-md，菜单文字会比页面标题往里缩 8px，读起来像两块不相干的东西。 */
.topbar {
  height: 48px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: var(--space-sm);
  padding: 0 var(--space-lg);
  background: color-mix(in oklch, var(--color-surface) 72%, transparent);
  backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--color-rule-2);
  z-index: var(--z-sticky);
  transition:
    background-color var(--dur-short) var(--ease-out),
    border-color var(--dur-short) var(--ease-out);
}

/* 页面滚动后顶栏与内容的分界收紧一档：从次线变成主线 */
.topbar.scrolled {
  background: color-mix(in oklch, var(--color-surface) 92%, transparent);
  border-bottom-color: var(--color-rule);
}

/* 字标：几何标记 + 一条发丝竖线 + 平台名。色由调用方定（这里是浅色纸 ⇒ 深色框）。 */
.brand {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  color: var(--color-ink);
}

.brand-name {
  font-family: var(--font-display);
  font-size: var(--text-md);
  font-weight: 600;
  line-height: var(--leading-tight);
  letter-spacing: var(--tracking-body);
}

.brand-rule {
  width: 1px;
  height: var(--space-md);
  background: var(--color-rule-strong);
}

.nav {
  display: flex;
  align-items: center;
  gap: var(--space-2xs);
  min-width: 0;
}

.nav-group {
  position: relative;
}

/* 去处：13 个模块**按分组收纳**，不平铺成 13 个链接 */
.nav-item {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
  height: 28px;
  padding: 0 var(--space-xs);
  border: none;
  border-radius: var(--radius);
  background: transparent;
  font-family: inherit;
  font-size: var(--text-sm);
  line-height: var(--leading-tight);
  color: var(--color-ink-2);
  cursor: pointer;
  white-space: nowrap;
  transition:
    background-color var(--dur-micro) var(--ease-out),
    color var(--dur-micro) var(--ease-out);
}

.nav-item:hover {
  background: var(--color-hover);
  color: var(--color-ink);
}

.nav-item:active {
  background: var(--color-sunken);
}

.nav-item.active,
.nav-item.open,
.nav-item[aria-expanded='true'] {
  background: var(--color-hover);
  color: var(--color-ink);
  font-weight: 500;
}

.caret {
  font-size: var(--text-2xs);
  color: var(--color-muted);
  transition: transform var(--dur-micro) var(--ease-out);
}

.nav-item.open .caret {
  transform: rotate(180deg);
}

.menu {
  position: absolute;
  top: calc(100% + var(--space-2xs));
  left: 0;
  min-width: 200px;
  display: flex;
  flex-direction: column;
  padding: var(--space-2xs);
  background: var(--color-surface-2);
  border: 1px solid var(--color-rule);
  border-radius: var(--radius);
  box-shadow: var(--shadow-float);
  z-index: var(--z-dropdown);
  animation: menu-in var(--dur-short) var(--ease-out) both;
}

@keyframes menu-in {
  from {
    opacity: 0;
    transform: translateY(-4px);
  }

  to {
    opacity: 1;
    transform: none;
  }
}

.menu-item {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  padding: var(--space-xs) var(--space-sm);
  border-radius: var(--radius-sm);
  font-size: var(--text-sm);
  color: var(--color-ink-2);
  transition:
    background-color var(--dur-micro) var(--ease-out),
    color var(--dur-micro) var(--ease-out);
}

.menu-item:hover {
  background: var(--color-hover);
  color: var(--color-ink);
}

.menu-item:active {
  background: var(--color-sunken);
}

.menu-item.active {
  color: var(--color-ink);
  font-weight: 500;
}

/* 「更多」菜单里的组名：分组标题不参与点击，只做定位。 */
.menu-cap {
  padding: var(--space-2xs) var(--space-sm) 0;
  font-size: var(--text-2xs);
  color: var(--color-muted);
}

.menu-label {
  flex: 1;
  min-width: 0;
}

.menu-flag {
  flex-shrink: 0;
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  letter-spacing: var(--tracking-label);
  text-transform: uppercase;
  color: var(--color-muted);
}

/* ── 模拟数据角标（#340）──
   虚线框 + 圆点，是为了「可见但不喧哗」：它不该盖过真错误，但绝不能看不见。
   颜色用 --color-warn（tokens.css 里没有 --color-warning，写错会静默失效）。 */
.mode-badge {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
  height: 24px;
  padding: 0 var(--space-xs);
  border: 1px dashed var(--color-warn);
  border-radius: var(--radius-pill);
  background: var(--color-warn-soft);
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  letter-spacing: var(--tracking-label);
  color: var(--color-warn);
  cursor: help;
  white-space: nowrap;
}

.mode-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}

/* ── 带框的 ⌘K 提示：mono 大写 + 1px 框，点它等同按键 ── */
.hint {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2xs);
  height: 28px;
  padding: 0 var(--space-xs);
  background: var(--color-surface);
  border: 1px solid var(--color-rule-strong);
  border-radius: var(--radius);
  font-family: var(--font-mono);
  font-size: var(--text-2xs);
  font-weight: 500;
  letter-spacing: var(--tracking-label);
  text-transform: uppercase;
  color: var(--color-muted);
  cursor: pointer;
  transition:
    background-color var(--dur-micro) var(--ease-out),
    border-color var(--dur-micro) var(--ease-out),
    color var(--dur-micro) var(--ease-out);
}

.hint:hover {
  background: var(--color-hover);
  border-color: var(--color-muted);
  color: var(--color-ink);
}

.hint:active {
  background: var(--color-sunken);
}

.hint:disabled {
  background: transparent;
  border-color: var(--color-rule);
  color: var(--color-faint);
  cursor: not-allowed;
}

.hint-key,
.hint-k {
  font-family: inherit;
}

.hint-k {
  color: var(--color-ink-2);
}

.hint:disabled .hint-k {
  color: var(--color-faint);
}

/* ── 用户 ── */
.user {
  display: flex;
  align-items: center;
  gap: var(--space-xs);
  background: transparent;
  border: none;
  cursor: pointer;
  font-family: inherit;
  font-size: var(--text-2xs);
  color: var(--color-ink-2);
  padding: var(--space-2xs) var(--space-xs);
  border-radius: var(--radius-sm);
  transition: background-color var(--dur-micro) var(--ease-out);
}

.user:hover {
  background: var(--color-sunken);
  color: var(--color-ink);
}

.user:active {
  background: var(--color-hover);
}

.avatar {
  width: 22px;
  height: 22px;
  border-radius: var(--radius-pill);
  background: var(--color-sunken);
  color: var(--color-ink);
  display: grid;
  place-items: center;
  font-size: var(--text-2xs);
  font-weight: 500;
}

.u-role {
  color: var(--color-muted);
}

.main {
  flex: 1;
  min-width: 0;
  background: var(--color-paper);
}

/* 降低动效：不许有位移，只留透明度交叉淡入 */
@media (prefers-reduced-motion: reduce) {
  .menu {
    animation-name: menu-fade;
  }

  .caret,
  .nav-item.open .caret {
    transform: none;
  }
}

@keyframes menu-fade {
  from {
    opacity: 0;
  }

  to {
    opacity: 1;
  }
}
</style>
