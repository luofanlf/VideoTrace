// npm run test:browser (install a browser once with npx playwright install chromium).
// Set CHROMIUM_EXECUTABLE to use a specific Chrome/Chromium binary.
const assert = require('node:assert/strict')
const path = require('node:path')
const test = require('node:test')
const { chromium } = require('playwright')
const { expect } = require('playwright/test')
const { startFixture, legacy, waiting, timeline } = require('./browser-fixture.cjs')

async function launchBrowser() {
  if (process.env.CHROMIUM_EXECUTABLE) return chromium.launch({ executablePath: process.env.CHROMIUM_EXECUTABLE })
  try {
    return await chromium.launch()
  } catch (error) {
    if (!error.message.includes("Executable doesn't exist")) throw error
    return chromium.launch({ channel: 'chrome' })
  }
}

async function startPartialUpload(page, api) {
  await page.locator('input[type=file]').setInputFiles(legacy)
  await expect(page.getByText('1 / 2', { exact: true })).toBeVisible()
  await expect.poll(() => api.chunkNumbers.includes(1)).toBe(true)
}

async function uploadAndResume(page, api) {
  await startPartialUpload(page, api)
  await page.getByRole('button', { name: '暂停', exact: true }).click()
  await expect(page.getByText('已暂停', { exact: true })).toBeVisible()
  await expect.poll(api.interruptedChunk).toBe(true)
  assert.equal(api.count('POST', '/api/upload/merge'), 0)

  await page.getByRole('button', { name: '继续上传', exact: true }).click()
  await expect(page.getByRole('button', { name: '开始解析' })).toBeEnabled()
  assert.deepEqual([...api.chunkNumbers].sort(), [0, 1, 1])
  assert.equal(api.count('POST', '/api/upload/check'), 2)
  assert.equal(api.count('POST', '/api/upload/merge'), 1)
  assert.ok(api.count('GET', '/api/media/1/parse') >= 1)
  assert.equal(api.count('POST', '/api/media/1/parse'), 0)
}

async function verifyLegacyReport(page, api) {
  await page.getByRole('button', { name: '开始解析' }).click()
  await expect(page.getByText('旧报告概览')).toBeVisible()
  const last = page.locator('details').filter({ hasText: '尾章' })
  await expect(last.locator('summary')).toBeVisible()
  assert.equal(api.count('GET', '/api/parse-tasks/101/chapters/1'), 0)
  await last.locator('summary').click()
  await expect(last.getByRole('alert')).toContainText('503')
  await last.getByRole('button', { name: '重试' }).click()
  await expect(last.getByText('尾章说明')).toBeVisible()
  await last.locator('summary').click()
  await expect(last.getByText('尾章说明')).toBeHidden()
  await last.locator('summary').click()
  await expect(last.getByText('尾章说明')).toBeVisible()
  await last.getByRole('link').click()
  await expect(page.locator(':target')).toContainText('同秒屏幕原文')
  assert.equal(api.count('GET', '/api/parse-tasks/101/chapters/0'), 0)
  assert.equal(api.count('GET', '/api/parse-tasks/101/chapters/1'), 2)

  await page.reload()
  await page.locator('input[type=file]').setInputFiles(legacy)
  await expect(page.getByText('内容已存在，秒传完成')).toBeVisible()
  await expect(page.getByText('旧报告概览')).toBeVisible()
  assert.equal(api.count('GET', '/api/parse-tasks/101/chapters/1'), 2)
  assert.equal(api.chunkNumbers.length, 3)
  assert.equal(api.count('POST', '/api/upload/merge'), 1)
  assert.equal(api.count('POST', '/api/media/1/parse'), 1)
}

