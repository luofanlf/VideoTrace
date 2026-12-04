const assert = require('node:assert/strict')
const { createHash } = require('node:crypto')
const { readFile } = require('node:fs/promises')
const { createServer } = require('node:http')
const path = require('node:path')

const md5 = bytes => createHash('md5').update(bytes).digest('hex')
const chunkSize = 5 * 1024 * 1024
const legacy = { name: 'legacy.mp4', mimeType: 'video/mp4', buffer: Buffer.alloc(chunkSize + 16, 38) }
const waiting = { name: 'waiting.mp4', mimeType: 'video/mp4', buffer: Buffer.from('unfinished task') }
const timeline = { name: 'timeline.mp4', mimeType: 'video/mp4', buffer: Buffer.from('timeline task') }
const jpeg = Buffer.from('/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAABv/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8APv/Z', 'base64')
const files = [legacy, waiting, timeline]
const identifiers = files.map(file => md5(file.buffer))
const chapters = [
  { index: 0, title: '开头', startSeconds: 0, endSeconds: 6 },
  { index: 1, title: '尾章', startSeconds: 6, endSeconds: 9 },
]
const agentTrace = {
  status: 'SUCCEEDED', iterations: 2, toolCalls: 2, elapsedMs: 1800,
  steps: [
    { index: 0, type: 'PLAN', tool: '', args: {}, summary: '先检索尾段', elapsedMs: 10, promptTokens: 10, completionTokens: 2 },
    { index: 1, type: 'TOOL', tool: 'search', args: { query: '尾段' }, summary: '检索「尾段」命中 1 行（#2）', elapsedMs: 20 },
    { index: 2, type: 'OBSERVE', tool: '', args: {}, summary: '命中 1 行', elapsedMs: 1 },
    { index: 3, type: 'TOOL', tool: 'read_range', args: { startSeconds: 6, endSeconds: 9 }, summary: '阅读 00:00:06–00:00:09 返回 1 行', elapsedMs: 4 },
    { index: 4, type: 'PLAN', tool: '', args: {}, summary: '证据足够', elapsedMs: 10 },
    { index: 5, type: 'FINAL', tool: '', args: {}, summary: '回答完成', elapsedMs: 0 },
  ],
}

function snapshot(id) {
  const frameUrl = '/api/parse-tasks/' + id + '/frames/0'
  const content = {
    durationSeconds: 9, hasAudio: true, chapterCount: 2,
    frames: [{ timeSeconds: 6, url: frameUrl }],
    segments: [{ startSeconds: 6, endSeconds: 9, text: '讲者原话' }],
  }
  if (id === 101) {
    content.report = { summary: '旧报告概览', sections: [] }
    content.context = { evidence: [
      { id: 'F0', source: 'FRAME', startSeconds: 6, endSeconds: 6, frameIndex: 0 },
      { id: 'O0', source: 'OCR', startSeconds: 6, endSeconds: 6, text: '同秒屏幕原文' },
      { id: 'T0', source: 'ASR', startSeconds: 6, endSeconds: 9, text: '讲者原话' },
    ] }
  }
  return { taskId: id, status: 'SUCCEEDED', pipeline: id === 101 ? 'legacy' : 'timeline',
    indexStatus: 'FAILED', timeline: content }
}

async function readBody(req) {
  const chunks = []
  for await (const bytes of req) chunks.push(bytes)
  return Buffer.concat(chunks)
}

