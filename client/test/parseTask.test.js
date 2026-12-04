import assert from 'node:assert/strict'
import test from 'node:test'
import { askTask, readConversation, readIndexStatus, displayTime, evidenceAt, observeParse, readParseConfig, readReportChapters, resumeParse, timelineEvents } from '../src/parseTask.js'

const timeline = {
  durationSeconds: 5, hasAudio: true, transcriptSource: '模拟',
  frames: [{ timeSeconds: 0, url: '/frames/0' }, { timeSeconds: 2.5, url: '/frames/1' }],
  segments: [{ startSeconds: 0, endSeconds: 5, text: '测试片段' }],
}
const done = { taskId: 17, status: 'SUCCEEDED', timeline }
const ok = body => Response.json(body)

test('chapter detail keeps zero-based indices distinct from the directory and can retry a failed read', async t => {
  const signal = new AbortController().signal
  const paths = []
  const headings = [{ index: 0, title: '开头' }, { index: 1, title: '尾章' }]
  const detail = { ...headings[1], summary: '尾章摘要', sections: [] }
  const replies = [ok(headings), ok(headings[0]), new Response(null, { status: 503 }), ok(detail)]
  t.mock.method(globalThis, 'fetch', (path, options) => {
    assert.equal(options.signal, signal)
    paths.push(path)
    return replies.shift()
  })
  assert.deepEqual(await readReportChapters(17, null, signal), headings)
  assert.deepEqual(await readReportChapters(17, 0, signal), headings[0])
  await assert.rejects(readReportChapters(17, 1, signal), /503/)
  assert.deepEqual(await readReportChapters(17, 1, signal), detail)
  assert.deepEqual(paths, ['', '/0', '/1', '/1'].map(suffix => '/api/parse-tasks/17/chapters' + suffix))
})

function mockRequests(t, replies) {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    calls.push(options.method + ' ' + path)
    assert.ok(replies.length, 'unexpected request')
    return replies.shift()
  })
  return calls
}

test('selecting a completed upload looks for a parse task without creating one', async t => {
  const calls = mockRequests(t, [new Response(null, { status: 204 }), ok(done)])
  const observed = []
  for (const id of [1, 2]) {
    await observeParse(id, false, new AbortController().signal, task => observed.push(task))
  }
  assert.deepEqual(calls, ['GET /api/media/1/parse', 'GET /api/media/2/parse'])
  assert.deepEqual(observed, [null, done])
})

test('a submission receipt leads to the persisted task and polling stops on completion', async t => {
  const calls = mockRequests(t, [ok({ taskId: 17, status: 'QUEUED' }), ok({ taskId: 17, status: 'RUNNING' }), ok(done)])
  const observed = []
  await observeParse(4, true, new AbortController().signal, task => observed.push(task.status))
  assert.deepEqual(observed, ['RUNNING', 'SUCCEEDED'])
  assert.deepEqual(calls, ['POST /api/media/4/parse', 'GET /api/parse-tasks/17', 'GET /api/parse-tasks/17'])
})

test('a failed task stops polling and preserves the processing error', async t => {
  const failed = { taskId: 5, status: 'FAILED', error: '文件中没有视频轨' }
  const calls = mockRequests(t, [ok(failed)])
  const observed = []
  await observeParse(4, false, new AbortController().signal, task => observed.push(task))
  assert.deepEqual(observed, [failed])
  assert.equal(calls.length, 1)
})

test('a recoverable failure stays terminal on lookup and resumes the same task only on request', async t => {
  const failed = { taskId: 17, status: 'FAILED', retryable: true, error: '旧 OCR 响应格式' }
  const calls = mockRequests(t, [ok(failed), ok({ taskId: 17, status: 'QUEUED' }), ok(done)])
  const observed = []
  const signal = new AbortController().signal
  const publish = task => observed.push(task)
  await observeParse(4, false, signal, publish)
  assert.deepEqual(calls, ['GET /api/media/4/parse'])
  await resumeParse(17, signal, publish)
  assert.deepEqual(calls, ['GET /api/media/4/parse', 'POST /api/parse-tasks/17/resume', 'GET /api/parse-tasks/17'])
  assert.deepEqual(observed, [failed, done])
})

test('a rejected submission can be followed by a lookup without an automatic resubmission', async t => {
  const calls = mockRequests(t, [new Response(null, { status: 429 }), new Response(null, { status: 204 })])
  const observed = []
  const load = submit => observeParse(4, submit, new AbortController().signal, task => observed.push(task))
  await assert.rejects(load(true), /提交过于频繁/)
  await load(false)
  assert.deepEqual(observed, [null])
  assert.deepEqual(calls, ['POST /api/media/4/parse', 'GET /api/media/4/parse'])
})

test('leaving an active task aborts its timer and prevents further requests', async t => {
  const controller = new AbortController()
  const calls = mockRequests(t, [ok({ taskId: 17, status: 'QUEUED' })])
  await assert.rejects(observeParse(4, false, controller.signal, () => {
    queueMicrotask(() => controller.abort())
  }), { name: 'AbortError' })
  assert.equal(calls.length, 1)
})

test('a late response for a previous file never publishes to the new timeline', async t => {
  const controller = new AbortController()
  let finish
  t.mock.method(globalThis, 'fetch', () => new Promise(resolve => { finish = resolve }))
  const observed = []
  const pending = observeParse(4, false, controller.signal, task => observed.push(task))
  controller.abort()
  finish(ok(done))
  await assert.rejects(pending, { name: 'AbortError' })
  assert.deepEqual(observed, [])
})

