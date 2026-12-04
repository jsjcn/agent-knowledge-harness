<script setup>
import { computed, inject, onActivated, onBeforeUnmount, onDeactivated, reactive, ref, watch } from 'vue'
import { BookOpen, Download, ExternalLink, FileText, FlaskConical, FolderOpen, RefreshCw, Search, Upload } from '@lucide/vue'
import StatusBadge from '../components/StatusBadge.vue'
import IntakePanel from '../components/IntakePanel.vue'
import { checkedLink, documentAuthorities as authorities, documentExtensions, documentRoles as roles, feedbackCategories, locationLabel, timeLabel } from '../lib/presentation'

const { api, session, projectName, openEvaluation } = inject('workspace')
const scopes = computed(() => session.projects)
const scope = ref('')
const currentScope = computed(() => scopes.value.find(item => (item.projectKey || 'GLOBAL') === scope.value))
const titleFilter = ref('')
const page = ref(0)
const listing = ref({ items: [], hasMore: false })
const versions = ref([])
const detail = ref(null)
const chunks = ref([])
const error = ref('')
const saved = ref('')
const busy = ref(false)
const listBusy = ref(false)
const uploadMode = ref('')
const showIntake = ref(false)
const form = ref('')
const publishMode = ref('publish')
const feedbackOptions = ref([])
const publication = reactive({ effectiveFrom: '', effectiveTo: '', ruleVersionIds: [], feedbackIds: [] })
const upload = reactive({ file: null, title: '', authority: 'APPROVED_REFERENCE', sourceRole: 'REFERENCE', sourceUrl: '', sourceLocator: '' })
const rule = reactive({ key: '', amount: '', unit: '', sourceChunkId: '', evidenceRole: 'PROPOSED' })
const test = reactive({ key: '', question: '', status: 'ANSWERED', ruleKey: '', amount: '', unit: '', claims: '' })
let listSequence = 0
let detailSequence = 0
let timer

const version = computed(() => detail.value?.version)
const rules = computed(() => detail.value?.ruleCandidates || [])
const publishableRules = computed(() => rules.value.filter(item => item.reviewStatus !== 'REJECTED' && item.evidenceRole !== 'OBSERVED'))
const showChunks = ref(false)
const ingesting = computed(() => version.value && ['STAGING', 'UPLOADED', 'PROCESSING'].includes(version.value.ingestStatus))
const statuses = { ANSWERED: '有据回答', PARTIAL: '部分有据', INSUFFICIENT: '证据不足', WAITING_CLARIFICATION: '待澄清', WAITING_CONFIRMATION: '待确认' }

function projectKey() { return scope.value === 'GLOBAL' ? null : scope.value }
function path(documentId = version.value.documentId, versionId = version.value.versionId) { return `/documents/${documentId}/versions/${versionId}` }
function changeScope() {
  page.value = 0; detail.value = null; versions.value = []; chunks.value = []; uploadMode.value = ''; form.value = ''; saved.value = ''
  detailSequence++
  clearTimeout(timer)
  loadList()
}
async function loadList() {
  if (!scope.value) return
  const token = ++listSequence
  listBusy.value = true
  try {
    const result = await api.json('/documents', { query: { projectKey: projectKey(), title: titleFilter.value.trim(), page: page.value } })
    if (token === listSequence) listing.value = result
  } catch (failure) { if (token === listSequence) error.value = failure.message }
  finally { if (token === listSequence) listBusy.value = false }
}

