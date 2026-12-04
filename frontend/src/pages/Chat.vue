<script setup>
import { computed, inject, nextTick, onActivated, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { Send, BookOpen, CircleHelp, Clock3, FileClock, History, Layers3, LoaderCircle, MessageSquareText, Plus, SlidersHorizontal, Sparkles, Workflow } from '@lucide/vue'
import EvidenceList from '../components/EvidenceList.vue'
import StatusBadge from '../components/StatusBadge.vue'
import { feedbackCategories, label, nodes, timeLabel } from '../lib/presentation'
import demo from '../demo/growth.json'

const { api, session, projectName } = inject('workspace')
const input = reactive({ question: '', scope: '', asOf: '', ruleKey: '' })
const clarification = reactive({ reply: '', scope: '' })
const feedback = reactive({ category: 'STALE_KNOWLEDGE', evidence: '', comment: '' })
const question = ref('')
const taskId = ref('')
const answer = ref(null)
const taskStatus = ref('')
const events = ref([])
const error = ref('')
const busy = ref(false)
const advanced = ref(false)
const historyOpen = ref(false)
const history = ref([])
const legacyHistory = ref([])
const historyLoading = ref(false)
const conversation = ref(null)
const turns = ref([])
const before = ref(null)
const selectedTurn = ref(null)
const panel = ref('evidence')
const questionInput = ref(null)
const feedbackOpen = ref(false)
const feedbackBusy = ref(false)
const feedbackSent = ref(false)
let request
let version = 0

const projects = computed(() => session.projects.filter(project => project.projectKey))
const presets = computed(() => session.demo ? demo.examples.filter(item =>
  (!item.project || projects.value.some(project => project.projectKey === item.project)) &&
  (!item.multipleProjects || projects.value.length > 1)).slice(0, 4) : [])
const waitingForScope = computed(() => answer.value?.options?.length > 0)
const citations = computed(() => answer.value?.citations || [])
const answerParts = computed(() => {
  const text = answer.value?.answer || ''
  const indices = new Map(citations.value.map((citation, index) => [citation.evidenceId, index + 1]))
  const parts = []
  let offset = 0
  for (const claim of answer.value?.claims || []) {
    const at = text.indexOf(claim.text, offset)
    if (at < 0) continue
    parts.push({ text: text.slice(offset, at) })
    parts.push({ text: claim.text, sources: (claim.evidenceIds || [claim.evidenceId]).map(id => indices.get(id)).filter(Boolean) })
    offset = at + claim.text.length
  }
  parts.push({ text: text.slice(offset) })
  return parts
})
const latest = computed(() => events.value.at(-1))
const storageKey = `knowledge-agent.conversation.${session.username}`
const messages = computed(() => {
  const saved = turns.value.map(({ number, task }) => ({ ...task, number }))
  if (!question.value) return saved
  const active = {
    taskId: taskId.value, originalQuestion: question.value, answer: answer.value, status: taskStatus.value,
    number: selectedTurn.value, active: true,
  }
  return saved.some(item => item.taskId === active.taskId)
    ? saved.map(item => item.taskId === active.taskId ? active : item)
    : [...saved, active]
})

function reset() {
  version++
  request?.abort()
  question.value = ''; taskId.value = ''; answer.value = null; taskStatus.value = ''; events.value = []
  error.value = ''; busy.value = false; feedbackOpen.value = false; feedbackSent.value = false
  input.question = ''; input.asOf = ''; input.ruleKey = ''; advanced.value = false
  clarification.reply = ''; clarification.scope = ''; panel.value = 'evidence'
  selectedTurn.value = null
}
function openNewConversation() {
  reset()
  conversation.value = null; turns.value = []; before.value = null; input.scope = ''
  sessionStorage.removeItem(storageKey)
  nextTick(() => questionInput.value?.focus())
}
function rememberTurn() {
  if (selectedTurn.value == null || !taskId.value) return
  const turn = { number: selectedTurn.value, task: {
    taskId: taskId.value, originalQuestion: question.value, answer: answer.value, status: taskStatus.value,
  } }
  const existing = turns.value.findIndex(item => item.number === turn.number)
  if (existing >= 0) turns.value.splice(existing, 1, turn)
  else turns.value.push(turn)
}
function applyPreset(preset) {
  input.question = preset.question; input.scope = preset.project; input.asOf = preset.asOf || ''; input.ruleKey = preset.ruleKey || ''
  advanced.value = Boolean(preset.asOf || preset.ruleKey)
  nextTick(() => questionInput.value?.focus())
}
function showAnswer(value) {
  answer.value = value
  taskStatus.value = value.status
  panel.value = value.citations?.length ? 'evidence' : 'events'
}

function onQuestionEnter(event) {
  if (!event.isComposing && event.keyCode !== 229) { event.preventDefault(); ask() }
}

async function ask() {
  if (busy.value || !input.question.trim()) return
  const token = ++version
  request = new AbortController()
  rememberTurn()
  question.value = input.question.trim(); taskId.value = ''; answer.value = null; events.value = []
  selectedTurn.value = null
  taskStatus.value = 'RUNNING'; panel.value = 'events'; error.value = ''; busy.value = true
  feedbackOpen.value = false; feedbackSent.value = false; clarification.reply = ''; clarification.scope = ''
  const body = { question: question.value, projectKey: input.scope || null, asOf: input.asOf.trim() || null, ruleKey: input.ruleKey.trim() || null }
  input.question = ''
  try {
    if (!conversation.value) {
      const created = await api.json('/agent/conversations', { method: 'POST', signal: request.signal })
      if (version !== token) return
      conversation.value = created
      sessionStorage.setItem(storageKey, created.id)
    }
    body.conversationId = conversation.value.id
    body.expectedTurn = conversation.value.lastTurn
    await api.ask(body, (type, item) => {
      if (version !== token) return
      if (type === 'task') {
        taskId.value = item.taskId
        selectedTurn.value = body.expectedTurn + 1
        conversation.value.lastTurn = selectedTurn.value
        rememberTurn()
      }
      if (type === 'step' && item.sequence > (latest.value?.sequence ?? 0)) events.value.push(item)
      if (type === 'answer') { showAnswer(item); rememberTurn() }
    }, request.signal)
    input.scope = ''; input.asOf = ''; input.ruleKey = ''
    nextTick(() => questionInput.value?.scrollIntoView({ block: 'nearest' }))
    if (historyOpen.value) await loadHistory()
  } catch (failure) {
    if (version === token && failure.name !== 'AbortError') {
      error.value = failure.code === 'CONFLICT' ? '会话已更新，刷新会话后可继续发送。' : failure.message
      if (!taskId.value) { input.question = body.question; question.value = ''; taskStatus.value = '' }
    }
  } finally { if (version === token) busy.value = false }
}

async function loadHistory() {
  historyLoading.value = true
  try {
    const [conversations, tasks] = await Promise.all([api.json('/agent/conversations'), api.json('/agent/tasks')])
    history.value = conversations
    legacyHistory.value = tasks.filter(task => !task.conversationId)
  }
  catch (failure) { error.value = failure.message }
  finally { historyLoading.value = false }
}
function toggleHistory() {
  historyOpen.value = !historyOpen.value
  if (historyOpen.value) loadHistory()
}
async function loadConversation(id, preserveDraft = false) {
  if (!id) return
  const draft = preserveDraft ? { ...input } : null
  reset()
  const token = version
  conversation.value = null; turns.value = []; before.value = null; input.scope = ''
  if (draft) Object.assign(input, draft)
  busy.value = true
  try {
    const page = await api.json(`/agent/conversations/${id}`)
    if (token !== version) return
    conversation.value = page.conversation
    turns.value = page.turns
    before.value = page.before
    sessionStorage.setItem(storageKey, id)
    const latestTurn = page.turns.at(-1)
    if (latestTurn) await focusTurn(latestTurn.task.taskId)
  } catch (failure) {
    if (token !== version) return
    if (failure.status === 404) sessionStorage.removeItem(storageKey)
    error.value = failure.message
  } finally { if (token === version) busy.value = false }
}
async function loadOlderTurns() {
  const token = version
  try {
    const page = await api.json(`/agent/conversations/${conversation.value.id}`, { query: { before: before.value } })
    if (token !== version || before.value == null) return
    const known = new Set(turns.value.map(item => item.number))
    turns.value = [...page.turns.filter(item => !known.has(item.number)), ...turns.value]
    before.value = page.before
  } catch (failure) { if (token === version) error.value = failure.message }
}
async function focusTurn(id) {
  const saved = turns.value.find(item => item.task.taskId === id)
  if (!saved) return
  const token = ++version
  request?.abort()
  rememberTurn()
  selectedTurn.value = saved.number
  taskId.value = id
  question.value = saved.task.originalQuestion
  taskStatus.value = saved.task.status
  answer.value = null; events.value = []; error.value = ''
  feedbackOpen.value = false; feedbackSent.value = false; clarification.reply = ''; clarification.scope = ''
  busy.value = true
  try {
    const task = await api.json(`/agent/tasks/${id}`)
    if (token !== version) return
    taskStatus.value = task.status
    answer.value = null
    if (task.answer) showAnswer(task.answer)
    rememberTurn()
    await loadEvents(id)
  } catch (failure) {
    if (token !== version) return
    if (failure.status === 404) {
      turns.value = turns.value.filter(item => item.task.taskId !== id)
      question.value = ''; taskId.value = ''; answer.value = null; selectedTurn.value = null
    }
    error.value = failure.message
  } finally { if (token === version) busy.value = false }
}
async function loadTask(id) {
  if (!id) return
  openNewConversation()
  const token = version
  taskId.value = id
  busy.value = true
  try {
    const task = await api.json(`/agent/tasks/${id}`)
    if (token !== version) return
    question.value = task.originalQuestion
    taskStatus.value = task.status
    if (task.answer) showAnswer(task.answer)
    else if (task.status !== 'RUNNING') error.value = '当前没有可显示的已核验回答。'
    await loadEvents(id)
  } catch (failure) { if (version === token) error.value = failure.message }
  finally { if (version === token) busy.value = false }
}
async function loadEvents(id) {
  const token = version
  const after = latest.value?.sequence ?? 0
  try {
    const data = await api.json(`/agent/tasks/${id}/events?after=${after}`)
    if (token === version && taskId.value === id) {
      events.value.push(...data.filter(item => item.sequence > (latest.value?.sequence ?? 0)))
    }
  } catch (failure) { if (failure.status !== 404) throw failure }
}
function consumeTarget() {
  if (session.taskTarget) {
    const id = session.taskTarget
    session.taskTarget = null
    loadTask(id)
  }
}
onActivated(consumeTarget)
onActivated(() => {
  if (!conversation.value && !taskId.value) {
    const saved = sessionStorage.getItem(storageKey)
    if (saved) loadConversation(saved)
  }
})
watch(() => session.taskTarget, consumeTarget)
onBeforeUnmount(() => request?.abort())

async function clarify() {
  if (busy.value || (!clarification.scope && !clarification.reply.trim())) return
  busy.value = true; error.value = ''; panel.value = 'events'
  const id = taskId.value
  const token = version
  try {
    const result = await api.json(`/agent/tasks/${id}/clarify`, { method: 'POST', key: crypto.randomUUID(), body: {
      expectedVersion: answer.value.stateVersion, reply: clarification.reply.trim() || null, projectKey: clarification.scope || null,
    } })
    if (token !== version) return
    clarification.reply = ''; clarification.scope = ''
    taskStatus.value = result.status
    if (result.answer) showAnswer(result.answer)
    rememberTurn()
    await loadEvents(id)
    if (historyOpen.value) loadHistory()
  } catch (failure) { if (version === token) error.value = failure.message }
  finally { if (version === token) busy.value = false }
}

async function sendFeedback() {
  feedbackBusy.value = true; error.value = ''
  try {
    await api.json(`/agent/tasks/${taskId.value}/feedback`, { method: 'POST', key: crypto.randomUUID(), body: {
      answerVersion: answer.value.stateVersion, category: feedback.category, evidenceId: feedback.evidence || null,
      comment: feedback.comment.trim() || null,
    } })
    feedbackSent.value = true; feedbackOpen.value = false; feedback.comment = ''; feedback.evidence = ''
  } catch (failure) { error.value = failure.message }
  finally { feedbackBusy.value = false }
}
</script>

<template>
  <div class="chat-page">
    <header class="page-heading">
      <div><h1>问答工作台</h1><p>按项目取证，核对可追溯的答案。</p></div>
      <div class="heading-actions">
        <button class="button secondary" type="button" :aria-expanded="historyOpen" @click="toggleHistory"><History :size="17" />会话历史</button>
        <button v-if="conversation" class="button secondary" type="button" :disabled="busy" @click="loadConversation(conversation.id, true)">刷新会话</button>
        <button class="button primary" type="button" :disabled="busy" @click="openNewConversation"><Plus :size="17" />新会话</button>
      </div>
    </header>

    <section v-if="historyOpen" class="surface history-panel">
      <div class="section-head"><h2>我的会话</h2><span v-if="historyLoading" class="muted">加载中…</span></div>
      <p v-if="!history.length && !legacyHistory.length && !historyLoading" class="muted">暂无历史会话</p>
      <div v-else class="history-list">
        <button v-for="item in history" :key="item.id" type="button" class="history-item" :aria-current="item.id === conversation?.id ? 'true' : undefined" :disabled="busy" @click="loadConversation(item.id)">
          <MessageSquareText :size="17" /><span><strong>{{ item.title || '知识问答会话' }}</strong><small>{{ timeLabel(item.updatedAt) }}</small></span>
        </button>
        <button v-for="item in legacyHistory" :key="item.taskId" type="button" class="history-item" :disabled="busy" @click="loadTask(item.taskId)">
          <FileClock :size="17" /><span><strong>{{ item.originalQuestion }}</strong><small>独立问答 · {{ timeLabel(item.createdAt) }}</small></span><StatusBadge :status="item.status" />
        </button>
      </div>
    </section>

    <div class="chat-grid">
      <section class="surface conversation" aria-label="Agent 问答">
        <div class="conversation-top">
          <div class="section-label"><span class="soft-icon"><MessageSquareText :size="18" /></span><h2>知识问答</h2></div>
          <label class="scope-control"><Layers3 :size="17" /><span class="sr-only">检索范围</span>
            <select v-model="input.scope" aria-label="检索范围" :title="input.scope ? projectName(input.scope) : '自动确定范围'" :disabled="busy">
              <option value="">自动确定范围</option><option value="GLOBAL">团队共享</option>
              <option v-for="project in projects" :key="project.projectKey" :value="project.projectKey">{{ project.projectKey }} · {{ projectName(project.projectKey) }}</option>
            </select>
          </label>
        </div>

        <div v-if="!messages.length" class="welcome">
          <div class="welcome-icon" aria-hidden="true"><Sparkles :size="33" :stroke-width="1.6" /></div>
          <h2>想查哪项项目知识？</h2>
          <p>提问后可查看引用与执行过程。范围不明确时，Agent 会先向你确认。</p>
          <div v-if="presets.length" class="prompt-grid">
            <button v-for="preset in presets" :key="preset.title" class="prompt-card" type="button" @click="applyPreset(preset)">
              <span class="prompt-icon"><component :is="preset.ruleKey ? Workflow : preset.multipleProjects ? CircleHelp : BookOpen" :size="18" /></span>
              <span><strong>{{ preset.title }}</strong><small>{{ preset.note }}</small></span>
            </button>
          </div>
        </div>

        <div v-else class="message-area">
          <button v-if="before != null" class="button secondary" type="button" :disabled="busy" @click="loadOlderTurns">加载更早的对话</button>
          <div v-for="message in messages" :key="message.taskId || 'sending'" class="chat-turn">
          <div class="question-row"><span class="question-bubble">{{ message.originalQuestion }}</span></div>
          <div v-if="!message.active" class="answer-row">
            <span class="agent-avatar"><Sparkles :size="19" /></span>
            <div class="answer-content">
              <div class="answer-meta"><strong>知识 Agent</strong><StatusBadge :status="message.answer?.status || message.status" /></div>
              <p v-if="message.answer" class="answer-text">{{ message.answer.answer }}</p>
              <button class="text-button" type="button" :disabled="busy" @click="focusTurn(message.taskId)">查看本轮引用与进度</button>
            </div>
          </div>
          <div v-else class="answer-row">
            <span class="agent-avatar"><Sparkles :size="19" /></span>
            <div class="answer-content">
              <div class="answer-meta"><strong>知识 Agent</strong><StatusBadge v-if="taskStatus" :status="taskStatus" /></div>
              <div v-if="busy && !answer" class="run-progress"><LoaderCircle class="spinner" :size="17" />{{ nodes[latest?.node] || '正在启动任务' }}</div>
              <p v-else-if="answer" class="answer-text"><template v-for="(part, index) in answerParts" :key="index">{{ part.text }}<button
                v-for="source in part.sources || []" :key="source" class="claim-citation" type="button" :aria-label="'查看引用 ' + source"
                @click="panel = 'evidence'">[{{ source }}]</button></template></p>
              <button v-else-if="taskId" class="button secondary" @click="conversation ? focusTurn(taskId) : loadTask(taskId)">重新读取任务</button>
              <p v-if="answer && answer.status !== 'GUIDANCE' && answer.publicationRevision != null" class="metadata result-meta">
                {{ answer.projectKeys?.length ? answer.projectKeys.map(projectName).join('、') : answer.projectKey ? projectName(answer.projectKey) : '共享或待确定范围' }}
                · 修订 R{{ answer.publicationRevision }} · {{ timeLabel(answer.asOf) }}
              </p>

              <form v-if="answer?.status === 'WAITING_CLARIFICATION'" class="inline-form accent-form" @submit.prevent="clarify">
                <label v-if="waitingForScope">所属项目<select v-model="clarification.scope" aria-label="所属项目"><option value="">请选择</option><option value="GLOBAL">团队共享</option><option v-for="item in answer.options" :key="item.projectKey" :value="item.projectKey">{{ projectName(item.projectKey) }}</option></select></label>
                <label>补充信息<input v-model="clarification.reply" maxlength="400" placeholder="输入补充信息" /></label>
                <button class="button primary" :disabled="busy || (!clarification.scope && !clarification.reply.trim())">继续原任务</button>
              </form>
              <div v-else-if="answer?.status === 'WAITING_CONFIRMATION'" class="inline-form accent-form">
                <p>任务已进入所属项目负责人队列。</p><button class="button secondary" type="button" @click="conversation ? focusTurn(taskId) : loadTask(taskId)">刷新任务</button>
              </div>
              <div v-else-if="answer && !answer.projectKeys?.length && !['UNAVAILABLE', 'RUNNING', 'GUIDANCE'].includes(answer.status)" class="answer-actions">
                <button v-if="!feedbackSent" class="text-button" type="button" @click="feedbackOpen = !feedbackOpen"><MessageSquareText :size="16" />提交反馈</button>
                <span v-else class="feedback-ok" role="status">反馈已提交</span>
              </div>
              <form v-if="feedbackOpen" class="inline-form" @submit.prevent="sendFeedback">
                <label>反馈类型<select v-model="feedback.category" aria-label="反馈类型"><option v-for="(name, key) in feedbackCategories" :key="key" :value="key">{{ name }}</option></select></label>
                <label v-if="citations.length">关联引用<select v-model="feedback.evidence" aria-label="关联引用"><option value="">整条回答</option><option v-for="(item, index) in citations" :key="item.evidenceId" :value="item.evidenceId">{{ index + 1 }} · {{ item.title }}</option></select></label>
                <label>说明<textarea v-model="feedback.comment" rows="2" maxlength="1000" /></label>
                <button class="button primary" :disabled="feedbackBusy">发送反馈</button>
              </form>
            </div>
          </div>
          </div>
        </div>

        <div class="composer-wrap">
          <p v-if="error" class="notice danger" role="alert">{{ error }}</p>
          <form class="composer" @submit.prevent="ask">
            <div v-if="advanced" class="composer-settings">
              <label>查询时点<input v-model="input.asOf" placeholder="YYYY-MM-DD 或 ISO 时间" /></label>
              <label>规则键<input v-model="input.ruleKey" placeholder="可选" /></label>
            </div>
            <textarea ref="questionInput" v-model="input.question" aria-label="输入问题" :placeholder="conversation ? '继续问，或输入一个新问题…' : '输入你想核对的项目问题…'" rows="2" maxlength="500"
              @keydown.enter.exact="onQuestionEnter" />
            <div class="composer-controls">
              <button class="text-button settings-button" type="button" aria-label="查询设置" :aria-expanded="advanced" @click="advanced = !advanced"><SlidersHorizontal :size="17" />查询设置</button>
              <div class="composer-submit"><span class="metadata">{{ input.question.length }}/500</span><button class="send-button" type="submit" aria-label="发送问题" :disabled="busy || !input.question.trim()"><Send :size="18" :stroke-width="2.2" /></button></div>
            </div>
          </form>
          <p class="composer-note"><BookOpen :size="14" />以已发布的知识版本和可访问证据为依据</p>
        </div>
      </section>

      <aside class="surface evidence-panel" aria-label="证据与执行">
        <div class="evidence-head"><span class="soft-icon"><BookOpen :size="18" /></span><div><h2>证据与执行</h2><p>查看依据和任务进度</p></div></div>
        <div class="panel-tabs">
          <button type="button" :class="{ selected: panel === 'evidence' }" @click="panel = 'evidence'">引用证据 <span>{{ citations.length }}</span></button>
          <button type="button" :class="{ selected: panel === 'events' }" @click="panel = 'events'">执行记录 <span>{{ events.length }}</span></button>
        </div>
        <EvidenceList v-if="panel === 'evidence'" :items="citations" />
        <div v-else-if="!events.length" class="empty-panel small"><Workflow :size="25" /><p>暂无执行记录</p></div>
        <ol v-else class="timeline">
          <li v-for="event in events" :key="event.sequence"><span class="timeline-dot"></span><div><strong>{{ nodes[event.node] || event.node }}</strong><small>{{ label(event.outcome) }}<template v-if="event.elapsedMs"> · {{ event.elapsedMs }} ms</template></small></div></li>
        </ol>
        <div v-if="taskId" class="task-id" :title="taskId"><Clock3 :size="15" />任务 {{ taskId.slice(0, 8) }}</div>
      </aside>
    </div>
  </div>
</template>
