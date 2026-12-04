<script setup>
import { computed, inject, onActivated, onBeforeUnmount, onDeactivated, onMounted, reactive, ref } from 'vue'
import { Download, FileText, RefreshCw } from '@lucide/vue'
import StatusBadge from './StatusBadge.vue'
import {
  checkedLink, documentAuthorities, documentExtensions, documentRoles, locationLabel, timeLabel,
} from '../lib/presentation'

const { api, session, projectName, openDocument } = inject('workspace')
const items = ref([])
const current = ref(null)
const notice = ref('')
const error = ref('')
const busy = ref(false)
const page = ref(0)
const openForm = ref('')
const file = ref(null)
const uploadKey = ref(null)
const upload = reactive({ title: '', sourceUrl: '', sourceLocator: '', sourceKey: '', reviewer: '' })
const decision = reactive({ projectKey: '', authority: '', sourceRole: '', reason: '' })
const mapping = reactive({ sourceKey: '', trustedUploader: '', projectKey: '' })
const teamOwner = computed(() => session.projects.some(space => !space.projectKey && space.canPublish))
const editable = computed(() => session.projects.filter(space => space.canEdit))
const retryFiling = computed(() => current.value?.status === 'CONFIRMING' && current.value.decidedBy === session.username)
const original = computed(() => checkedLink(current.value?.source?.url))
let timer
let selection = 0
let active = true

function intakePath(id = current.value.id) { return `/intakes/${id}` }

async function loadList() {
  try { items.value = await api.json('/intakes', { query: { page: page.value } }) }
  catch (failure) { error.value = failure.message }
}

async function select(id, polling = false) {
  const request = ++selection
  clearTimeout(timer)
  try {
    const result = await api.json(intakePath(id))
    if (request !== selection || !active) return
    const changed = current.value?.id !== id || current.value?.status !== result.status
    current.value = result
    if (changed || !polling) {
      const hint = result.decision || result.suggestion
      Object.assign(decision, {
        projectKey: hint?.projectKey || '',
        authority: hint?.authority || '',
        sourceRole: hint?.sourceRole || '',
        reason: result.decision?.reason || '',
      })
    }
    if (['STAGING', 'QUEUED', 'PROCESSING'].includes(result.status)) {
      timer = setTimeout(() => select(id, true), 1200)
    } else if (changed) {
      await loadList()
    }
  } catch (failure) {
    if (request === selection && active) error.value = failure.message
  }
}

onMounted(loadList)
onActivated(() => {
  active = true
  if (current.value) select(current.value.id, true)
})
function stop() { active = false; selection++; clearTimeout(timer) }
onDeactivated(stop)
onBeforeUnmount(stop)

async function action(work, message) {
  error.value = ''; notice.value = ''; busy.value = true
  try { await work(); notice.value = message }
  catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}

function send() {
  if (!file.value) return
  return action(async () => {
    const form = new FormData()
    form.append('file', file.value)
    for (const [name, value] of Object.entries(upload)) if (value.trim()) form.append(name, value.trim())
    uploadKey.value ||= crypto.randomUUID()
    const result = await api.json('/intakes', { method: 'POST', body: form, key: uploadKey.value })
    openForm.value = ''; file.value = null; uploadKey.value = null; page.value = 0
    await Promise.all([loadList(), select(result.id)])
  }, '资料已接收')
}

function fileDraft() {
  return action(async () => {
    const id = current.value.id
    const body = retryFiling.value ? current.value.decision : { ...decision, reason: decision.reason.trim() || null }
    try { await api.json(intakePath(id) + '/confirm', { method: 'POST', body }) }
    finally { await select(id, true) }
  }, '草稿已创建，可以提交审核')
}

function saveMapping() {
  return action(async () => {
    await api.json('/intakes/mappings', { method: 'PUT', body: {
      ...mapping, sourceKey: mapping.sourceKey.trim(), trustedUploader: mapping.trustedUploader.trim(),
    } })
    openForm.value = ''
  }, '来源映射已保存')
}

