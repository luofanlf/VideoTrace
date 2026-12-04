function pause(signal) {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const cancel = () => {
      clearTimeout(timer)
      reject(signal.reason)
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', cancel)
      resolve()
    }, 1500)
    signal.addEventListener('abort', cancel, { once: true })
  })
}

async function readTask(url, method, signal) {
  const response = await fetch(url, { method, signal, cache: 'no-store' })
  signal.throwIfAborted()
  if (response.status === 204) return null
  if (!response.ok) {
    const body = await response.json().catch(() => ({}))
    if (response.status === 429) {
      throw new Error('新任务提交过于频繁，请稍后重新查询并提交。')
    }
    const error = new Error(body?.message || (response.status === 410 ? '原片和解析结果已到期，请补传原片。'
      : '无法获取解析任务（HTTP ' + response.status + '）。'))
    error.status = response.status
    throw error
  }
  const task = await response.json()
  signal.throwIfAborted()
  if (!task?.taskId || !['QUEUED', 'RUNNING', 'FAILED', 'SUCCEEDED'].includes(task.status)) {
    throw new Error('服务返回的解析任务无效，请重新查询。')
  }
  return task
}

export async function observeParse(mediaId, submit, signal, publish) {
  const task = await readTask('/api/media/' + mediaId + '/parse', submit ? 'POST' : 'GET', signal)
  signal.throwIfAborted()
  if (task === null) {
    if (submit) throw new Error('服务未返回任务编号，请重新查询。')
    publish(null)
    return
  }
  await observeTask(task, submit, signal, publish)
}

export async function resumeParse(taskId, signal, publish) {
  const receipt = await readTask('/api/parse-tasks/' + taskId + '/resume', 'POST', signal)
  if (receipt?.taskId !== taskId) throw new Error('服务未返回原解析任务，请重新查询。')
  await observeTask(receipt, true, signal, publish)
}

async function observeTask(task, receiptOnly, signal, publish) {
  const statusUrl = '/api/parse-tasks/' + task.taskId
  if (receiptOnly) task = await readTask(statusUrl, 'GET', signal)
  while (task) {
    signal.throwIfAborted()
    if (task.status === 'SUCCEEDED' && (!Array.isArray(task.timeline?.frames) || !Array.isArray(task.timeline?.segments))) {
      throw new Error('解析结果缺少时间轴，请重新查询。')
    }
    publish(task)
    if (task.status === 'FAILED' || task.status === 'SUCCEEDED') return
    await pause(signal)
    task = await readTask(statusUrl, 'GET', signal)
  }
  throw new Error('解析任务暂时无法读取，请重新查询。')
}

export async function readParseConfig(signal) {
  const response = await fetch('/api/parse-config', { method: 'GET', signal, cache: 'no-store' })
  if (!response.ok) throw new Error('暂时无法查询解析服务的配置，请重新查询。')
  const config = await response.json()
  signal.throwIfAborted()
  if (!['deepseek', 'mock'].includes(config?.provider) || typeof config.configured !== 'boolean') {
    throw new Error('解析服务配置无效，请重新查询。')
  }
  return config
}

export function displayTime(seconds) {
  const milliseconds = Math.round(Math.max(0, seconds) * 1000)
  const wholeSeconds = Math.floor(milliseconds / 1000)
  const hours = Math.floor(wholeSeconds / 3600)
  const minutes = Math.floor(wholeSeconds / 60) % 60
  const clock = [String(minutes).padStart(2, '0'), String(wholeSeconds % 60).padStart(2, '0')]
  if (hours > 0) clock.unshift(String(hours))
  return clock.join(':') + '.' + String(milliseconds % 1000).padStart(3, '0')
}

export async function readReportChapters(taskId, index, signal) {
  const path = '/api/parse-tasks/' + taskId + '/chapters' + (index === null ? '' : '/' + index)
  const res = await fetch(path, { signal })
  if (!res.ok) throw new Error('章节读取失败（HTTP ' + res.status + '）')
  return res.json()
}

export function timelineEvents(timeline) {
  if (timeline.context) {
    return timeline.context.evidence.map(item => {
      const common = { key: item.id, evidenceId: item.id, time: item.startSeconds }
      if (item.source === 'FRAME') {
        return { ...common, type: 'frame', url: timeline.frames[item.frameIndex].url }
      }
      if (item.source === 'OCR') return { ...common, type: 'ocr', text: item.text }
      return { ...common, type: 'segment', end: item.endSeconds, text: item.text }
    })
  }
  const frames = timeline.frames.map((frame, index) => ({
    key: 'frame-' + index, time: frame.timeSeconds, url: frame.url, type: 'frame',
  }))
  const segments = timeline.segments.map((segment, index) => ({
    key: 'segment-' + index, time: segment.startSeconds, end: segment.endSeconds, text: segment.text, type: 'segment',
  }))
  return frames.concat(segments).sort((first, second) => first.time - second.time)
}

