<script setup>
import { computed, inject, onActivated, reactive, ref } from 'vue'
import { FolderKanban, Globe2, Plus, ShieldCheck, Users } from '@lucide/vue'
import StatusBadge from '../components/StatusBadge.vue'

const { api, session, projectName, refreshProjects } = inject('workspace')
const active = ref('')
const members = ref([])
const error = ref('')
const saved = ref('')
const busy = ref(false)
const creating = ref(false)
const newProject = reactive({ key: '', name: '' })
const displayName = ref('')
const member = reactive({ subject: '', role: 'VIEWER', enabled: true })
const roles = { VIEWER: '读者', EDITOR: '编辑者', OWNER: '负责人' }
const project = computed(() => session.projects.find(item => (item.projectKey || 'GLOBAL') === active.value))
const canCreate = computed(() => session.projects.some(item => !item.projectKey && item.canPublish))

async function select(key) {
  active.value = key; error.value = ''; saved.value = ''; members.value = []
  displayName.value = project.value?.displayName || ''
  Object.assign(member, { subject: '', role: 'VIEWER', enabled: true })
  if (!project.value?.projectKey || !project.value.canPublish) return
  try {
    const data = await api.json(`/projects/${encodeURIComponent(key)}/members`)
    if (active.value === key) members.value = data
  } catch (failure) { if (active.value === key) error.value = failure.message }
}
onActivated(() => { if (!active.value && session.projects.length) select(session.projects.find(p => p.projectKey)?.projectKey || 'GLOBAL') })

async function save(action, success) {
  busy.value = true; error.value = ''; saved.value = ''
  try { await action(); saved.value = success }
  catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}
function create() {
  return save(async () => {
    const result = await api.json('/projects', { method: 'POST', body: { projectKey: newProject.key.trim(), displayName: newProject.name.trim() } })
    await refreshProjects()
    await select(result.projectKey)
    creating.value = false; newProject.key = ''; newProject.name = ''
  }, '项目已创建')
}
function rename() {
  const key = active.value
  return save(async () => {
    await api.json(`/projects/${encodeURIComponent(key)}`, { method: 'PATCH', body: { displayName: displayName.value.trim() } })
    await refreshProjects()
  }, '项目名称已更新')
}
function saveMember() {
  const key = active.value
  return save(async () => {
    await api.json(`/projects/${encodeURIComponent(key)}/members/${encodeURIComponent(member.subject.trim())}`, {
      method: 'PUT', body: { role: member.role, enabled: member.enabled },
    })
    await select(key)
  }, '成员权限已保存')
}
</script>

<template>
  <section>
    <header class="page-heading"><div><h1>项目管理</h1><p>维护项目空间与成员的知识访问权限。</p></div><button v-if="canCreate" class="button primary" type="button" :aria-expanded="creating" @click="creating = !creating"><Plus :size="18" />新建项目</button></header>
    <form v-if="creating" class="surface inline-form page-form" @submit.prevent="create">
      <div class="section-head"><h2>新建项目</h2></div>
      <div class="form-grid"><label>项目键<input v-model="newProject.key" required maxlength="64" pattern="[A-Za-z0-9][A-Za-z0-9_\-]{0,63}" placeholder="例如 Growth-2" /></label><label>项目名称<input v-model="newProject.name" required maxlength="120" /></label></div>
      <div class="form-actions"><button type="button" class="button secondary" @click="creating = false">取消</button><button class="button primary" :disabled="busy">创建项目</button></div>
    </form>
    <p v-if="error" class="notice danger" role="alert">{{ error }}</p><p v-if="saved" class="notice success" role="status">{{ saved }}</p>
    <div class="admin-grid">
      <section class="surface list-card">
        <div class="section-head"><h2>可访问空间</h2><span class="metadata">{{ session.projects.length }} 个</span></div>
        <button v-for="item in session.projects" :key="item.spaceId" type="button" class="record-button" :class="{ selected: active === (item.projectKey || 'GLOBAL') }" @click="select(item.projectKey || 'GLOBAL')">
          <span class="soft-icon"><component :is="item.projectKey ? FolderKanban : Globe2" :size="19" /></span>
          <span><strong>{{ projectName(item.projectKey) }}</strong><small>{{ item.projectKey ? '项目专属' : '团队共享' }}</small></span>
          <StatusBadge :status="item.canPublish ? 'ACTIVE' : 'DRAFT'" :text="item.canPublish ? '可管理' : item.canEdit ? '可编辑' : '可阅读'" />
        </button>
      </section>
      <section v-if="project" class="surface detail-card">
        <div class="section-head"><div><h2>{{ projectName(project.projectKey) }}</h2><p class="muted">{{ project.projectKey || 'GLOBAL' }} · {{ project.canPublish ? '管理权限' : '访问权限' }}</p></div><ShieldCheck :size="21" class="muted" /></div>
        <form v-if="project.projectKey && project.canPublish" class="inline-form" @submit.prevent="rename"><label>项目名称<input v-model="displayName" maxlength="120" required /></label><button class="button secondary" :disabled="busy || displayName.trim() === project.displayName">保存名称</button></form>
        <template v-if="project.projectKey && project.canPublish">
          <div class="section-head spaced"><div class="section-label"><Users :size="19" /><h3>项目成员</h3></div></div>
          <div class="table-scroll"><table><thead><tr><th>成员</th><th>角色</th><th>访问</th><th></th></tr></thead><tbody><tr v-for="item in members" :key="item.subject"><td><strong>{{ item.displayName }}</strong><small class="table-note">{{ item.subject }}</small></td><td>{{ roles[item.role] }}</td><td><StatusBadge :status="item.enabled ? 'ACTIVE' : 'ARCHIVED'" :text="item.enabled ? '已启用' : '已停用'" /></td><td><button type="button" class="text-button" @click="Object.assign(member, { subject: item.subject, role: item.role, enabled: item.enabled })">编辑</button></td></tr></tbody></table></div>
          <form class="inline-form" @submit.prevent="saveMember">
            <div class="form-grid"><label>成员账号<input v-model="member.subject" required maxlength="120" placeholder="已有团队账号" /></label><label>角色<select aria-label="角色" v-model="member.role"><option v-for="(name, key) in roles" :key="key" :value="key">{{ name }}</option></select></label></div>
            <label class="checkbox"><input v-model="member.enabled" type="checkbox" />启用访问</label><button class="button primary" :disabled="busy">保存成员</button>
          </form>
        </template>
        <p v-else class="muted">{{ project.projectKey ? '成员权限由项目负责人维护。' : '共享知识对已启用的团队成员可见。' }}</p>
      </section>
    </div>
  </section>
</template>
