import { useEffect, useRef, useState } from 'react'
import { CHUNK_SIZE } from './hash.js'
import { prepareFile } from './prepare.js'
import { uploadFile, validateFile } from './upload.js'
import ParseTimeline from './ParseTimeline.jsx'

const labels = {
  hashing: '计算文件指纹', checking: '查询上传记录', uploading: '传输分片',
  merging: '合并并校验文件', paused: '已暂停', done: '上传完成', error: '上传中断',
}

function size(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 ** 2) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / 1024 ** 2).toFixed(1) + ' MiB'
}

export default function App() {
  const picker = useRef(null)
  const job = useRef(null)
  const [selected, setSelected] = useState(null)
  const [prepared, setPrepared] = useState(null)
  const [state, setState] = useState({})
  const [notice, setNotice] = useState('')
  const [dragging, setDragging] = useState(false)

  useEffect(() => () => {
    job.current?.abort()
    job.current = null
  }, [])

  async function start(file, checksum) {
    if (!file || job.current) return
    const controller = new AbortController()
    job.current = controller
    const signal = controller.signal
    const update = patch => {
      if (!signal.aborted) setState(previous => ({ ...previous, ...patch }))
    }
    setNotice('')
    try {
      if (!checksum) {
        update({ phase: 'hashing', hashBytes: 0 })
        checksum = await prepareFile(file, count => update({ hashBytes: count }), signal)
        signal.throwIfAborted()
        setPrepared(checksum)
      }
      await uploadFile(file, checksum, signal, update)
    } catch (error) {
      if (job.current !== controller) return
      if (signal.aborted) {
        setState(previous => ({ ...previous, phase: 'paused' }))
      } else {
        update({ phase: 'error' })
        setNotice(error instanceof TypeError ? '无法连接上传服务。连接恢复后可以继续上传。' : error.message)
      }
    } finally {
      if (job.current === controller) job.current = null
    }
  }

  function choose(file) {
    if (!file || job.current) return
    try {
      validateFile(file)
    } catch (error) {
      setNotice(error.message)
      return
    }
    setSelected(file)
    setPrepared(null)
    setState({ bytes: 0, completed: 0 })
    start(file, null)
  }

  const totalChunks = Math.ceil((selected?.size || 0) / CHUNK_SIZE)
  const { phase } = state
  const hashing = phase === 'hashing'
  const busy = ['hashing', 'checking', 'uploading', 'merging'].includes(phase)
  const bytes = hashing ? state.hashBytes : state.bytes
  const percent = selected ? Math.min(100, Math.floor((bytes || 0) * 100 / selected.size)) : 0

  return (
    <>
      <header className="mast"><div className="rail"><span className="brand-mark" aria-hidden="true"><i /><i /><i /></span><span className="brand">VideoTrace</span></div></header>
      <main>
        <h1>上传文件</h1>
        <section className={['dropzone', dragging && 'dragging', busy && 'busy'].filter(Boolean).join(' ')}
          onDragEnter={event => { event.preventDefault(); setDragging(!job.current) }}
          onDragOver={event => event.preventDefault()}
          onDragLeave={event => { if (event.target === event.currentTarget) setDragging(false) }}
          onDrop={event => {
            event.preventDefault()
            setDragging(false)
            choose(event.dataTransfer.files[0])
          }}>
          <div className="upload-sign" aria-hidden="true">↑</div>
          <div className="drop-copy"><h2>将文件拖到这里</h2><p>每次上传一个文件，最大 2,050 MiB。<br />上传中断后，重新选择原文件即可续传。</p></div>
          <input ref={picker} type="file" aria-label="选择要上传的文件" hidden onChange={event => {
            choose(event.target.files[0])
            event.target.value = ''
          }} />
          <button className="primary" disabled={busy} onClick={() => picker.current.click()}>选择文件</button>
        </section>
        {notice && <p role="alert" className="alert">{notice}</p>}
        {selected && (
          <section className="transfer" aria-label="当前文件">
            <div className="transfer-head">
              <div><h2>{selected.name}</h2><p>{size(selected.size)} · {totalChunks} 个分片</p></div>
              {busy && <button className="secondary" onClick={() => job.current?.abort()}>暂停</button>}
              {['paused', 'error'].includes(phase) && <button className="primary" onClick={() => start(selected, prepared)}>继续上传</button>}
            </div>
            <div className="progress-line"><span role="status">{state.instant && phase === 'done' ? '内容已存在，秒传完成' : labels[phase]}</span><strong>{percent}%</strong></div>
            <progress value={percent} max="100" aria-label={hashing ? '文件校验进度' : '文件传输进度'} />
            <dl>
              <div><dt>已确认分片</dt><dd>{state.completed || 0} / {totalChunks}</dd></div>
              {state.resumed > 0 && <div><dt>复用分片</dt><dd>{state.resumed}</dd></div>}
              {state.mediaId != null && <div><dt>媒体 ID</dt><dd>{state.mediaId}</dd></div>}
              {prepared && <div className="hash-row"><dt>文件 MD5</dt><dd>{prepared.identifier}</dd></div>}
            </dl>
          </section>
        )}
        {phase === 'done' && state.mediaId != null && <ParseTimeline key={state.mediaId} mediaId={state.mediaId} />}
      </main>
    </>
  )
}