async function verifyTimeline(page, api) {
  const picker = page.locator('input[type=file]')
  await picker.setInputFiles(waiting)
  await expect(page.getByText(/正在解析视频.*102/)).toBeVisible()
  await expect.poll(() => api.count('GET', '/api/parse-tasks/102')).toBe(1)
  await picker.setInputFiles(timeline)
  await expect.poll(api.cancelledPoll).toBe(true)
  const ask = page.getByRole('region', { name: '视频问答' })
  await expect(page.getByRole('heading', { name: '视频大纲' })).toBeVisible()
  await expect(ask).toContainText('仍可按时间或关键词提问')
  await ask.getByRole('textbox').fill('00:07 讲了什么？')
  await ask.getByRole('button', { name: '提问', exact: true }).click()
  await expect(ask.getByText('引用来自尾段')).toBeVisible()
  await ask.getByRole('link', { name: /00:06\.000.*00:09\.000/ }).click()
  await expect(page.locator(':target')).toContainText('00:06.000')

  const popup = page.waitForEvent('popup')
  await ask.getByRole('link', { name: '查看画面' }).click()
  const frame = await popup
  try {
    await expect(frame).toHaveURL(api.url + '/api/parse-tasks/103/frames/0')
    await expect.poll(() => frame.locator('img').evaluate(img => img.naturalWidth)).toBe(1)
  } finally {
    await frame.close()
  }
  await ask.getByRole('button', { name: '重建索引' }).click()
  await expect(ask).toContainText('正在建立向量索引')
  await expect(ask.getByText(/正在建立向量索引/)).toHaveCount(0, { timeout: 8000 })
  assert.equal(api.count('POST', '/api/parse-tasks/103/reindex'), 1)
  assert.ok(api.count('GET', '/api/parse-tasks/103/index') >= 1)
  assert.equal(api.count('GET', '/api/parse-tasks/102'), 1)
  assert.equal(api.count('POST', '/api/media/2/parse'), 0)
  assert.equal(api.count('POST', '/api/media/3/parse'), 0)
  assert.equal(api.count('POST', '/api/parse-tasks/103/ask'), 1)
}

async function openApp(t) {
  const api = await startFixture(process.argv[2] || path.join(__dirname, '../dist'))
  t.after(() => api.close())
  const browser = await launchBrowser()
  t.after(() => browser.close())
  const page = await browser.newPage()
  page.setDefaultTimeout(7000)
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  t.after(() => {
    assert.deepEqual(api.errors, [])
    assert.deepEqual(errors, [])
  })
  await page.goto(api.url)
  return { page, api }
}

test('direct links can be corrected and open the same parse panel on mobile', async t => {
  const { page, api } = await openApp(t)
  await page.setViewportSize({ width: 375, height: 760 })
  const submitted = []
  await page.route('**/api/upload/import', route => {
    submitted.push(route.request().postDataJSON())
    if (submitted.length === 1) return route.fulfill({ status: 422, json: { message: '请使用视频直链' } })
    return route.fulfill({ json: { status: 'COMPLETED', mediaId: 1 } })
  })
  await page.getByRole('button', { name: '视频链接' }).click()
  const input = page.getByLabel('粘贴视频链接')
  await input.fill('https://example.com/watch')
  await page.getByRole('button', { name: '开始导入' }).click()
  await expect(page.getByRole('alert')).toHaveText('请使用视频直链')
  const url = 'https://example.com/video.mp4?sig=abc%2Bxyz'
  await input.fill(url)
  await input.press('Enter')
  await expect(page.getByRole('button', { name: '开始解析' })).toBeEnabled()
  await expect(input).toHaveValue('')
  assert.deepEqual(submitted[1], { url })
  assert.equal(api.count('POST', '/api/media/1/parse'), 0)
  assert.equal(api.count('POST', '/api/upload/check'), 0)
  assert.equal(await page.locator('.intake').evaluate(el => el.scrollWidth > el.clientWidth), false)
  await input.evaluate(el => {
    const clipboardData = new DataTransfer()
    clipboardData.setData('text/plain', '【课程分享】 https://b23.tv/abc123')
    el.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData }))
  })
  await expect(input).toHaveValue('https://b23.tv/abc123')
  await input.press('Enter')
  await expect(input).toHaveValue('')
  assert.deepEqual(submitted[2], { url: 'https://b23.tv/abc123' })
  await page.getByRole('button', { name: '本地文件' }).click()
  await expect(page.getByRole('button', { name: '选择文件' })).toBeEnabled()
})

test('upload recovery, legacy report and timeline Q&A in Chromium', { timeout: 60000 }, async t => {
  const { page, api } = await openApp(t)
  await uploadAndResume(page, api)
  await verifyLegacyReport(page, api)
  await verifyTimeline(page, api)
})