export function evidenceAt(events, { evidenceId, startSeconds, endSeconds }) {
  if (evidenceId) return events.find(item => item.evidenceId === evidenceId)
  // A transcript and an image can start at the same instant. An interval that matches
  // a speech segment should lead to the words; a point citation should lead to the image.
  const exact = events.find(item =>
    item.time === startSeconds && (item.end ?? item.time) === endSeconds)
  return exact ?? events.find(item => item.time === startSeconds)
    ?? events.find(item => item.time < startSeconds && item.end > startSeconds)
    ?? events.find(item => item.time >= startSeconds && item.time <= endSeconds)
}

function validId(value) {
  return Number.isSafeInteger(value) && value > 0
}

function validCitations(value) {
  return Array.isArray(value) && value.every(citation =>
    Number.isSafeInteger(citation?.seq) && Number.isFinite(citation.startSeconds) &&
    Number.isFinite(citation.endSeconds) && citation.endSeconds >= citation.startSeconds &&
    (citation.frameUrl == null || typeof citation.frameUrl === 'string'))
}

function validSession(session) {
  return validId(session?.conversationId) && typeof session.title === 'string' &&
    typeof session.updatedAt === 'string'
}

export async function readSessions(taskId, signal) {
  const response = await fetch('/api/parse-tasks/' + taskId + '/conversations', {
    method: 'GET', cache: 'no-store', signal,
  })
  signal.throwIfAborted()
  if (response.status === 404) return null
  if (!response.ok) throw new Error('会话列表读取失败（HTTP ' + response.status + '）。')
  const sessions = await response.json()
  signal.throwIfAborted()
  if (!Array.isArray(sessions) || !sessions.every(validSession)) throw new Error('会话列表格式无效。')
  return sessions
}

export async function createSession(taskId, signal) {
  const response = await fetch('/api/parse-tasks/' + taskId + '/conversations', {
    method: 'POST', cache: 'no-store', signal,
  })
  if (!response.ok) throw new Error('新对话创建失败（HTTP ' + response.status + '）。')
  const session = await response.json()
  signal.throwIfAborted()
  if (!validSession(session)) throw new Error('会话格式无效，请重新读取问答记录。')
  return session
}

export async function readConversation(taskId, signal, conversationId = null) {
  const path = conversationId == null ? '/conversation' : '/conversations/' + conversationId
  const response = await fetch('/api/parse-tasks/' + taskId + path, {
    method: 'GET', cache: 'no-store', signal,
  })
  signal.throwIfAborted()
  // Older servers have no conversation endpoint. The original /ask still works.
  if (conversationId == null && (response.status === 204 || response.status === 404)) return null
  if (!response.ok) {
    const error = new Error('问答记录读取失败（HTTP ' + response.status + '）。')
    error.status = response.status
    throw error
  }
  const result = await response.json()
  signal.throwIfAborted()
  if (!validId(result?.conversationId) || (conversationId != null && result.conversationId !== conversationId) ||
      !Array.isArray(result.messages) ||
      !result.messages.every(message => message && validId(message.id) && validId(message.turnNo) &&
        ['USER', 'ASSISTANT'].includes(message.role) && typeof message.content === 'string' &&
        (message.citations == null || validCitations(message.citations)))) {
    throw new Error('问答记录格式无效。')
  }
  return result
}

export async function askTask(taskId, question, signal, conversationId = null) {
  const body = { question: question.trim() }
  if (conversationId != null) body.conversationId = conversationId
  const response = await fetch('/api/parse-tasks/' + taskId + '/ask', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body), signal,
  })
  if (!response.ok) {
    const body = await response.json().catch(() => ({}))
    const fallback = { 409: '任务尚未就绪。', 429: '提问过于频繁，请稍后重试。', 503: '问答模型暂不可用。' }
    const error = new Error(body.message || fallback[response.status] || '提问失败，请重试。')
    error.status = response.status
    throw error
  }
  const result = await response.json()
  signal.throwIfAborted()
  if (typeof result?.answer !== 'string' || !validCitations(result.citations) ||
      (result.conversationId != null && !validId(result.conversationId))) {
    throw new Error('回答格式无效，请重新提问。')
  }
  if (conversationId != null && result.conversationId != null && result.conversationId !== conversationId) {
    const error = new Error('会话已变更，请检查记录后重新提问。')
    error.status = 409
    throw error
  }
  return result
}

export async function readIndexStatus(taskId, retry, signal) {
  const response = await fetch('/api/parse-tasks/' + taskId + (retry ? '/reindex' : '/index'), {
    method: retry ? 'POST' : 'GET', cache: 'no-store', signal,
  })
  if (!response.ok) throw new Error('无法' + (retry ? '重新建立' : '查询') + '索引，请重试。')
  // A rebuild receipt may be empty; the next status read reports actual progress.
  if (retry) return 'PENDING'
  const result = await response.json()
  signal.throwIfAborted()
  if (!['PENDING', 'BUILDING', 'FAILED', 'READY', 'MISSING'].includes(result.status)) throw new Error('索引状态无效。')
  return result.status
}
