<script setup>
import { computed, inject, onActivated, reactive, ref } from 'vue'
import { ClipboardCheck, Inbox, MessageSquareText, RefreshCw } from '@lucide/vue'
import EvidenceList from '../components/EvidenceList.vue'
import StatusBadge from '../components/StatusBadge.vue'
import { feedbackCategories, timeLabel } from '../lib/presentation'

const { api, session, projectName, openTask, openEvaluation } = inject('workspace')
const tab = ref('tasks')
const queue = ref([])
const feedback = ref([])
const selected = ref(null)
const scope = ref('')
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const saved = ref('')
const decision = reactive({ type: 'CONFIRM', reason: '', evidenceId: '', mode: 'evidence', source: '', ruleVersionId: '', from: '', to: '' })
const documents = ref([])
const rules = ref([])
const manageable = computed(() => session.projects.filter(project => project.canPublish))
const citations = computed(() => selected.value?.answer?.citations || [])
const waiting = computed(() => selected.value?.status === 'WAITING_CONFIRMATION')
const needsPublication = computed(() => decision.type === 'CONFIRM' && decision.mode === 'publication')
const canSubmit = computed(() =>!!decision.reason.trim() && (decision.type !== 'CONFIRM'
  || (needsPublication.value ? decision.source && decision.ruleVersionId && decision.from.trim() : decision.evidenceId)))
const kinds = { CONFIRMATION: '待确认', MATERIAL: '待补资料' }
const decisionNames = { CONFIRM: '确认', REJECT: '驳回', REQUEST_MORE_INFO: '要求补充' }
let selection = 0
let loadingSequence = 0

async function load() {
  const token = ++loadingSequence
  loading.value = true; error.value = ''
  try {
    if (tab.value === 'tasks') {
      const data = await api.json('/agent/followups')
      if (token === loadingSequence) queue.value = data
    } else {
      const data = await api.json('/agent/feedback', { query: { projectKey: scope.value === 'GLOBAL' ? null : scope.value } })
      if (token === loadingSequence) feedback.value = data
    }
  } catch (failure) { if (token === loadingSequence) error.value = failure.message }
  finally { if (token === loadingSequence) loading.value = false }
}
onActivated(() => {
  if (!scope.value) scope.value = manageable.value.find(item => item.projectKey)?.projectKey || 'GLOBAL'
  load()
})
function switchTab(value) { tab.value = value; saved.value = ''; load() }

async function select(item) {
  const token = ++selection
  error.value = ''; saved.value = ''
  selected.value = item
  Object.assign(decision, { type: 'CONFIRM', reason: '', evidenceId: '', mode: 'evidence', source: '', ruleVersionId: '', from: '', to: '' })
  documents.value = []; rules.value = []
  if (item.followUp?.kind !== 'CONFIRMATION') return
  try {
    const record = await api.json(`/agent/tasks/${item.taskId}`, { query: { review: true } })
    if (token === selection) { selected.value = record; decision.evidenceId = record.answer?.citations?.[0]?.evidenceId || '' }
  } catch (failure) { if (token === selection) error.value = failure.message }
}

async function changeDecisionMode() {
  if (!needsPublication.value) return
  try {
    const response = await api.json('/documents', { query: { projectKey: selected.value.projectKey, size: 100 } })
    documents.value = response.items.filter(item => item.authority === 'OFFICIAL_POLICY' && ['PENDING', 'APPROVED'].includes(item.reviewStatus))
  } catch (failure) { error.value = failure.message }
}

async function loadRules() {
  rules.value = []; decision.ruleVersionId = ''
  const source = documents.value.find(item => item.versionId === decision.source)
  if (!source) return
  try {
    const response = await api.json(`/documents/${source.documentId}/versions/${source.versionId}`)
    rules.value = response.ruleCandidates.filter(item => item.reviewStatus !== 'REJECTED' && item.evidenceRole !== 'OBSERVED')
  } catch (failure) { error.value = failure.message }
}

async function submitDecision() {
  if (!waiting.value || !canSubmit.value || busy.value) return
  const task = selected.value
  error.value = ''; saved.value = ''; busy.value = true
  try {
    const body = { expectedVersion: task.stateVersion, decision: decision.type, reason: decision.reason.trim() }
    if (decision.type === 'CONFIRM') {
      if (needsPublication.value) {
        const source = documents.value.find(item => item.versionId === decision.source)
        const { revision } = await api.json('/knowledge/revision')
        body.publication = { documentId: source.documentId, versionId: source.versionId,
          ruleVersionId: decision.ruleVersionId, expectedRevision: revision, effectiveFrom: decision.from.trim(), effectiveTo: decision.to.trim() || null }
      } else body.evidenceId = decision.evidenceId
    }
    const result = await api.json(`/agent/tasks/${task.taskId}/decision`, { method: 'POST', key: crypto.randomUUID(), body })
    selected.value = result
    saved.value = '决定已提交'
    await load()
  } catch (failure) { error.value = failure.message }
  finally { busy.value = false }
}
</script>