test('expired source keeps the chat accessible and can be uploaded again as the same media', { timeout: 30000 }, async t => {
  const { page, api } = await openApp(t)
  const day = 86400000
  let uploaded = false
  let chunks = 0
  const retention = () => ({ sourceAvailable: uploaded,
    sourceExpiresAt: new Date(Date.now() + (uploaded ? day : -day)).toISOString(),
    resultsExpireAt: new Date(Date.now() + 5 * day).toISOString() })
  await page.route('**/api/media/recent', route => route.fulfill({ json: [{
    mediaId: 3, filename: timeline.name, totalSize: timeline.buffer.length,
    createdAt: new Date().toISOString(), status: 'SUCCEEDED', ...retention(),
  }] }))
  await page.route('**/api/media/3/parse', async route => {
    const old = await (await route.fetch()).json()
    await route.fulfill({ json: { ...old, ...retention() } })
  })
  await page.route('**/api/upload/check', route => route.fulfill({ json: { status: 'NEW', uploadedChunks: [] } }))
  await page.route('**/api/upload/chunk', route => {
    chunks++
    return route.fulfill({ status: 204 })
  })
  await page.route('**/api/upload/merge', route => {
    assert.equal(chunks, 1)
    uploaded = true
    return route.fulfill({ json: { status: 'COMPLETED', mediaId: 3 } })
  })
  await page.reload()
  await expect(page.getByRole('row').filter({ hasText: timeline.name })).toContainText('原片已到期')
  await page.getByRole('button', { name: '打开 timeline.mp4' }).click()
  await expect(page.getByText(/解析结果和问答保留至/)).toBeVisible()
  const chat = page.getByRole('region', { name: '视频问答' })
  await chat.getByRole('textbox').fill('00:07 讲了什么？')
  await chat.getByRole('button', { name: '提问', exact: true }).click()
  await expect(chat.getByRole('log')).toContainText('引用来自尾段')
  const pick = page.waitForEvent('filechooser')
  await page.getByRole('button', { name: '补传原片' }).click()
  await (await pick).setFiles(timeline)
  await expect(page.getByText('上传完成', { exact: true })).toBeVisible()
  await expect(page.getByText('内容已存在，秒传完成')).toHaveCount(0)
  await expect(page.getByRole('row').filter({ hasText: timeline.name })).not.toContainText('原片已到期')
  await expect(chat.getByRole('log')).toContainText('引用来自尾段')
  assert.equal(api.count('POST', '/api/media/3/parse'), 0)
})

test('an open chat drops the expired results and offers upload when both retention windows have ended', { timeout: 30000 }, async t => {
  const { page } = await openApp(t)
  const now = Date.now()
  await page.clock.install({ time: new Date(now) })
  let expired = false
  await page.route('**/api/media/3/parse', async route => {
    if (expired) return route.fulfill({ status: 410, json: { message: '原片和解析结果已到期，请补传原片。' } })
    const task = await (await route.fetch()).json()
    return route.fulfill({ json: { ...task, sourceAvailable: false, resultsExpireAt: new Date(now + 60000).toISOString() } })
  })
  await page.getByRole('button', { name: '打开 timeline.mp4' }).click()
  await expect(page.getByRole('region', { name: '视频问答' })).toBeVisible()
  expired = true
  await page.clock.fastForward(60001)
  await expect(page.getByRole('region', { name: '视频问答' })).toHaveCount(0)
  await expect(page.getByRole('alert')).toHaveText('原片和解析结果已到期，请补传原片。')
  await expect(page.getByRole('button', { name: '补传原片' })).toBeEnabled()
  await expect(page.getByRole('button', { name: '开始解析' })).toHaveCount(0)
})

test('reselecting the file after refresh sends only missing chunks', { timeout: 30000 }, async t => {
  const { page, api } = await openApp(t)
  await startPartialUpload(page, api)
  await page.reload()
  await expect.poll(api.interruptedChunk).toBe(true)
  assert.equal(api.count('POST', '/api/upload/merge'), 0)
  await expect(page.getByRole('region', { name: '当前文件' })).toHaveCount(0)
  await page.locator('input[type=file]').setInputFiles(legacy)
  await expect(page.getByRole('button', { name: '开始解析' })).toBeEnabled()
  await expect(page.getByText('复用分片')).toBeVisible()
  assert.deepEqual([...api.chunkNumbers].sort(), [0, 1, 1])
  assert.equal(api.count('POST', '/api/upload/check'), 2)
  assert.equal(api.count('POST', '/api/upload/merge'), 1)
  assert.equal(api.count('POST', '/api/media/1/parse'), 0)
})

