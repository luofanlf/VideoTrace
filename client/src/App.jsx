import { useCallback, useEffect, useRef, useState } from 'react'
import { CHUNK_SIZE } from './hash.js'
import { prepareFile } from './prepare.js'
import { importVideoLink, uploadFile, validateFile } from './upload.js'
import ParseTimeline from './ParseTimeline.jsx'
import Library, { fileSize } from './Library.jsx'
import WorkspaceHeader from './WorkspaceHeader.jsx'
import { watchExpiries } from './retention.js'

const labels = {
  hashing: '计算文件指纹', checking: '查询上传记录', uploading: '传输分片',
  merging: '合并并校验文件', paused: '已暂停', done: '上传完成', error: '上传中断',
}

export default function App() {
  const initial = new URLSearchParams(window.location.search)
  const [chat, setChat] = useState(initial.get('view') === 'chat')
  const [media, setMedia] = useState(Number(initial.get('media')) || null)
  const [recent, setRecent] = useState([])
  const [libraryState, setLibraryState] = useState('loading')
  const libraryRequest = useRef(null)
  const details = useRef(null)
  const picker = useRef(null)
  const job = useRef(null)
  const [selected, setSelected] = useState(null)
  const [prepared, setPrepared] = useState(null)
  const [state, setState] = useState({})
  const [notice, setNotice] = useState('')
  const [dragging, setDragging] = useState(false)
  const [linkMode, setLinkMode] = useState(false)
  const [url, setUrl] = useState('')

  useEffect(() => () => {
    job.current?.abort()
    job.current = null
  }, [])

  const refreshLibrary = useCallback(async () => {
    libraryRequest.current?.abort()
    const controller = new AbortController()
    libraryRequest.current = controller
    setLibraryState('loading')
    try {
      const response = await fetch('/api/media/recent', { signal: controller.signal, cache: 'no-store' })
      if (!response.ok) throw new Error()
      const files = await response.json()
      if (!controller.signal.aborted) { setRecent(files); setLibraryState('ready') }
    } catch {
      if (!controller.signal.aborted) setLibraryState('error')
    }
  }, [])

  useEffect(() => {
    refreshLibrary()
    return () => libraryRequest.current?.abort()
  }, [refreshLibrary])
  useEffect(() => watchExpiries(recent.flatMap(item => [item.sourceExpiresAt, item.resultsExpireAt]), refreshLibrary),
    [recent, refreshLibrary])

  const navigate = useCallback((nextChat, id, replace = false) => {
    const target = new URL(window.location.href)
    target.hash = ''
    if (nextChat) target.searchParams.set('view', 'chat')
    else target.searchParams.delete('view')
    if (id) target.searchParams.set('media', id)
    else target.searchParams.delete('media')
    if (target.href !== location.href) history[replace ? 'replaceState' : 'pushState'](null, '', target)
    setChat(nextChat)
    setMedia(id)
  }, [])
  const defaultMedia = recent.find(item => item.status === 'SUCCEEDED')?.mediaId || recent[0]?.mediaId
  useEffect(() => {
    if (chat && !media && defaultMedia) navigate(true, defaultMedia, true)
  }, [chat, media, defaultMedia, navigate])
  useEffect(() => {
    const restore = () => {
      const params = new URLSearchParams(location.search)
      setChat(params.get('view') === 'chat')
      setMedia(Number(params.get('media')) || null)
    }
    window.addEventListener('popstate', restore)
    return () => window.removeEventListener('popstate', restore)
  }, [])
  function openFile(item) {
    navigate(item.status === 'SUCCEEDED', item.mediaId)
    if (item.status === 'SUCCEEDED') window.scrollTo(0, 0)
    else requestAnimationFrame(() => details.current?.scrollIntoView({ block: 'start' }))
  }

  function showMedia(id) {
    navigate(false, id, true)
    refreshLibrary()
  }

  async function importLink(event) {
    event.preventDefault()
    if (job.current || !url.trim()) return
    const controller = new AbortController()
    job.current = controller
    setNotice('')
    setSelected(null)
    setPrepared(null)
    setState({ phase: 'importing' })
    navigate(false, null, true)
    try {
      const mediaId = await importVideoLink(url.trim(), controller.signal)
      if (controller.signal.aborted) return
      setUrl('')
      setState({ phase: 'imported', mediaId })
      showMedia(mediaId)
    } catch (error) {
      if (controller.signal.aborted) return
      setState({})
      setNotice(error instanceof TypeError ? '连接中断，请刷新最近上传列表确认导入结果。' : error.message)
    } finally {
      if (job.current === controller) job.current = null
    }
  }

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
      await uploadFile(file, checksum, signal, patch => {
        update(patch)
        if (!signal.aborted && patch.phase === 'done' && patch.mediaId != null) {
          showMedia(patch.mediaId)
        }
      })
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
    navigate(false, null, true)
    setLinkMode(false)
    setSelected(file)
    setPrepared(null)
    setState({ bytes: 0, completed: 0 })
    start(file, null)
  }

  const totalChunks = Math.ceil((selected?.size || 0) / CHUNK_SIZE)
  const { phase } = state
  const hashing = phase === 'hashing'
  const busy = ['hashing', 'checking', 'uploading', 'merging', 'importing'].includes(phase)
  const bytes = hashing ? state.hashBytes : state.bytes
  const percent = selected ? Math.min(100, Math.floor((bytes || 0) * 100 / selected.size)) : 0

  return (
    <>
      <WorkspaceHeader chat={chat} navigate={next => {
        navigate(next, next ? (media || defaultMedia) : media)
        window.scrollTo(0, 0)
      }}/>
      <main className={chat ? 'workspace chat-workspace' : 'workspace'}>
        <div className="page-heading">
          <div><h1>{chat ? '视频问答' : '视频工作台'}</h1><p>{chat ? '围绕视频提问，回看对话与引用的片段。' : '上传视频，管理解析任务与内容问答。'}</p></div>
          {chat && recent.length > 0 && <label className="media-select">当前视频<select value={media || ''} onChange={e => navigate(true, Number(e.target.value))}>
            {!recent.some(item => item.mediaId === media) && <option value={media || ''}>{media ? '视频 #' + media : '选择视频'}</option>}
            {recent.map(item => <option key={item.mediaId} value={item.mediaId}>{item.filename}</option>)}
          </select></label>}
        </div>
        <div hidden={chat}>
        <div className="intake-grid"><section className="intake">
        <div className="intake-heading"><h2>上传视频</h2>
          <div className="source-switch" role="group" aria-label="上传方式">
            <button aria-pressed={!linkMode} disabled={busy} onClick={() => { setLinkMode(false); setNotice('') }}>本地文件</button>
            <button aria-pressed={linkMode} disabled={busy} onClick={() => { setLinkMode(true); setNotice('') }}>视频链接</button>
          </div>
        </div>
        {linkMode && <form className="dropzone link-import" onSubmit={importLink}>
          <div className="drop-copy"><h3><label htmlFor="video-url">粘贴视频链接</label></h3>
            <p id="link-help">支持 B 站播放页、b23.tv 短链和视频文件直链。<br/>请导入已获授权的视频，最大 2,050 MiB。</p>
          </div>
          <input id="video-url" aria-describedby="link-help" type="url" placeholder="https://www.bilibili.com/video/BV…"
            autoComplete="off" spellCheck="false" required maxLength={8192} value={url} disabled={busy}
            onPaste={event => {
              const text = event.clipboardData.getData('text')
              const share = text.match(/https?:\/\/(?:(?:www\.|m\.)?bilibili\.com\/video\/|b23\.tv\/)[^\s]+/i)
              if (share && text.trim() !== share[0]) {
                event.preventDefault()
                setUrl(share[0])
                setNotice('')
              }
            }}
            onChange={event => { setUrl(event.target.value); setNotice('') }}/>
          <button className="primary" disabled={busy || !url.trim()}>{phase === 'importing' ? '正在导入…' : '开始导入'}</button>
          {phase === 'imported' && !url && <p role="status">导入完成 · 媒体 ID {state.mediaId}</p>}
        </form>}
        <section hidden={linkMode} className={['dropzone', dragging && 'dragging', busy && 'busy'].filter(Boolean).join(' ')}
          onDragEnter={event => { event.preventDefault(); setDragging(!job.current) }}
          onDragOver={event => event.preventDefault()}
          onDragLeave={event => { if (event.target === event.currentTarget) setDragging(false) }}
          onDrop={event => {
            event.preventDefault()
            setDragging(false)
            choose(event.dataTransfer.files[0])
          }}>
          <div className="upload-sign" aria-hidden="true"><i className="film-back"/><i className="film-front"><b/></i></div>
          <div className="drop-copy"><h3>将视频拖到这里</h3><p>单文件最大 2,050 MiB，支持断点续传</p></div>
          <input ref={picker} type="file" aria-label="选择要上传的文件" hidden onChange={event => {
            choose(event.target.files[0])
            event.target.value = ''
          }} />
          <button className="primary" disabled={busy} onClick={() => picker.current.click()}>选择文件</button>
        </section>
        <p className="intake-retention">解析成功后，原片保留 24 小时，关键帧和问答结果保留 30 天。</p>
        </section>
        <aside className="workflow"><h2>解析流程</h2>
          <ol><li><span className="step-icon upload-ico" aria-hidden="true">↑</span><div><h3>上传源文件</h3><p>{linkMode ? '下载视频并校验文件完整性。' : '分片上传，自动校验文件完整性。'}</p></div></li>
          <li><span className="step-icon timeline-ico" aria-hidden="true">≡</span><div><h3>生成解析结果</h3><p>按时间整理语音、画面和章节。</p></div></li>
          <li><span className="step-icon bubble-ico" aria-hidden="true">···</span><div><h3>开始视频问答</h3><p>通过回答中的引用定位原片段。</p></div></li></ol>
        </aside></div>
        {notice && <p role="alert" className="alert">{notice}</p>}
        {selected && !linkMode && (
          <section className="transfer" aria-label="当前文件">
            <div className="transfer-head">
              <div><h2>{selected.name}</h2><p>{fileSize(selected.size)} · {totalChunks} 个分片</p></div>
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
        </div>
        {media && <div ref={details} className="detail-slot"><ParseTimeline key={media} mediaId={media} chatView={chat}
          onPublished={refreshLibrary} onReupload={() => picker.current.click()} uploadBusy={busy}/></div>}
        {chat && !media && <section className="chat-empty"><h2>选择视频开始对话</h2><p>打开已解析的视频，即可创建会话并查看历史消息。</p>
          <button className="primary" onClick={() => navigate(false, null)}>前往视频工作台</button></section>}
        {!chat && <Library items={recent} state={libraryState} reload={refreshLibrary} open={openFile}/>}
      </main>
    </>
  )
}