async function select(documentId, versionId, keepForm = false) {
  const token = ++detailSequence
  clearTimeout(timer)
  if (!keepForm) { form.value = ''; uploadMode.value = ''; showChunks.value = false; error.value = '' }
  try {
    const all = await api.json(`/documents/${documentId}/versions`)
    const id = versionId || all.at(-1).versionId
    const result = await api.json(path(documentId, id))
    const sections = result.version.ingestStatus === 'READY' ? await api.json(path(documentId, id) + '/chunks') : []
    if (token !== detailSequence) return
    detail.value = result; versions.value = all; chunks.value = sections
    if (ingesting.value) timer = setTimeout(() => select(documentId, id, true), 1000)
  } catch (failure) { if (token === detailSequence) error.value = failure.message }
}
function consumeTarget() {
  const target = session.documentTarget
  if (target) {
    showIntake.value = false
    scope.value = target.projectKey || 'GLOBAL'; titleFilter.value = ''; page.value = 0
    session.documentTarget = null
    loadList(); select(target.documentId, target.versionId)
  } else if (!scope.value) {
    scope.value = scopes.value.find(item => item.projectKey)?.projectKey || 'GLOBAL'
    loadList()
  } else if (ingesting.value) select(version.value.documentId, version.value.versionId, true)
}
onActivated(consumeTarget)
watch(() => session.documentTarget, target => { if (target) consumeTarget() })
onDeactivated(() => { detailSequence++; clearTimeout(timer) })
onBeforeUnmount(() => clearTimeout(timer))

async function action(work, message) {
  error.value = ''; saved.value = ''; busy.value = true
  try { await work(); saved.value = message }
  catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}
