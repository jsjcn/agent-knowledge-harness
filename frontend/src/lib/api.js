export class ApiError extends Error {
  constructor(message, code, status) {
    super(message)
    this.code = code
    this.status = status
  }
}

const messages = {
  NOT_FOUND: '找不到该记录，或当前账号没有访问权限。',
  FORBIDDEN: '当前账号没有此操作的权限。',
  EMBEDDING_UNAVAILABLE: '向量检索暂不可用，请稍后重试。',
  EXECUTION_FAILED: '执行失败，可以从问答历史查看已保存的步骤。',
}

function problem(value, status) {
  return new ApiError(
    status === 401 ? '用户名或密码不正确。' : messages[value?.code] || value?.detail || `请求失败（${status || '执行错误'}）。`,
    value?.code, status,
  )
}

export function basic(username, password) {
  const bytes = new TextEncoder().encode(`${username}:${password}`)
  return `Basic ${btoa(String.fromCharCode(...bytes))}`
}

function url(path, query) {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query || {})) {
    if (value !== null && value !== undefined && value !== '') params.set(key, value)
  }
  return `/api${path}${params.size ? `?${params}` : ''}`
}

export function createApi(authorization) {
  async function request(path, options = {}) {
    const { method = 'GET', body, query, key, signal, accept = 'application/json' } = options
    const headers = { Authorization: authorization(), Accept: accept }
    if (key) headers['Idempotency-Key'] = key
    let content = body
    if (body !== undefined && !(body instanceof FormData)) {
      headers['Content-Type'] = 'application/json'
      content = JSON.stringify(body)
    }
    let response
    try {
      response = await fetch(url(path, query), { method, headers, body: content, credentials: 'omit', signal })
    } catch (error) {
      if (error.name === 'AbortError') throw error
      throw new ApiError('无法连接后端，请检查服务是否正在运行。', 'NETWORK')
    }
    if (!response.ok) throw problem(await response.json().catch(() => null), response.status)
    return response
  }

  async function json(path, options) {
    const response = await request(path, options)
    return response.status === 204 ? null : response.json()
  }

  async function download(fileUrl, fallbackName) {
    if (!/^\/api\/(documents\/[\w/-]+|intakes\/[\w-]+\/file)$/.test(fileUrl || '')) throw new ApiError('文件地址无效。')
    const response = await request(fileUrl.slice(4), { accept: '*/*' })
    const objectUrl = URL.createObjectURL(await response.blob())
    const link = document.createElement('a')
    link.href = objectUrl
    const disposition = response.headers.get('Content-Disposition') || ''
    const encoded = disposition.match(/filename\*=UTF-8''([^;]+)/i)?.[1]
    try { link.download = encoded ? decodeURIComponent(encoded) : fallbackName || '知识资料' }
    catch { link.download = fallbackName || '知识资料' }
    link.click()
    setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
  }

  async function ask(body, receive, signal) {
    const response = await request('/agent/ask/stream', { method: 'POST', body, accept: 'text/event-stream', signal })
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
    let buffer = ''
    let answer
    try {
      while (true) {
        const { value, done } = await reader.read()
        if (done) break
        buffer += value
        const frames = buffer.split(/\r?\n\r?\n/)
        buffer = frames.pop()
        for (const frame of frames) {
          const lines = frame.split(/\r?\n/)
          const type = lines.find(line => line.startsWith('event:'))?.slice(6).trim()
          const data = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5).trimStart()).join('\n')
          if (!type || !data) continue
          const item = JSON.parse(data)
          if (type === 'problem') throw problem(item)
          if (type === 'answer') answer = item
          receive(type, item)
        }
      }
    } finally {
      await reader.cancel().catch(() => {})
      reader.releaseLock()
    }
    if (!answer) throw new ApiError('实时连接已结束。可以从问答历史恢复已保存的任务。', 'STREAM_CLOSED')
    return answer
  }

  return { json, ask, download }
}