test('legacy conversation API restores history, reconciles concurrent turns and retries a conflict explicitly', { timeout: 30000 }, async t => {
  const { page } = await openApp(t)
  const citation = { seq: 2, startSeconds: 6, endSeconds: 9, frameUrl: '/api/parse-tasks/103/frames/0' }
  let id = 7
  let messages = []
  const addTurn = (question, answer) => {
    const turnNo = messages.length / 2 + 1
    messages.push({ id: turnNo * 2 - 1, turnNo, role: 'USER', content: question, citations: [] },
      { id: turnNo * 2, turnNo, role: 'ASSISTANT', content: answer, citations: [citation] })
  }
  let failRead = true
  await page.route('**/103/conversations', route => route.fulfill({ status: 404 }))
  await page.route('**/103/conversation', route => {
    if (failRead) {
      failRead = false
      return route.fulfill({ status: 503 })
    }
    return messages.length
      ? route.fulfill({ json: { conversationId: id, messages: messages.slice(-4) } })
      : route.fulfill({ status: 204 })
  })
  const submissions = []
  await page.route('**/103/ask', route => {
    const body = route.request().postDataJSON()
    submissions.push(body)
    if (submissions.length === 2) {
      id = 8
      messages = []
      addTurn('新解析的问题', '新解析的回答')
      return route.fulfill({ status: 409, json: { message: '会话已变更。' } })
    }
    if (submissions.length === 1) addTurn('其他页面的问题', '其他页面的回答')
    addTurn(body.question, '视频回答' + submissions.length)
    return route.fulfill({ json: { conversationId: id, messageId: messages.at(-1).id,
      answer: messages.at(-1).content, citations: [citation] } })
  })
  const picker = page.locator('input[type=file]')
  const ask = page.getByRole('region', { name: '视频问答' })
  const log = ask.getByRole('log')
  const input = ask.getByRole('textbox')
  const submit = ask.getByRole('button', { name: '提问', exact: true })
  await picker.setInputFiles(timeline)
  await input.fill('第一问')
  await expect(submit).toBeDisabled()
  await ask.getByRole('button', { name: '重新读取问答记录' }).click()
  await submit.click()
  await expect(log.getByText('其他页面的回答')).toBeVisible()
  await expect(log.getByText('视频回答1')).toBeVisible()
  await expect(input).toHaveValue('')
  assert.deepEqual(submissions, [{ question: '第一问' }])

  await page.reload()
  await picker.setInputFiles(timeline)
  await expect(log.getByText('视频回答1')).toBeVisible()
  await log.getByRole('link', { name: /00:06\.000.*00:09\.000/ }).first().click()
  await expect(page.locator(':target')).toContainText('讲者原话')
  await expect(log.getByRole('link', { name: '查看画面' }).first()).toHaveAttribute('href', citation.frameUrl)
  await input.fill('继续追问')
  await submit.click()
  await expect(ask.getByRole('alert')).toContainText('会话已变更')
  await expect(log.getByText('新解析的回答')).toBeVisible()
  await expect(log.getByText('视频回答1')).toHaveCount(0)
  await expect(input).toHaveValue('继续追问')
  assert.deepEqual(submissions, [{ question: '第一问' }, { question: '继续追问', conversationId: 7 }])
  await submit.click()
  await expect(log.getByText('视频回答3')).toBeVisible()
  await expect(log.getByText('新解析的回答')).toBeVisible()
  assert.deepEqual(submissions.at(-1), { question: '继续追问', conversationId: 8 })
  await input.fill('再问一次')
  await submit.click()
  await expect(log.getByText('视频回答4')).toBeVisible()
  await expect(submit).toBeVisible()
  await expect(log.getByText('新解析的回答')).toBeVisible()
})