async function startFixture(dist) {
  const root = path.resolve(dist)
  await readFile(path.join(root, 'index.html'))
  const calls = []
  const chunkNumbers = []
  const received = new Set()
  const errors = []
  const conversations = new Map()
  let nextConversationId = 1
  let updateNumber = 0
  const nextTimestamp = () => new Date(Date.UTC(2026, 0, 1) + ++updateNumber * 1000).toISOString()
  function createConversation() {
    const conversation = { conversationId: nextConversationId++, title: '新对话', updatedAt: nextTimestamp() }
    conversations.set(conversation.conversationId, { conversation, messages: [] })
    return conversation
  }
  let merged = false
  let submitted = false
  let interruptedChunk = false
  let cancelledPoll = false
  const count = (method, url) => calls.filter(call => call === method + ' ' + url).length

  async function handle(req, res) {
    const url = new URL(req.url, 'http://localhost').pathname
    const send = (status, body) => {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      res.end(JSON.stringify(body))
    }
    if (!url.startsWith('/api/')) {
      if (url === '/favicon.ico') return res.writeHead(204).end()
      const file = path.resolve(root, '.' + (url === '/' ? '/index.html' : url))
      assert.ok(file.startsWith(root + path.sep))
      const mime = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css' }
      const data = await readFile(file)
      res.writeHead(200, { 'Content-Type': mime[path.extname(file)] || 'application/octet-stream' })
      return res.end(data)
    }

    const key = req.method + ' ' + url
    calls.push(key)
    if (key === 'GET /api/media/recent') {
      const statuses = [submitted ? 'SUCCEEDED' : null, 'RUNNING', 'SUCCEEDED']
      return send(200, files.flatMap((file, index) => {
        if (index === 0 && !merged) return []
        return [{ mediaId: index + 1, filename: file.name, totalSize: file.buffer.length,
          createdAt: '2026-01-01T00:00:00Z', status: statuses[index] }]
      }).reverse())
    }
    if (key === 'POST /api/upload/check') {
      const info = JSON.parse(await readBody(req))
      const index = identifiers.indexOf(info.identifier)
      assert.ok(index >= 0, 'worker must send the correct full-file MD5')
      assert.equal(info.totalSize, files[index].buffer.length)
      if (index > 0 || merged) return send(200, { status: 'COMPLETED', mediaId: index + 1 })
      return send(200, { status: received.size ? 'UPLOADING' : 'NEW', uploadedChunks: [...received] })
    }
    if (key === 'POST /api/upload/chunk') {
      const form = await new Response(await readBody(req), { headers: req.headers }).formData()
      const index = Number(form.get('chunkNumber'))
      assert.equal(form.get('identifier'), identifiers[0])
      const bytes = Buffer.from(await form.get('file').arrayBuffer())
      assert.deepEqual(bytes, legacy.buffer.subarray(index * chunkSize, (index + 1) * chunkSize))
      assert.equal(form.get('chunkMd5'), md5(bytes))
      chunkNumbers.push(index)
      if (index === 1 && !interruptedChunk) {
        // Leave this part unacknowledged until the user pauses the live request.
        res.on('close', () => { interruptedChunk = true })
        return
      }
      received.add(index)
      return send(204)
    }
    if (key === 'POST /api/upload/merge') {
      assert.deepEqual([...received].sort(), [0, 1])
      assert.equal(JSON.parse(await readBody(req)).identifier, identifiers[0])
      merged = true
      return send(200, { status: 'COMPLETED', mediaId: 1 })
    }
    if (key === 'GET /api/parse-config') return send(200, { provider: 'deepseek', configured: true, pipeline: 'legacy' })
    if (key === 'GET /api/media/1/parse') return submitted ? send(200, snapshot(101)) : send(204)
    if (key === 'POST /api/media/1/parse') {
      submitted = true
      return send(202, { taskId: 101, status: 'QUEUED' })
    }
    if (key === 'GET /api/parse-tasks/101') return send(200, snapshot(101))
    if (key === 'GET /api/media/2/parse') return send(200, { taskId: 102, status: 'RUNNING' })
    if (key === 'GET /api/parse-tasks/102') {
      res.on('close', () => { cancelledPoll = true })
      return
    }
    if (key === 'GET /api/media/3/parse') return send(200, snapshot(103))
    if (['GET /api/parse-tasks/101/chapters', 'GET /api/parse-tasks/103/chapters'].includes(key)) return send(200, chapters)
    if (key === 'GET /api/parse-tasks/101/chapters/1') {
      if (count(req.method, url) === 1) return send(503)
      return send(200, { ...chapters[1], summary: '尾章说明', sections: [
        { text: '屏幕依据', startSeconds: 6, endSeconds: 6, evidenceId: 'O0' },
      ] })
    }
    if (key === 'GET /api/parse-tasks/103/conversations') {
      const summaries = [...conversations.values()].map(({ conversation }) => conversation)
      return send(200, summaries.sort((a, b) => b.updatedAt.localeCompare(a.updatedAt)))
    }
    if (key === 'POST /api/parse-tasks/103/conversations') return send(200, createConversation())
    const history = /^\/api\/parse-tasks\/103\/conversations\/(\d+)$/.exec(url)
    if (req.method === 'GET' && history) {
      const conversationId = Number(history[1])
      const record = conversations.get(conversationId)
      return record ? send(200, { conversationId, messages: record.messages }) : send(404)
    }
    if (key === 'GET /api/parse-tasks/103/conversation') {
      const record = conversations.values().next().value
      return record
        ? send(200, { conversationId: record.conversation.conversationId, messages: record.messages.slice(-4) })
        : send(204)
    }
    if (key === 'POST /api/parse-tasks/103/ask') {
      const { question, conversationId } = JSON.parse(await readBody(req))
      const { conversation, messages } = conversations.get(conversationId)
      const turnNo = messages.length / 2 + 1
      const answer = question === '00:07 讲了什么？' ? '引用来自尾段' : '视频回答 · ' + question
      const citations = [
        { seq: 2, startSeconds: 6, endSeconds: 9, frameUrl: '/api/parse-tasks/103/frames/0' },
      ]
      messages.push({ id: turnNo * 2 - 1, turnNo, role: 'USER', content: question, citations: [] },
        { id: turnNo * 2, turnNo, role: 'ASSISTANT', content: answer, citations, agent: agentTrace })
      if (turnNo === 1) conversation.title = question
      conversation.updatedAt = nextTimestamp()
      return send(200, { conversationId, messageId: messages.at(-1).id, answer, citations, agent: agentTrace })
    }
    if (key === 'POST /api/parse-tasks/103/reindex') return send(202)
    if (key === 'GET /api/parse-tasks/103/index') return send(200, { status: 'READY' })
    if (['GET /api/parse-tasks/101/frames/0', 'GET /api/parse-tasks/103/frames/0'].includes(key)) {
      return res.writeHead(200, { 'Content-Type': 'image/jpeg' }).end(jpeg)
    }
    throw new Error('Unexpected API call: ' + key)
  }

  const server = createServer((req, res) => {
    handle(req, res).catch(error => {
      errors.push(error.message)
      res.writeHead(500).end(error.message)
    })
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  return { url: 'http://127.0.0.1:' + server.address().port, count, calls, chunkNumbers, errors,
    interruptedChunk: () => interruptedChunk, cancelledPoll: () => cancelledPoll,
    close: () => new Promise(resolve => {
      server.close(resolve)
      server.closeAllConnections()
    }) }
}

module.exports = { startFixture, legacy, waiting, timeline }
