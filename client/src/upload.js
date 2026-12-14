import { CHUNK_SIZE, MAX_CHUNKS } from './hash.js'

const MAX_ATTEMPTS = 3
const CONCURRENCY = 3

export function validateFile(file) {
  if (!file?.size) throw new Error('请选择一个非空文件。')
  if (file.size > CHUNK_SIZE * MAX_CHUNKS) throw new Error('单个文件最大为 2,050 MiB。')
}

async function request(path, body, signal) {
  const isForm = body instanceof FormData
  const response = await fetch('/api/upload/' + path, {
    method: 'POST',
    headers: isForm ? undefined : { 'Content-Type': 'application/json' },
    body: isForm ? body : JSON.stringify(body),
    signal,
  })
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}))
    const error = new Error(detail.message || '服务请求失败（HTTP ' + response.status + '）')
    error.status = response.status
    throw error
  }
  if (path !== 'chunk') return response.json()
}

export async function importVideoLink(url, signal) {
  const result = await request('import', { url }, signal)
  if (result.status !== 'COMPLETED' || result.mediaId == null) {
    throw new Error('未收到导入结果，请刷新最近上传列表。')
  }
  return result.mediaId
}

function waitForRetry(ms, signal) {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const abort = () => {
      clearTimeout(timer)
      reject(signal.reason)
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', abort)
      resolve()
    }, ms)
    signal.addEventListener('abort', abort, { once: true })
  })
}

async function withRetry(action, signal, additionalStatus) {
  for (let attempt = 1; ; attempt++) {
    signal.throwIfAborted()
    try {
      return await action()
    } catch (error) {
      signal.throwIfAborted()
      const transient = error instanceof TypeError || (additionalStatus != null && error.status === additionalStatus) ||
        error.status === 408 ||
        error.status === 429 || error.status >= 500
      if (!transient || attempt >= MAX_ATTEMPTS) throw error
      await waitForRetry(300 * 2 ** (attempt - 1), signal)
    }
  }
}

export async function uploadFile(file, { identifier, chunkDigests }, signal, publish) {
  const totalChunks = Math.ceil(file.size / CHUNK_SIZE)
  publish({ phase: 'checking' })
  const check = await withRetry(() => request('check', {
    identifier, filename: file.name, totalSize: file.size, totalChunks,
  }, signal), signal)
  signal.throwIfAborted()
  if (check.status === 'COMPLETED') {
    publish({ phase: 'done', instant: true, bytes: file.size, completed: totalChunks, mediaId: check.mediaId })
    return
  }
  if (!['NEW', 'UPLOADING'].includes(check.status) || !Array.isArray(check.uploadedChunks)) {
    throw new Error('服务返回的上传进度无效，请重试。')
  }

  const acknowledged = new Set(check.uploadedChunks)
  let bytes = 0
  let completed = 0
  const pending = []
  for (let index = 0; index < totalChunks; index++) {
    if (acknowledged.has(index)) {
      bytes += Math.min(CHUNK_SIZE, file.size - index * CHUNK_SIZE)
      completed++
    } else {
      pending.push(index)
    }
  }
  publish({ phase: 'uploading', bytes, completed, resumed: completed })
  const group = new AbortController()
  const abortGroup = () => group.abort(signal.reason)
  signal.addEventListener('abort', abortGroup, { once: true })
  let cursor = 0
  async function sendParts() {
    while (cursor < pending.length) {
      group.signal.throwIfAborted()
      const index = pending[cursor++]
      const part = file.slice(index * CHUNK_SIZE, (index + 1) * CHUNK_SIZE)
      const form = new FormData()
      form.set('identifier', identifier)
      form.set('chunkNumber', String(index))
      form.set('chunkMd5', chunkDigests[index])
      form.set('file', part, 'part-' + index)
      await withRetry(() => request('chunk', form, group.signal), group.signal, 422)
      group.signal.throwIfAborted()
      bytes += part.size
      completed++
      publish({ bytes, completed })
    }
  }
  try {
    await Promise.all(Array.from({ length: Math.min(CONCURRENCY, pending.length) }, sendParts))
  } catch (error) {
    group.abort()
    throw error
  } finally {
    signal.removeEventListener('abort', abortGroup)
  }

  signal.throwIfAborted()
  publish({ phase: 'merging' })
  const result = await withRetry(() => request('merge', { identifier }, signal), signal, 423)
  signal.throwIfAborted()
  if (result.status !== 'COMPLETED' || result.mediaId == null) throw new Error('合并结果尚未确认，请继续上传以复查状态。')
  publish({ phase: 'done', instant: false, mediaId: result.mediaId })
}
