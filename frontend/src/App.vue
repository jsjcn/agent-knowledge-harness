<script setup>
import { computed, onMounted, onUnmounted, provide, reactive, ref } from 'vue'
import { Activity, BookOpen, Boxes, ClipboardList, FlaskConical, FolderOpen, LockKeyhole, LogOut, MessageSquareText, PanelLeftClose, PanelLeftOpen, Workflow } from '@lucide/vue'
import { basic, createApi } from './lib/api'
import demo from './demo/growth.json'
import Chat from './pages/Chat.vue'
import Projects from './pages/Projects.vue'
import Documents from './pages/Documents.vue'
import WorkQueue from './pages/WorkQueue.vue'
import Evaluation from './pages/Evaluation.vue'

const navigation = [
  { id: 'chat', title: '问答工作台', icon: MessageSquareText, view: Chat },
  { id: 'projects', title: '项目管理', icon: FolderOpen, view: Projects },
  { id: 'documents', title: '知识库', icon: BookOpen, view: Documents },
  { id: 'queue', title: '待办与反馈', icon: ClipboardList, view: WorkQueue, manager: true },
  { id: 'evaluation', title: '回归评测', icon: FlaskConical, view: Evaluation, manager: true },
]

let authorization = ''
const api = createApi(() => authorization)
const session = reactive({ username: '', projects: [], demo: false, documentTarget: null, taskTarget: null, evaluationTarget: null })
const username = ref('')
const password = ref('')
const loginError = ref('')
const signingIn = ref(false)
const sidebarOpen = ref(false)
const route = ref(location.hash.slice(1) || 'chat')
const manager = computed(() => session.projects.some(project => project.canPublish))
const visibleNav = computed(() => navigation.filter(item => !item.manager || manager.value))
const page = computed(() => visibleNav.value.find(item => item.id === route.value) || visibleNav.value[0])

function syncRoute() { route.value = location.hash.slice(1) || 'chat' }
function go(id) {
  sidebarOpen.value = false
  if (location.hash === `#${id}`) return
  location.hash = id
  route.value = id
}
function projectName(key) {
  if (!key || key === 'GLOBAL') return '团队共享'
  const name = session.projects.find(project => project.projectKey === key)?.displayName
  return session.demo && demo.names[key] && (name === `项目 ${key}` || name === `项目${key}`)
    ? `${key} · ${demo.names[key]}` : name || key
}
async function refreshProjects() { session.projects = await api.json('/projects') }
function openDocument(target) { session.documentTarget = target; go('documents') }
function openTask(taskId) { session.taskTarget = taskId; go('chat') }
function openEvaluation(projectKey, revision) { session.evaluationTarget = { projectKey, revision }; go('evaluation') }

provide('workspace', { api, session, projectName, refreshProjects, openDocument, openTask, openEvaluation })

async function signIn() {
  loginError.value = ''
  signingIn.value = true
  const account = username.value.trim()
  authorization = basic(account, password.value)
  try {
    const [projects, options] = await Promise.all([api.json('/projects'), api.json('/console/options')])
    session.projects = projects
    session.demo = options.demo
    session.username = account
    password.value = ''
  } catch (error) {
    authorization = ''
    loginError.value = error.message
  } finally { signingIn.value = false }
}

function signOut() {
  authorization = ''
  Object.assign(session, { username: '', projects: [], demo: false, documentTarget: null, taskTarget: null, evaluationTarget: null })
  go('chat')
}

onMounted(() => window.addEventListener('hashchange', syncRoute))
onUnmounted(() => window.removeEventListener('hashchange', syncRoute))
</script>

<template>
  <main v-if="!session.username" class="login-layout">
    <section class="login-art">
      <div class="brand"><span class="brand-icon"><Boxes :size="23" /></span><span>知识协作台</span></div>
      <div class="login-message">
        <div class="login-graphic" aria-hidden="true">
          <i class="orbit orbit-one"></i><i class="orbit orbit-two"></i><i class="orbit orbit-three"></i>
          <span class="graphic-center"><Workflow :size="62" :stroke-width="1.2" /></span>
          <span class="graphic-node n1"><FolderOpen :size="25" /></span>
          <span class="graphic-node n2"><MessageSquareText :size="25" /></span>
          <span class="graphic-node n3"><BookOpen :size="25" /></span>
        </div>
        <h1>让项目知识<br />有据可查</h1>
        <p>在一个工作台里提问、核对出处，处理知识变更。</p>
      </div>
      <span class="login-caption">团队知识工作台</span>
    </section>
    <section class="login-form-wrap">
      <form class="login-form" @submit.prevent="signIn">
        <span class="form-mark"><LockKeyhole :size="24" /></span>
        <h2>登录工作台</h2>
        <p class="muted">使用已开通的团队账号访问项目知识。</p>
        <label>用户名<input v-model="username" name="username" autocomplete="username" required maxlength="120" placeholder="输入用户名" /></label>
        <label>密码<input v-model="password" name="password" type="password" autocomplete="current-password" required maxlength="200" placeholder="输入密码" /></label>
        <p v-if="loginError" class="notice danger" role="alert">{{ loginError }}</p>
        <button class="button primary login-submit" :disabled="signingIn">{{ signingIn ? '正在登录' : '登录' }}</button>
      </form>
    </section>
  </main>

  <div v-else class="workspace-shell">
    <button v-if="sidebarOpen" class="mobile-overlay" aria-label="关闭导航" @click="sidebarOpen = false"></button>
    <aside class="sidebar" :class="{ 'sidebar-open': sidebarOpen }">
      <a class="brand" href="#chat" @click.prevent="go('chat')"><span class="brand-icon"><Boxes :size="22" /></span><span>知识协作台</span></a>
      <button class="icon-button mobile-close" aria-label="关闭导航" @click="sidebarOpen = false"><PanelLeftClose :size="22" /></button>
      <nav aria-label="工作台导航">
        <p class="nav-heading">工作空间</p>
        <a v-for="item in visibleNav" :key="item.id" :href="`#${item.id}`" :aria-current="page.id === item.id ? 'page' : undefined"
           :class="{ 'nav-active': page.id === item.id }" @click.prevent="go(item.id)">
          <component :is="item.icon" :size="19" :stroke-width="1.8" />{{ item.title }}
        </a>
      </nav>
      <div class="sidebar-bottom"><div class="sidebar-status"><Activity :size="16" />后端已连接</div></div>
    </aside>
    <div class="workspace-main">
      <header class="workspace-bar">
        <div class="breadcrumbs"><button class="icon-button mobile-menu" aria-label="打开导航" @click="sidebarOpen = true"><PanelLeftOpen :size="22" /></button><span class="crumb-parent">工作空间</span><span class="crumb-divider">/</span><strong>{{ page.title }}</strong></div>
        <div class="account"><span class="avatar">{{ session.username.slice(0, 1).toUpperCase() }}</span><span class="account-name">{{ session.username }}</span><button class="icon-button" aria-label="退出登录" title="退出登录" @click="signOut"><LogOut :size="18" /></button></div>
      </header>
      <main class="workspace-content" :key="session.username">
        <KeepAlive><component :is="page.view" :key="page.id" /></KeepAlive>
      </main>
    </div>
  </div>
</template>