test('timeline interleaves scene frames and mock speech by timestamp, with millisecond labels', () => {
  assert.deepEqual(timelineEvents(timeline).map(entry => entry.key), ['frame-0', 'segment-0', 'frame-1'])
  assert.equal(displayTime(2.5), '00:02.500')
  assert.equal(displayTime(3599.9996), '1:00:00.000')
  assert.equal(timelineEvents({ frames: timeline.frames, segments: [] }).length, 2)
})

test('reports link to the exact OCR text when a frame and speech share its timestamp', () => {
  const context = { evidence: [
    { id: 'F0', source: 'FRAME', startSeconds: 0, endSeconds: 0, frameIndex: 0 },
    { id: 'O0', source: 'OCR', startSeconds: 0, endSeconds: 0, frameIndex: 0, text: '+56K' },
    { id: 'T0', source: 'ASR', startSeconds: 0, endSeconds: 5, text: '测试片段' },
  ] }
  const events = timelineEvents({ ...timeline, context })
  assert.deepEqual(events.map(item => item.type), ['frame', 'ocr', 'segment'])
  assert.equal(events[0].url, '/frames/0')
  assert.equal(evidenceAt(events, { evidenceId: 'O0', startSeconds: 0, endSeconds: 0 }).text, '+56K')
})

test('parse configuration exposes readiness and rejects unknown providers', async t => {
  const ready = { provider: 'deepseek', configured: true }
  const missing = { provider: 'deepseek', configured: false }
  const calls = mockRequests(t, [ok(ready), ok(missing), ok({ provider: 'other', configured: true }), new Response(null, { status: 503 })])
  const signal = new AbortController().signal
  assert.deepEqual(await readParseConfig(signal), ready)
  assert.deepEqual(await readParseConfig(signal), missing)
  await assert.rejects(readParseConfig(signal), /配置无效/)
  await assert.rejects(readParseConfig(signal), /无法查询/)
  assert.deepEqual(calls, Array(4).fill('GET /api/parse-config'))
})

test('report citations distinguish a speech interval from a still captured at its start', () => {
  const events = timelineEvents(timeline)
  const target = (startSeconds, endSeconds) => evidenceAt(events, {startSeconds, endSeconds})?.key
  assert.equal(target(0, 0), 'frame-0')
  assert.equal(target(0, 5), 'segment-0')
  assert.equal(target(1, 2), 'segment-0')
  assert.equal(target(2.5, 2.5), 'frame-1')
  assert.equal(target(10, 15), undefined)
})

test('timeline questions send JSON and retain evidence timestamps', async t => {
  const signal = new AbortController().signal
  const answer = { answer: '营业额增加。[#4]', citations: [{ seq: 4, startSeconds: 120, endSeconds: 150 }] }
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(url, '/api/parse-tasks/9/ask')
    assert.equal(init.method, 'POST')
    assert.equal(init.signal, signal)
    assert.deepEqual(JSON.parse(init.body), { question: '营业额如何变化？' })
    return ok(answer)
  })
  assert.deepEqual(await askTask(9, ' 营业额如何变化？ ', signal), answer)
})

test('timeline questions propagate admission and availability errors', async t => {
  const signal = new AbortController().signal
  const responses = [new Response(null, { status: 409 }), new Response(null, { status: 429 })]
  t.mock.method(globalThis, 'fetch', () => responses.shift())
  await assert.rejects(askTask(9, '问题', signal), { status: 409, message: '任务尚未就绪。' })
  await assert.rejects(askTask(9, '问题', signal), /提问过于频繁/)
})

test('conversation lookup distinguishes missing history from service and protocol errors', async t => {
  const signal = new AbortController().signal
  const history = { conversationId: 4, messages: [
    { id: 10, turnNo: 1, role: 'USER', content: 'Q', citations: null },
    { id: 11, turnNo: 1, role: 'ASSISTANT', content: 'A', citations: [] },
  ] }
  const replies = [ok(history), new Response(null, { status: 204 }), new Response(null, { status: 404 }),
    new Response(null, { status: 503 }), ok({ conversationId: 4, messages: [{}] }),
    ok({ ...history, messages: [{ ...history.messages[1], citations: [null] }] })]
  t.mock.method(globalThis, 'fetch', (url, init) => {
    assert.equal(url, '/api/parse-tasks/9/conversation')
    assert.equal(init.method, 'GET')
    assert.equal(init.cache, 'no-store')
    assert.equal(init.signal, signal)
    return replies.shift()
  })
  assert.deepEqual(await readConversation(9, signal), history)
  assert.equal(await readConversation(9, signal), null)
  assert.equal(await readConversation(9, signal), null)
  await assert.rejects(readConversation(9, signal), /503/)
  await assert.rejects(readConversation(9, signal), /格式无效/)
  await assert.rejects(readConversation(9, signal), /格式无效/)
})

test('follow-up questions bind to the restored conversation', async t => {
  const signal = new AbortController().signal
  const answer = { conversationId: 4, messageId: 8, answer: 'A', citations: [] }
  const replies = [ok(answer), ok({ ...answer, conversationId: 5 })]
  t.mock.method(globalThis, 'fetch', (url, init) => {
    assert.deepEqual(JSON.parse(init.body), { question: 'Q', conversationId: 4 })
    return replies.shift()
  })
  assert.deepEqual(await askTask(9, 'Q', signal, 4), answer)
  await assert.rejects(askTask(9, 'Q', signal, 4), { status: 409 })
})

test('index rebuild is requested once and status polling is read-only', async t => {
  const signal = new AbortController().signal
  const calls = mockRequests(t, [new Response(null, { status: 202 }), ok({ status: 'READY' })])
  assert.equal(await readIndexStatus(9, true, signal), 'PENDING')
  assert.equal(await readIndexStatus(9, false, signal), 'READY')
  assert.deepEqual(calls, ['POST /api/parse-tasks/9/reindex','GET /api/parse-tasks/9/index'])
})