<template>
  <section>
    <header class="page-heading"><div><h1>待办与反馈</h1><p>确认争议证据，处理需要补充或更新的知识。</p></div><button type="button" class="button secondary" :disabled="loading" @click="load"><RefreshCw :size="17" />刷新列表</button></header>
    <div class="page-tabs"><button type="button" :class="{ selected: tab === 'tasks' }" @click="switchTab('tasks')"><ClipboardCheck :size="17" />项目待办</button><button type="button" :class="{ selected: tab === 'feedback' }" @click="switchTab('feedback')"><MessageSquareText :size="17" />用户反馈</button></div>
    <p v-if="error" class="notice danger" role="alert">{{ error }}</p><p v-if="saved" class="notice success" role="status">{{ saved }}</p>

    <div v-if="tab === 'tasks'" class="admin-grid">
      <section class="surface list-card">
        <div class="section-head"><h2>待处理事项</h2><span class="metadata">{{ queue.length }} 项</span></div>
        <p v-if="loading" class="muted">正在读取待办…</p>
        <div v-else-if="!queue.length" class="empty-panel small"><Inbox :size="26" /><p>暂无待处理事项</p></div>
        <button v-for="task in queue" :key="task.taskId" type="button" class="record-button" :class="{ selected: selected?.taskId === task.taskId }" @click="select(task)"><span class="soft-icon"><ClipboardCheck :size="18" /></span><span><strong>{{ task.originalQuestion }}</strong><small>{{ projectName(task.projectKey) }} · {{ timeLabel(task.followUp?.createdAt) }}</small></span><StatusBadge status="PENDING" :text="kinds[task.followUp?.kind]" /></button>
      </section>
      <section v-if="selected" class="surface detail-card">
        <div class="section-head"><div><h2>{{ selected.originalQuestion }}</h2><p class="muted">{{ projectName(selected.projectKey) }}<template v-if="selected.followUp?.assignee"> · {{ selected.followUp.assignee }}</template></p></div><StatusBadge :status="selected.status" /></div>
        <p v-if="selected.followUp?.prompt" class="notice accent">{{ selected.followUp.prompt }}</p>
        <p v-if="selected.answer && !waiting" class="answer-text">{{ selected.answer.answer }}</p>
        <template v-if="waiting">
          <h3>争议证据</h3><EvidenceList :items="citations" />
          <form class="inline-form" @submit.prevent="submitDecision">
            <h3>负责人决定</h3>
            <label>决定<select aria-label="决定" v-model="decision.type"><option v-for="(name, key) in decisionNames" :key="key" :value="key">{{ name }}</option></select></label>
            <label v-if="decision.type === 'CONFIRM'">确认依据<select aria-label="确认依据" v-model="decision.mode" @change="changeDecisionMode"><option value="evidence">采用已引用的证据</option><option value="publication">发布正式规则</option></select></label>
            <label v-if="decision.type === 'CONFIRM' && !needsPublication">选择证据<select aria-label="选择证据" v-model="decision.evidenceId" required><option value="">请选择</option><option v-for="(cite, i) in citations" :key="cite.evidenceId" :value="cite.evidenceId">{{ i + 1 }} · {{ cite.title }}</option></select></label>
            <template v-if="needsPublication">
              <label>正式规则文档<select aria-label="正式规则文档" v-model="decision.source" required @change="loadRules"><option value="">请选择</option><option v-for="item in documents" :key="item.versionId" :value="item.versionId">{{ item.title }} · V{{ item.versionNo }}</option></select></label>
              <label>规则候选<select aria-label="规则候选" v-model="decision.ruleVersionId" required><option value="">请选择</option><option v-for="item in rules" :key="item.ruleVersionId" :value="item.ruleVersionId">{{ item.ruleKey }} · {{ item.amount }} {{ item.unit }}</option></select></label>
              <div class="form-grid"><label>生效开始<input v-model="decision.from" required placeholder="日期或 ISO 时间" /></label><label>生效结束<input v-model="decision.to" placeholder="可选" /></label></div>
            </template>
            <label>理由<textarea v-model="decision.reason" required maxlength="400" rows="3" /></label><button class="button primary" :disabled="busy || !canSubmit">提交决定</button>
          </form>
        </template>
      </section>
      <section v-else class="surface empty-panel"><Inbox :size="32" /><p>选择一项待办查看详情。</p></section>
    </div>

    <section v-else class="surface detail-card">
      <div class="filter-bar"><label>项目范围<select aria-label="项目范围" v-model="scope" @change="load"><option v-for="item in manageable" :key="item.spaceId" :value="item.projectKey || 'GLOBAL'">{{ projectName(item.projectKey) }}</option></select></label></div>
      <p v-if="loading" class="muted">正在读取反馈…</p>
      <div v-else-if="!feedback.length" class="empty-panel"><MessageSquareText :size="27" /><p>当前范围暂无反馈</p></div>
      <div v-else class="table-scroll"><table><thead><tr><th>原问题</th><th>反馈</th><th>提交时间</th><th>处理状态</th></tr></thead><tbody>
        <tr v-for="item in feedback" :key="item.id"><td><strong>{{ item.originalQuestion }}</strong><small v-if="item.comment" class="table-note">{{ item.comment }}</small></td><td>{{ feedbackCategories[item.category] }}</td><td>{{ timeLabel(item.createdAt) }}</td><td><button v-if="item.resolvedRevision != null" type="button" class="text-button" @click="openEvaluation(item.projectKey, item.resolvedRevision)">已关联 R{{ item.resolvedRevision }}</button><StatusBadge v-else status="OPEN" /></td></tr>
      </tbody></table></div>
    </section>
  </section>
</template>
