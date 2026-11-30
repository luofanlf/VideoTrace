import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import test from 'node:test'
import { hashFile, CHUNK_SIZE, MAX_CHUNKS } from '../src/hash.js'
import { uploadFile, validateFile } from '../src/upload.js'

const json = data => Response.json(data)
const completed = () => json({ status: 'COMPLETED', uploadedChunks: [], mediaId: 12 })
const ok = () => new Response(null, { status: 204 })
const md5 = bytes => createHash('md5').update(bytes).digest('hex')
const delay = ms => new Promise(resolve => setTimeout(resolve, ms))

test('incremental file and individual MD5s match independent digest calculations', async () => {
  const bytes = Buffer.alloc(CHUNK_SIZE + 15, 17)
  bytes.fill(255, CHUNK_SIZE)
  const progress = []
  const result = await hashFile(new File([bytes], 'cut.bin'), n => progress.push(n))
  assert.equal(result.identifier, md5(bytes))
  assert.deepEqual(result.chunkDigests, [md5(bytes.subarray(0, CHUNK_SIZE)), md5(bytes.subarray(CHUNK_SIZE))])
  assert.deepEqual(progress, [CHUNK_SIZE, bytes.length])
})

test('a new upload sends verified parts with at most three in flight, then merges once', async t => {
  const bytes = Buffer.alloc(4 * CHUNK_SIZE + 5, 9)
  const file = new File([bytes], 'one.mkv')
  const digest = await hashFile(file)
  const parts = new Map()
  let active = 0, peak = 0, merged = 0
  t.mock.method(globalThis, 'fetch', async (url, { body }) => {
    if (url.endsWith('/check')) {
      assert.deepEqual(JSON.parse(body), {
        identifier: digest.identifier, filename: file.name, totalSize: bytes.length, totalChunks: 5,
      })
      return json({ status: 'NEW', uploadedChunks: [] })
    }
    if (url.endsWith('/merge')) {
      assert.equal(active, 0)
      assert.equal(parts.size, 5)
      assert.deepEqual(JSON.parse(body), { identifier: digest.identifier })
      merged++
      return completed()
    }
    assert.equal(url, '/api/upload/chunk')
    active++
    peak = Math.max(peak, active)
    const number = Number(body.get('chunkNumber'))
    const data = Buffer.from(await body.get('file').arrayBuffer())
    assert.equal(body.get('identifier'), digest.identifier)
    assert.equal(body.get('chunkMd5'), md5(data))
    parts.set(number, data)
    await delay(10)
    active--
    return ok()
  })
  const state = {}
  await uploadFile(file, digest, new AbortController().signal, patch => Object.assign(state, patch))
  assert.equal(peak, 3)
  assert.equal(merged, 1)
  assert.equal(state.phase, 'done')
  assert.equal(state.mediaId, 12)
  assert.equal(state.completed, 5)
  assert.equal(state.bytes, bytes.length)
  assert.deepEqual(Buffer.concat([...parts.keys()].sort((a,b) => a-b).map(i => parts.get(i))), bytes)
})

test('a resumed upload skips non-contiguous acknowledged parts', async t => {
  const file = new File([Buffer.alloc(2 * CHUNK_SIZE + 1)], 'resume')
  const digest = await hashFile(file)
  const sent = []
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (url.endsWith('/check')) return json({ status: 'UPLOADING', uploadedChunks: [2, 0] })
    if (url.endsWith('/merge')) return completed()
    sent.push(options.body.get('chunkNumber'))
    return ok()
  })
  const state = {}
  await uploadFile(file, digest, new AbortController().signal, patch => Object.assign(state, patch))
  assert.deepEqual(sent, ['1'])
  assert.equal(state.resumed, 2)
  assert.equal(state.bytes, file.size)
})

test('COMPLETED skips transmission and merge', async t => {
  const file = new File(['abc'], 'known.mp4')
  const fetched = t.mock.method(globalThis, 'fetch', async () => completed())
  const state = {}
  await uploadFile(file, await hashFile(file), new AbortController().signal, patch => Object.assign(state, patch))
  assert.equal(fetched.mock.callCount(), 1)
  assert.equal(state.instant, true)
  assert.equal(state.mediaId, 12)
})

test('pausing an active request cancels upload and prevents merge', async t => {
  const file = new File(['abc'], 'paused')
  const stop = new AbortController()
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, { signal }) => {
    calls.push(url)
    if (url.endsWith('/check')) return json({ status: 'NEW', uploadedChunks: [] })
    stop.abort()
    signal.throwIfAborted()
  })
  await assert.rejects(uploadFile(file, await hashFile(file), stop.signal, () => {}), {name:'AbortError'})
  assert.deepEqual(calls, ['/api/upload/check','/api/upload/chunk'])
})

test('repeated chunk checksum rejection is bounded and prevents merge', async t => {
  const file = new File(['abc'], 'invalid')
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(url)
    if (url.endsWith('/check')) return json({ status: 'NEW', uploadedChunks: [] })
    return Response.json({ message: 'checksum mismatch' }, { status: 422 })
  })
  await assert.rejects(uploadFile(file, await hashFile(file), new AbortController().signal, () => {}), /checksum mismatch/)
  assert.deepEqual(calls, ['/api/upload/check',...Array(3).fill('/api/upload/chunk')])
})

test('lost merge acknowledgement retries the idempotent completion', async t => {
  const file = new File(['abc'], 'ack.mp4')
  let merges = 0
  t.mock.method(globalThis, 'fetch', async url => {
    if (url.endsWith('/check')) return json({ status: 'UPLOADING', uploadedChunks: [0] })
    assert.ok(url.endsWith('/merge'))
    if (++merges === 1) throw new TypeError('disconnected')
    return completed()
  })
  await uploadFile(file, await hashFile(file), new AbortController().signal, () => {})
  assert.equal(merges, 2)
})

test('frontend enforces size boundaries before reading the file', () => {
  assert.throws(() => validateFile({ size: 0 }))
  assert.throws(() => validateFile({ size: MAX_CHUNKS * CHUNK_SIZE + 1 }))
  assert.doesNotThrow(() => validateFile({ size: MAX_CHUNKS * CHUNK_SIZE }))
})


test('one bad chunk is retried and a competing merge is rechecked', async t => {
  const file = new File(['abc'], 'retry')
  let chunks = 0, merges = 0
  t.mock.method(globalThis, 'fetch', async url => {
    if (url.endsWith('/check')) return json({ status: 'NEW', uploadedChunks: [] })
    if (url.endsWith('/chunk')) {
      if (++chunks === 1) return Response.json({message:'checksum mismatch'}, {status:422})
      return ok()
    }
    if (++merges === 1) return Response.json({message:'merging'}, {status:423})
    return completed()
  })
  await uploadFile(file, await hashFile(file), new AbortController().signal, () => {})
  assert.equal(chunks, 2)
  assert.equal(merges, 2)
})

test('whole-file mismatch stops until the user starts a fresh check', async t => {
  const file = new File(['abc'], 'invalid-merge')
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(url)
    if (url.endsWith('/check')) return json({ status: 'UPLOADING', uploadedChunks: [0] })
    return Response.json({message:'whole checksum mismatch'}, {status:422})
  })
  await assert.rejects(uploadFile(file, await hashFile(file), new AbortController().signal, () => {}), /whole checksum mismatch/)
  assert.deepEqual(calls, ['/api/upload/check','/api/upload/merge'])
})