test('separate video conversations retain their turns, citations and selection on desktop and mobile', { timeout: 45000 }, async t => {
  const { page, api } = await openApp(t)
  const ask = page.getByRole('region', { name: '视频问答' })
  const sidebar = ask.getByRole('navigation', { name: '会话列表' })
  const log = ask.getByRole('log')
  const send = async question => {
    await ask.getByRole('textbox').fill(question)
    await ask.getByRole('button', { name: '提问', exact: true }).click()
  }
  const first = '00:07 讲了什么？'
  const second = '第二章有什么？'
  await page.getByRole('button', { name: '打开 timeline.mp4', exact: true }).click()
  await send(first)
  await expect(log.getByText('引用来自尾段')).toBeVisible()
  const trace = log.getByRole('button', { name: /调查过程 \u00b7 2 轮 \u00b7 2 次工具/ })
  await expect(trace).toHaveAttribute('aria-expanded', 'false')
  await expect(log.getByText('先检索尾段')).toHaveCount(0)
  await trace.click()
  await expect(trace).toHaveAttribute('aria-expanded', 'true')
  await expect(log.getByText('先检索尾段')).toBeVisible()
  await log.getByRole('link', { name: /定位 00:06/ }).click()
  await expect(page.locator(':target')).toContainText('讲者原话')
  await expect(sidebar.getByRole('button', { name: first, exact: true })).toBeVisible()
  await ask.getByRole('button', { name: '新建对话', exact: true }).click()
  await expect(log.getByText('引用来自尾段')).toHaveCount(0)
  await send(second)
  await expect(log.getByText('视频回答 · ' + second)).toBeVisible()
  await sidebar.getByRole('button', { name: first, exact: true }).click()
  await expect(log.getByText('引用来自尾段')).toBeVisible()
  await expect(log.getByText(second, { exact: true })).toHaveCount(0)

  await page.reload()
  await expect(log.getByText('引用来自尾段')).toBeVisible()
  const restoredTrace = log.getByRole('button', { name: /调查过程/ })
  await expect(restoredTrace).toHaveAttribute('aria-expanded', 'false')
  await restoredTrace.click()
  await expect(log.getByText('先检索尾段')).toBeVisible()
  await expect(log.getByRole('link', { name: '查看画面' })).toHaveAttribute('href', '/api/parse-tasks/103/frames/0')
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(sidebar).toBeHidden()
  const switcher = ask.getByRole('combobox', { name: '会话列表' })
  await switcher.selectOption({ label: second })
  await expect(log.getByText('视频回答 · ' + second)).toBeVisible()
  await expect(log.getByText(first, { exact: true })).toHaveCount(0)
  await expect(ask.getByRole('textbox')).toBeVisible()
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true)
  assert.equal(api.count('POST', '/api/parse-tasks/103/conversations'), 2)
  assert.equal(api.count('POST', '/api/parse-tasks/103/ask'), 2)
  assert.equal(api.count('POST', '/api/upload/check'), 0)
})

test('switching away from a pending question discards its draft and ignores its late answer', { timeout: 30000 }, async t => {
  const { page } = await openApp(t)
  const started = Promise.withResolvers()
  await page.route('**/103/ask', route => started.resolve(route))
  const picker = page.locator('input[type=file]')
  const ask = page.getByRole('region', { name: '视频问答' })
  await picker.setInputFiles(timeline)
  await ask.getByRole('textbox').fill('旧的问题')
  await ask.getByRole('button', { name: '提问' }).click()
  const pending = await started.promise
  await expect(ask.getByRole('button', { name: '正在回答…' })).toBeDisabled()
  await picker.setInputFiles(waiting)
  await expect(ask).toHaveCount(0)
  await expect(page.getByText(/正在解析视频.*102/)).toBeVisible()
  await picker.setInputFiles(timeline)
  await expect(ask.getByRole('textbox')).toHaveValue('')
  await pending.fulfill({ json: { answer: '迟到的回答', citations: [] } })
  await expect(ask.getByRole('log')).toBeEmpty()
})

test('a late answer stays out of a different conversation on the same video', { timeout: 30000 }, async t => {
  const { page } = await openApp(t)
  const started = Promise.withResolvers()
  await page.route('**/103/ask', route => started.resolve(route), { times: 1 })
  await page.getByRole('button', { name: '打开 timeline.mp4' }).click()
  const ask = page.getByRole('region', { name: '视频问答' })
  const input = ask.getByRole('textbox')
  const send = ask.getByRole('button', { name: '提问', exact: true })
  await input.fill('第一个会话的问题')
  await send.click()
  const pending = await started.promise
  await expect(ask.getByRole('log')).toContainText('第一个会话的问题')
  await ask.getByRole('button', { name: '新建对话', exact: true }).click()
  await expect(ask.getByRole('log')).toBeEmpty()
  await pending.fulfill({ json: { conversationId: pending.request().postDataJSON().conversationId,
    answer: '迟到的回答', citations: [] } })
  await input.fill('第二个会话的问题')
  await expect(send).toBeEnabled()
  await expect(ask.getByRole('log')).toBeEmpty()
  await send.click()
  await expect(ask.getByRole('log')).toContainText('视频回答 · 第二个会话的问题')
  await expect(ask.getByRole('log')).not.toContainText('迟到的回答')
})
