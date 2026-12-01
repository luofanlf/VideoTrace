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

test('upload recovery, legacy report and timeline Q&A in Chromium', { timeout: 60000 }, async t => {
  const { page, api } = await openApp(t)
  await uploadAndResume(page, api)
  await verifyLegacyReport(page, api)
  await verifyTimeline(page, api)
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