function beginUpload(mode) {
  uploadMode.value = mode; form.value = ''; error.value = ''
  const base = mode === 'version' ? version.value : null
  Object.assign(upload, { file: null, title: base?.title || '', authority: base?.authority || 'APPROVED_REFERENCE',
    sourceRole: base?.sourceMetadata?.role || 'REFERENCE', sourceUrl: base?.sourceMetadata?.url || '', sourceLocator: base?.sourceMetadata?.locator || '' })
}
function sendUpload() {
  if (!upload.file) return
  return action(async () => {
    const data = new FormData()
    data.append('file', upload.file)
    if (projectKey()) data.append('projectKey', projectKey())
    if (uploadMode.value === 'version') data.append('documentId', version.value.documentId)
    for (const [name, value] of Object.entries(upload)) if (name !== 'file' && String(value).trim()) data.append(name, String(value).trim())
    const result = await api.json('/documents', { method: 'POST', body: data, key: crypto.randomUUID() })
    uploadMode.value = ''; page.value = 0; titleFilter.value = ''
    await Promise.all([loadList(), select(result.documentId, result.versionId)])
  }, '资料已接收，正在处理索引')
}
function review(operation) {
  return action(async () => {
    const current = version.value
    await api.json(path() + '/' + operation, { method: 'POST' })
    await Promise.all([loadList(), select(current.documentId, current.versionId)])
  }, operation === 'submit' ? '版本已提交审核' : '版本已驳回')
}
async function openPublish(mode) {
  publishMode.value = mode; form.value = 'publication'; feedbackOptions.value = []
  Object.assign(publication, { effectiveFrom: '', effectiveTo: '', ruleVersionIds: [], feedbackIds: [] })
  if (mode === 'publish') {
    try { feedbackOptions.value = (await api.json('/agent/feedback', { query: { projectKey: projectKey() } })).filter(item => item.resolvedRevision == null) }
    catch (failure) { error.value = failure.message }
  }
}
function sendPublication() {
  const mode = publishMode.value
  const current = version.value
  return action(async () => {
    const { revision } = await api.json('/knowledge/revision')
    const result = await api.json(path() + '/' + mode, { method: 'POST', body: {
      expectedRevision: revision, effectiveFrom: publication.effectiveFrom.trim() || null, effectiveTo: publication.effectiveTo.trim() || null,
      ruleVersionIds: publication.ruleVersionIds, feedbackIds: publication.feedbackIds,
    } })
    await Promise.all([loadList(), select(current.documentId, current.versionId)])
    lastPublication.value = { revision: result.revision, projectKey: current.projectKey }
  }, mode === 'publish' ? '版本已发布' : '版本已归档')
}
const lastPublication = ref(null)
function proposeRule() {
  return action(async () => {
    const current = version.value
    await api.json(path() + '/rules', { method: 'POST', body: {
      ruleKey: rule.key.trim(), amount: Number(rule.amount), unit: rule.unit.trim(), sourceChunkId: rule.sourceChunkId, evidenceRole: rule.evidenceRole,
    } })
    await select(current.documentId, current.versionId)
  }, '规则候选已登记')
}
function registerCase() {
  return action(async () => {
    await api.json('/evaluation/cases', { method: 'POST', body: {
      documentId: version.value.documentId, sourceVersionId: version.value.versionId, caseKey: test.key.trim(), question: test.question.trim(),
      expectedStatus: test.status, ruleKey: test.ruleKey.trim() || null, expectedAmount: test.amount === '' ? null : Number(test.amount), expectedUnit: test.unit.trim() || null,
      requiredClaims: ['ANSWERED', 'PARTIAL'].includes(test.status) ? test.claims.split('\n').map(line => line.trim()).filter(Boolean) : [],
    } })
    form.value = ''
  }, '回归用例已登记')
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div><h1>知识库</h1><p>接入资料、审核规则，管理可追溯的发布版本。</p></div>
      <div class="button-row">
        <button class="button secondary" type="button" :aria-pressed="showIntake" @click="showIntake = !showIntake">{{ showIntake ? '返回资料目录' : '资料接入与归属' }}</button>
        <button v-if="!showIntake && currentScope?.canEdit" class="button primary" type="button" @click="beginUpload('new')"><Upload :size="18" />上传资料</button>
      </div>
    </header>
    <IntakePanel v-if="showIntake" />
    <template v-else>
    <p v-if="error" class="notice danger" role="alert">{{ error }}</p>
    <div v-if="saved" class="notice success notice-actions" role="status">{{ saved }}<button v-if="lastPublication && (saved === '版本已发布' || saved === '版本已归档')" type="button" class="text-button" @click="openEvaluation(lastPublication.projectKey, lastPublication.revision)">查看 R{{ lastPublication.revision }} 回归</button></div>
    <form v-if="uploadMode" class="surface page-form inline-form" @submit.prevent="sendUpload">
      <div class="section-head"><h2>{{ uploadMode === 'version' ? '上传新版本' : '上传资料' }}</h2><span class="metadata">{{ projectName(projectKey()) }}</span></div>
      <div class="form-grid"><label>文件<input type="file" :accept="documentExtensions" required @change="upload.file = $event.target.files[0]" /></label><label>资料名称<input v-model="upload.title" maxlength="240" placeholder="默认使用文件名" /></label><label>审核类型<select aria-label="审核类型" v-model="upload.authority"><option v-for="(name, key) in authorities" :key="key" :value="key">{{ name }}</option></select></label><label>来源角色<select aria-label="来源角色" v-model="upload.sourceRole"><option v-for="(name, key) in roles" :key="key" :value="key">{{ name }}</option></select></label><label>公开出处<input v-model="upload.sourceUrl" type="url" placeholder="https://" /></label><label>出处定位<input v-model="upload.sourceLocator" maxlength="300" placeholder="小节或记录编号" /></label></div>
      <div class="form-actions"><button type="button" class="button secondary" @click="uploadMode = ''">取消</button><button class="button primary" :disabled="busy">接入资料</button></div>
    </form>

    <div class="admin-grid document-grid">
      <section class="surface list-card">
        <div class="section-head"><h2>资料目录</h2><button class="icon-button" type="button" aria-label="刷新目录" title="刷新目录" @click="loadList"><RefreshCw :size="18" /></button></div>
        <form class="library-filters" @submit.prevent="page = 0; loadList()">
          <select v-model="scope" aria-label="资料范围" @change="changeScope"><option v-for="item in scopes" :key="item.spaceId" :value="item.projectKey || 'GLOBAL'">{{ projectName(item.projectKey) }}</option></select>
          <div class="search-input"><input v-model="titleFilter" maxlength="240" aria-label="资料标题" placeholder="筛选资料标题" /><button type="submit" class="icon-button" aria-label="筛选资料"><Search :size="17" /></button></div>
        </form>
        <p v-if="listBusy" class="muted" role="status">正在读取资料…</p>
        <div v-else-if="!listing.items.length" class="empty-panel small"><FolderOpen :size="25" /><p>当前范围暂无资料</p></div>
        <button v-for="item in listing.items" :key="item.documentId" type="button" class="record-button" :class="{ selected: item.documentId === version?.documentId }" @click="select(item.documentId, item.versionId)">
          <span class="soft-icon"><FileText :size="18" /></span><span><strong>{{ item.title }}</strong><small>V{{ item.versionNo }} · {{ authorities[item.authority] }}</small></span><StatusBadge :status="item.ingestStatus === 'READY' ? item.knowledgeStatus : item.ingestStatus" />
        </button>
        <div v-if="page || listing.hasMore" class="pagination"><button type="button" class="text-button" :disabled="!page" @click="page--; loadList()">上一页</button><span>第 {{ page + 1 }} 页</span><button type="button" class="text-button" :disabled="!listing.hasMore" @click="page++; loadList()">下一页</button></div>
      </section>

      <section v-if="version" class="surface detail-card document-detail">
        <div class="section-head"><div><h2>{{ version.title }}</h2><p class="muted">{{ projectName(version.projectKey) }} · {{ authorities[version.authority] }}</p></div><StatusBadge :status="version.ingestStatus === 'READY' ? version.knowledgeStatus : version.ingestStatus" /></div>
        <div class="version-strip">
          <label>查看版本<select aria-label="查看版本" :value="version.versionId" @change="select(version.documentId, $event.target.value)"><option v-for="item in versions" :key="item.versionId" :value="item.versionId">V{{ item.versionNo }} · {{ timeLabel(item.updatedAt) }}</option></select></label>
          <button v-if="currentScope?.canEdit" type="button" class="button secondary" @click="beginUpload('version')"><Upload :size="17" />上传新版本</button>
        </div>
        <div class="document-meta"><StatusBadge :status="version.reviewStatus" /><span>{{ version.chunkCount }} 个片段</span><span>更新 {{ timeLabel(version.updatedAt) }}</span></div>
        <p v-if="version.errorCode" class="notice danger" role="alert">处理失败 · {{ version.errorCode }}</p>
        <div class="button-row">
          <button type="button" class="text-button" @click="action(() => api.download('/api' + path() + '/file', version.originalFilename), '已下载资料')"><Download :size="16" />下载原文件</button>
          <a v-if="checkedLink(version.sourceMetadata?.url)" class="text-button" :href="checkedLink(version.sourceMetadata.url)" target="_blank" rel="noopener noreferrer"><ExternalLink :size="16" />公开出处</a>
          <button v-if="chunks.length" type="button" class="text-button" :aria-expanded="showChunks" @click="showChunks = !showChunks"><BookOpen :size="16" />{{ showChunks ? '收起证据片段' : '查看证据片段' }}</button>
        </div>
        <div v-if="showChunks" class="chunk-list"><article v-for="chunk in chunks" :key="chunk.chunkId"><p class="metadata">{{ locationLabel(chunk.anchor) }}</p><p>{{ chunk.content }}</p></article></div>
        <div v-if="rules.length"><div class="section-head spaced"><h3>规则候选</h3></div><div class="table-scroll"><table><thead><tr><th>规则</th><th>量值</th><th>审核状态</th></tr></thead><tbody><tr v-for="item in rules" :key="item.ruleVersionId"><td><code>{{ item.ruleKey }}</code></td><td>{{ item.amount }} {{ item.unit }}</td><td><StatusBadge :status="item.reviewStatus" /></td></tr></tbody></table></div></div>

        <div v-if="version.ingestStatus === 'READY'" class="button-row section-actions">
          <button v-if="currentScope?.canEdit && ['DRAFT', 'PENDING'].includes(version.reviewStatus)" type="button" class="button secondary" @click="form = 'rule'">登记规则</button>
          <button v-if="currentScope?.canEdit && version.reviewStatus === 'DRAFT'" type="button" class="button primary" :disabled="busy" @click="review('submit')">送审</button>
          <button v-if="currentScope?.canPublish && ['PENDING','APPROVED'].includes(version.reviewStatus)" type="button" class="button primary" @click="openPublish('publish')">发布版本</button>
          <button v-if="currentScope?.canPublish && version.reviewStatus === 'PENDING'" type="button" class="button secondary" :disabled="busy" @click="review('reject')">驳回</button>
          <button v-if="currentScope?.canPublish && version.knowledgeStatus === 'ACTIVE'" type="button" class="button secondary" @click="openPublish('archive')">归档</button>
          <button v-if="currentScope?.canPublish && version.reviewStatus !== 'REJECTED'" type="button" class="button secondary" @click="form = 'case'"><FlaskConical :size="17" />登记回归用例</button>
        </div>

        <form v-if="form === 'rule'" class="inline-form" @submit.prevent="proposeRule">
          <h3>登记规则候选</h3><div class="form-grid"><label>规则键<input v-model="rule.key" required maxlength="64" /></label><label>量值<input v-model="rule.amount" required type="number" min="0" step="any" /></label><label>单位<input v-model="rule.unit" required maxlength="24" placeholder="如 DAY、FLAG" /></label><label>证据类型<select aria-label="证据类型" v-model="rule.evidenceRole"><option value="PROPOSED">正式候选</option><option value="OBSERVED">实际观察</option></select></label></div>
          <label>依据片段<select aria-label="依据片段" v-model="rule.sourceChunkId" required><option value="">选择依据</option><option v-for="chunk in chunks" :key="chunk.chunkId" :value="chunk.chunkId">{{ locationLabel(chunk.anchor) }} · {{ chunk.content.slice(0, 48) }}</option></select></label><div class="form-actions"><button type="button" class="button secondary" @click="form = ''">取消</button><button class="button primary" :disabled="busy">保存候选</button></div>
        </form>

        <form v-else-if="form === 'publication'" class="inline-form" @submit.prevent="sendPublication">
          <h3>{{ publishMode === 'publish' ? '确认发布' : '确认归档' }}</h3>
          <div class="form-grid"><label>生效开始<input v-model="publication.effectiveFrom" placeholder="留空为当前时点" /></label><label>生效结束<input v-model="publication.effectiveTo" placeholder="留空为持续生效" /></label></div>
          <fieldset v-if="publishMode === 'publish' && publishableRules.length"><legend>随版本发布的正式规则</legend><label v-for="item in publishableRules" :key="item.ruleVersionId" class="checkbox"><input v-model="publication.ruleVersionIds" type="checkbox" :value="item.ruleVersionId" />{{ item.ruleKey }} · {{ item.amount }} {{ item.unit }}</label></fieldset>
          <fieldset v-if="feedbackOptions.length"><legend>关联待处理反馈</legend><label v-for="item in feedbackOptions" :key="item.id" class="checkbox"><input v-model="publication.feedbackIds" type="checkbox" :value="item.id" /><span>{{ feedbackCategories[item.category] }} · {{ item.originalQuestion }}</span></label></fieldset>
          <div class="form-actions"><button type="button" class="button secondary" @click="form = ''">取消</button><button class="button primary" :disabled="busy">{{ publishMode === 'publish' ? '确认发布' : '确认归档' }}</button></div>
        </form>

        <form v-else-if="form === 'case'" class="inline-form" @submit.prevent="registerCase">
          <h3>登记回归用例</h3><div class="form-grid"><label>用例键<input v-model="test.key" required maxlength="64" /></label><label>期望回答状态<select aria-label="期望回答状态" v-model="test.status"><option v-for="(name, key) in statuses" :key="key" :value="key">{{ name }}</option></select></label></div><label>业务问题<textarea v-model="test.question" required maxlength="500" rows="2" /></label>
          <label v-if="['ANSWERED', 'PARTIAL'].includes(test.status)">必须覆盖的事实（可选）<textarea v-model="test.claims" maxlength="1604" rows="3" placeholder="每行一项，最多 5 项，写明适用条件" /></label>
          <div class="form-grid"><label>规则键（可选）<input v-model="test.ruleKey" /></label><label>期望量值（可选）<input v-model="test.amount" type="number" step="any" min="0" /></label><label>期望单位（可选）<input v-model="test.unit" /></label></div><div class="form-actions"><button type="button" class="button secondary" @click="form = ''">取消</button><button class="button primary" :disabled="busy">保存用例</button></div>
        </form>
      </section>
      <section v-else class="surface empty-panel"><FileText :size="32" /><p>选择资料，查看版本和审核状态。</p></section>
    </div>
    </template>
  </section>
</template>
