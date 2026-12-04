<script setup>
import { computed, inject, onActivated, onDeactivated, ref, watch } from 'vue'
import { CircleCheck, FlaskConical, RefreshCw } from '@lucide/vue'
import StatusBadge from '../components/StatusBadge.vue'
import { label, timeLabel } from '../lib/presentation'

const { api, session, projectName } = inject('workspace')
const projects = computed(() => session.projects.filter(item => item.canPublish))
const scope = ref('')
const revision = ref('')
const rows = ref([])
const selected = ref(null)
const busy = ref(false)
const error = ref('')
let sequence = 0
let timer
let active = false
const pending = row => row.status === 'QUEUED' || row.status === 'RUNNING'
const checks = { ANSWER_STATUS: '回答状态与预期不同', SOURCE_VERSION: '引用版本与预期不同', RULE_VALUE: '规则量值或单位与预期不同', ARCHIVED_VERSION_CITED: '引用了已归档版本' }
const stats = computed(() => [
  { label: '回归记录', value: rows.value.length },
  { label: '通过', value: rows.value.filter(row => row.status === 'PASSED').length, tone: 'success' },
  { label: '需核查', value: rows.value.filter(row => ['FAILED', 'ERROR'].includes(row.status)).length, tone: 'danger' },
  { label: '待执行', value: rows.value.filter(pending).length, tone: 'accent' },
])

function load() {
  if (!scope.value) return
  return fetchRows({ projectKey: scope.value === 'GLOBAL' ? null : scope.value, publicationRevision: revision.value || null })
}

async function fetchRows(query, background = false) {
  clearTimeout(timer)
  const token = ++sequence
  if (!background) busy.value = true
  error.value = ''
  try {
    const data = await api.json('/evaluation/regressions', { query })
    if (token !== sequence) return
    rows.value = data
    selected.value = data.find(item => item.id === selected.value?.id) || null
    if (active && data.some(pending)) timer = setTimeout(() => fetchRows(query, true), 1500)
  } catch (failure) {
    if (token !== sequence) return
    if (!background) rows.value = []
    error.value = failure.message
  } finally { if (token === sequence) busy.value = false }
}
function consume() {
  const next = session.evaluationTarget
  if (next) { scope.value = next.projectKey || 'GLOBAL'; revision.value = next.revision; session.evaluationTarget = null }
  else if (!scope.value) scope.value = projects.value.find(item => item.projectKey)?.projectKey || 'GLOBAL'
  load()
}
onActivated(() => { active = true; consume() })
onDeactivated(() => { active = false; sequence++; clearTimeout(timer) })
watch(() => session.evaluationTarget, target => { if (active && target) consume() })
</script>

<template>
  <section>
    <header class="page-heading"><div><h1>回归评测</h1><p>核对发布前后的回答状态、引用版本和规则值。</p></div><button type="button" class="button secondary" :disabled="busy" @click="load"><RefreshCw :size="17" />刷新结果</button></header>
    <div class="stat-grid"><div v-for="stat in stats" :key="stat.label" class="surface stat-card" :data-tone="stat.tone"><span>{{ stat.label }}</span><strong>{{ stat.value }}</strong></div></div>
    <section class="surface detail-card">
      <form class="filter-bar" @submit.prevent="load">
        <label>项目范围<select aria-label="项目范围" v-model="scope" @change="revision = ''; load()"><option v-for="item in projects" :key="item.spaceId" :value="item.projectKey || 'GLOBAL'">{{ projectName(item.projectKey) }}</option></select></label>
        <label>发布修订<input v-model="revision" type="number" min="1" placeholder="最近记录" /></label><button class="button primary" :disabled="busy">查询</button>
      </form>
      <p v-if="error" class="notice danger" role="alert">{{ error }}</p>
      <p v-else-if="busy" class="muted" role="status">正在读取回归记录…</p>
      <div v-else-if="!rows.length" class="empty-panel"><FlaskConical :size="30" /><p>当前范围暂无回归记录</p></div>
      <div v-else class="table-scroll"><table>
        <thead><tr><th>回归用例</th><th>发布前后</th><th>快照修订</th><th>查询时点</th><th>结果</th><th></th></tr></thead>
        <tbody><tr v-for="row in rows" :key="row.id"><td><strong>{{ row.caseKey }}</strong><small class="table-note">发布 R{{ row.publicationRevision }}</small></td><td>{{ row.phase === 'BEFORE' ? '发布前' : '发布后' }}</td><td>R{{ row.snapshotRevision }}</td><td>{{ timeLabel(row.asOf) }}</td><td><StatusBadge :status="row.status" /></td><td><button type="button" class="text-button" :aria-expanded="selected?.id === row.id" @click="selected = selected?.id === row.id ? null : row">查看</button></td></tr></tbody>
      </table></div>
    </section>
    <section v-if="selected" class="surface detail-card below-card">
      <div class="section-head"><div class="section-label"><CircleCheck :size="20" /><h2>{{ selected.caseKey }}</h2></div><StatusBadge :status="selected.status" /></div>
      <dl class="details-grid"><div><dt>期望来源版本</dt><dd class="uuid">{{ selected.expectedVersionId }}</dd></div><div><dt>实际引用版本</dt><dd class="uuid">{{ selected.result?.actual?.citedVersionIds?.join('、') || '—' }}</dd></div><div><dt>回答状态</dt><dd>{{ label(selected.result?.actual?.status) }}</dd></div><div><dt>实际规则值</dt><dd>{{ selected.result?.actual?.amount ?? '—' }} {{ selected.result?.actual?.unit }}</dd></div></dl>
      <p v-if="selected.result?.error" class="notice danger">{{ selected.result.error }}</p>
      <ul v-if="selected.result?.failedChecks?.length" class="notice danger"><li v-for="check in selected.result.failedChecks" :key="check">{{ checks[check] || check }}</li></ul>
    </section>
  </section>
</template>