function download() {
  return action(() => api.download('/api' + intakePath() + '/file', current.value.filename), '')
}

function showDraft() {
  const { documentId, versionId, decision: { projectKey } } = current.value
  openDocument({ documentId, versionId, projectKey })
}
</script>

<template>
  <div class="admin-grid document-grid">
    <section class="surface list-card">
      <div class="section-head">
        <h2>资料接入</h2>
        <button class="icon-button" type="button" aria-label="刷新接入记录" @click="loadList"><RefreshCw :size="18" /></button>
      </div>
      <div class="button-row">
        <button class="button primary" type="button" @click="openForm = 'upload'">上传待归属资料</button>
        <button v-if="teamOwner" class="button secondary" type="button" @click="openForm = 'mapping'">设置信任来源</button>
      </div>
      <p v-if="!items.length" class="muted">暂无接入记录</p>
      <button v-for="item in items" :key="item.id" class="record-button" :class="{ selected: item.id === current?.id }"
              type="button" @click="openForm = ''; error = ''; notice = ''; select(item.id)">
        <span class="soft-icon"><FileText :size="18" /></span>
        <span><strong>{{ item.title }}</strong><small>{{ timeLabel(item.createdAt) }}</small></span>
        <StatusBadge :status="item.status" />
      </button>
      <div v-if="page || items.length === 25" class="pagination">
        <button class="text-button" type="button" :disabled="!page" @click="page--; loadList()">上一页</button>
        <span>第 {{ page + 1 }} 页</span>
        <button class="text-button" type="button" :disabled="items.length < 25" @click="page++; loadList()">下一页</button>
      </div>
    </section>

    <section class="surface detail-card">
      <p v-if="error" class="notice danger" role="alert">{{ error }}</p>
      <p v-if="notice" class="notice success" role="status">{{ notice }}</p>
      <form v-if="openForm === 'upload'" class="page-form" @submit.prevent="send" @input="uploadKey = null">
        <h2>上传待归属资料</h2>
        <p class="muted">原件和预览仅可由你及你指定的有权审核人访问。确认后会生成知识库草稿。</p>
        <div class="form-grid">
          <label>原文件<input type="file" :accept="documentExtensions" required @change="file = $event.target.files[0]" /></label>
          <label>资料名称<input v-model="upload.title" maxlength="240" placeholder="默认使用文件名" /></label>
          <label>出处链接<input v-model="upload.sourceUrl" type="url" placeholder="https://" /></label>
          <label>出处定位<input v-model="upload.sourceLocator" maxlength="300" placeholder="文档章节或消息编号" /></label>
          <label>信任来源标识<input v-model="upload.sourceKey" maxlength="150" placeholder="已配置时填写" /></label>
          <label>审核人账号<input v-model="upload.reviewer" maxlength="150" placeholder="可选，填写登录账号" /></label>
        </div>
        <div class="form-actions">
          <button class="button secondary" type="button" @click="openForm = ''">取消</button>
          <button class="button primary" :disabled="busy">接入并解析</button>
        </div>
      </form>

      <form v-else-if="openForm === 'mapping'" class="page-form" @submit.prevent="saveMapping">
        <h2>设置信任来源</h2>
        <p class="muted">只有指定账号提交同一来源标识时，才按映射建议归属。</p>
        <div class="form-grid">
          <label>来源标识<input v-model="mapping.sourceKey" maxlength="150" required placeholder="例如 wiki:billing" /></label>
          <label>可信上传账号<input v-model="mapping.trustedUploader" maxlength="150" required /></label>
          <label>目标空间<select v-model="mapping.projectKey" aria-label="目标空间" required>
            <option value="">选择空间</option>
            <option v-for="space in editable" :key="space.spaceId" :value="space.projectKey || 'GLOBAL'">{{ projectName(space.projectKey) }}</option>
          </select></label>
        </div>
        <div class="form-actions">
          <button class="button secondary" type="button" @click="openForm = ''">取消</button>
          <button class="button primary" :disabled="busy">保存映射</button>
        </div>
      </form>

      <template v-else-if="current">
        <div class="section-head">
          <div><h2>{{ current.title }}</h2><p class="muted">{{ current.filename }} · {{ current.uploader }}</p></div>
          <StatusBadge :status="current.status" />
        </div>
        <div class="button-row">
          <button class="button secondary" type="button" :disabled="busy || current.status === 'STAGING'" @click="download"><Download :size="17" />下载原件</button>
          <a v-if="original" class="button secondary" :href="original" target="_blank" rel="noopener noreferrer">打开出处</a>
          <button v-if="current.versionId" class="button primary" type="button" @click="showDraft">查看知识库版本</button>
        </div>
        <p v-if="current.errorCode && current.status === 'FAILED'" class="notice danger" role="alert">解析失败 · {{ current.errorCode }}</p>
        <p v-if="current.decidedAt" class="metadata">
          {{ current.decidedBy }} 于 {{ timeLabel(current.decidedAt) }} 确认归属至 {{ projectName(current.decision.projectKey) }}
          <template v-if="current.decision.reason"> · {{ current.decision.reason }}</template>
        </p>
        <form v-if="current.status === 'REVIEW' && current.destinations.length" class="page-form" @submit.prevent="fileDraft">
          <h3>确认归属</h3>
          <p class="muted" v-if="current.suggestion?.basis === 'SOURCE_MAPPING'">根据可信来源建议归入 {{ projectName(current.suggestion.projectKey) }}。</p>
          <p class="muted" v-else-if="current.suggestion">根据预览片段 {{ current.suggestion.evidence.join('、') }}，建议归入 {{ projectName(current.suggestion.projectKey) }}。</p>
          <p class="muted" v-else>暂无明确归属建议。请核对原件并选择空间。</p>
          <div class="form-grid">
            <label>归属空间<select v-model="decision.projectKey" aria-label="归属空间" required>
              <option value="">选择空间</option>
              <option v-for="space in current.destinations" :key="space.spaceId" :value="space.projectKey || 'GLOBAL'">{{ projectName(space.projectKey) }}</option>
            </select></label>
            <label>审核类型<select v-model="decision.authority" aria-label="审核类型" required>
              <option value="">选择类型</option>
              <option v-for="(name, key) in documentAuthorities" :key="key" :value="key">{{ name }}</option>
            </select></label>
            <label>来源角色<select v-model="decision.sourceRole" aria-label="来源角色" required>
              <option value="">选择角色</option>
              <option v-for="(name, key) in documentRoles" :key="key" :value="key">{{ name }}</option>
            </select></label>
            <label>确认备注<input v-model="decision.reason" maxlength="300" placeholder="选填" /></label>
          </div>
          <div class="form-actions"><button class="button primary" :disabled="busy">确认并创建草稿</button></div>
        </form>
        <p v-else-if="current.status === 'REVIEW'" class="muted">当前账号没有可归入的空间。请由指定审核人确认。</p>
        <button v-if="retryFiling" class="button secondary" type="button" :disabled="busy" @click="fileDraft">继续生成草稿</button>
        <details v-if="current.preview.length" class="intake-preview" :open="current.status === 'REVIEW'">
          <summary>解析预览</summary>
          <div class="chunk-list">
            <article v-for="(block, index) in current.preview" :key="index">
              <p class="metadata">片段 {{ index + 1 }} · {{ locationLabel(block.anchor) }}</p><p>{{ block.content }}</p>
            </article>
          </div>
        </details>
      </template>
      <div v-else class="empty-panel small"><FileText :size="24" /><p>选择一条接入记录查看原件和归属</p></div>
    </section>
  </div>
</template>

<style scoped>
.intake-preview { margin-top: 20px; }
summary { cursor: pointer; font-weight: 600; }
.chunk-list p:last-child { white-space: pre-wrap; }
.detail-card > .button-row { margin-bottom: 12px; }
</style>
