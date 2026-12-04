export const states = {
  ANSWERED: '有据回答', PARTIAL: '部分有据', INSUFFICIENT: '证据不足', CONFLICT: '规则冲突',
  WAITING_CLARIFICATION: '待澄清', WAITING_CONFIRMATION: '待确认', UNAVAILABLE: '暂不可用', GUIDANCE: '使用引导',
  CONVERSATION: '日常交互', PROJECT_OVERVIEW: '项目概况', PROJECT_PROGRESS: '项目进展',
  CONVERSATION_CONTEXT_INHERITED: '从上一轮确定查询对象', CONVERSATION_CONTEXT_NEEDED: '需要补充查询对象',
  GROUNDED_SUMMARY: '依据已选证据归纳', VERIFIED_EXCERPTS: '展示已核验片段',
  RUNNING: '执行中', COMPLETED: '已完成', NEEDS_INPUT: '需补充信息', PENDING: '待审核',
  APPROVED: '已批准', REJECTED: '已驳回', DRAFT: '草稿', ARCHIVED: '已归档', SUPERSEDED: '已替代',
  ACTIVE: '生效中', READY: '索引就绪', STAGING: '待上传', UPLOADED: '待解析', PROCESSING: '解析索引中',
  FAILED: '失败', ERROR: '执行异常', PASSED: '通过', QUEUED: '排队中', OPEN: '待处理', RESOLVED: '已处理',
  REVIEW: '待归属确认', CONFIRMING: '正在生成草稿', FILED: '已归入知识库',
}

export const documentAuthorities = { APPROVED_REFERENCE: '参考资料', OFFICIAL_POLICY: '正式规则', MEETING_NOTE: '会议记录', CHAT_LOG: '协作记录' }
export const documentRoles = { REFERENCE: '参考', PLAN: '计划', PROPOSAL: '建议', OBSERVATION: '观察', RELEASE: '发布记录' }
export const documentExtensions = '.pdf,.doc,.docx,.md,.txt,.png,.jpg,.jpeg'

export const feedbackCategories = {
  CORRECT: '回答正确', INCOMPLETE: '回答不完整', WRONG_PROJECT: '项目识别错误',
  WRONG_CITATION: '引用错误', STALE_KNOWLEDGE: '知识过期', OTHER: '其他问题',
}

export const nodes = {
  entry: '启动任务', resolve_context: '理解问题与核对范围', clarify: '等待澄清', resume_context: '恢复原任务',
  retrieve: '检索可用知识', evaluate_evidence: '评估证据', generate_answer: '选择回答证据', present_answer: '组织有据回答',
  validate_citation: '复核引用', request_confirmation: '转交负责人', checkpoint: '保存检查点',
  expand_query: '补充检索', repair_draft: '修正引用', input_accepted: '接收补充信息', complete: '完成执行',
  compare: '汇总项目取证', comparison_branch: '项目分支取证', execution_recovered: '恢复中断的执行',
  lookup_record: '按编号找原始记录', calculate_duration: '核对原始时间并计算',
}

export const label = value => states[value] || value || '—'
export const tone = state => ({
  ANSWERED: 'success', PASSED: 'success', COMPLETED: 'success', READY: 'success', ACTIVE: 'success',
  WAITING_CLARIFICATION: 'warning', WAITING_CONFIRMATION: 'warning', PARTIAL: 'warning', PENDING: 'warning', REVIEW: 'warning',
  FAILED: 'danger', ERROR: 'danger', UNAVAILABLE: 'danger', CONFLICT: 'danger',
  RUNNING: 'accent', PROCESSING: 'accent', QUEUED: 'accent', CONFIRMING: 'accent', FILED: 'success',
})[state] || 'neutral'
export const timeLabel = input => input ? new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'short', hour12: false,
}).format(new Date(input)) : '—'
export const locationLabel = anchor => {
  if (!anchor) return '原文件'
  if (anchor.extraction === 'OCR') {
    const region = anchor.region
    const area = region ? ` · 区域 (${region.x}, ${region.y}) ${region.width}×${region.height} 像素` : ''
    const confidence = Number.isFinite(anchor.confidence) ? ` · 识别置信度 ${Math.round(anchor.confidence)}%` : ''
    return `${anchor.pageNumber ? `第 ${anchor.pageNumber} 页` : '原图'} · OCR${area}${confidence}`
  }
  if (anchor.pageNumber) return `第 ${anchor.pageNumber} 页`
  if (anchor.paragraphNumber) return `第 ${anchor.paragraphNumber} 段`
  const section = anchor.section ? `${anchor.section} · ` : ''
  if (anchor.lineStart === anchor.lineEnd && anchor.lineStart) return `${section}第 ${anchor.lineStart} 行`
  if (anchor.lineStart) return `${section}第 ${anchor.lineStart}–${anchor.lineEnd} 行`
  return anchor.section || '原文件'
}
export const checkedLink = raw => {
  try {
    const link = new URL(raw)
    return link.protocol === 'https:' && !link.username && !link.password ? link.href : null
  } catch { return null }
}
