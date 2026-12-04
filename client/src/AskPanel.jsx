import { useCallback, useEffect, useRef, useState } from 'react'
import { askTask, createSession, displayTime, evidenceAt, readConversation, readIndexStatus, readSessions } from './parseTask.js'
import AgentTrace from './AgentTrace.jsx'
import './chat.css'

const emptyConversation = { conversationId: null, messages: [] }

function ChatIcon({ name, size = 16 }) {
  const paths = {
    chat: <path d="M20 11.5a7.5 7.5 0 0 1-7.5 7.5H8l-4 2v-9.5A7.5 7.5 0 0 1 11.5 4h1a7.5 7.5 0 0 1 7.5 7.5Z" />,
    plus: <path d="M12 5v14M5 12h14" />,
    send: <path d="M12 19V5m-6 6 6-6 6 6" />,
    spark: <><path d="m12 3 1.7 5.2L19 10l-5.3 1.8L12 17l-1.7-5.2L5 10l5.3-1.8Z" /><path d="m19 15 .8 2.2L22 18l-2.2.8L19 21l-.8-2.2L16 18l2.2-.8Z" /></>,
  }
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor"
    strokeWidth="1.65" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{paths[name]}</svg>
}

function isBuilding(status) {
  return status === 'PENDING' || status === 'BUILDING'
}

function IndexNotice({ taskId, indexStatus }) {
  const [status, setStatus] = useState(indexStatus)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const activeRequest = useRef(null)
  const timer = useRef(null)
  const refresh = useCallback(async function refreshIndex(rebuild = false) {
    if (activeRequest.current && !activeRequest.current.signal.aborted) return
    clearTimeout(timer.current)
    const request = new AbortController()
    activeRequest.current = request
    setError('')
    setBusy(true)
    try {
      const next = await readIndexStatus(taskId, rebuild, request.signal)
      if (request.signal.aborted) return
      setStatus(next)
      if (isBuilding(next)) timer.current = setTimeout(() => refreshIndex(), 3000)
    } catch (cause) {
      if (!request.signal.aborted) setError(cause.message)
    } finally {
      if (activeRequest.current === request) activeRequest.current = null
      if (!request.signal.aborted) setBusy(false)
    }
  }, [taskId])

  useEffect(() => {
    const initial = indexStatus || 'PENDING'
    setStatus(initial)
    if (isBuilding(initial)) refresh()
    return () => {
      clearTimeout(timer.current)
      activeRequest.current?.abort()
    }
  }, [indexStatus, refresh])

  if (error) return <div className="vt-chat-notice" role="alert">{error}
    <button type="button" disabled={busy} onClick={() => refresh()}>刷新状态</button>
  </div>
  if (isBuilding(status)) return <div className="vt-chat-notice" role="status">正在建立向量索引，当前可按时间或关键词提问。</div>
  if (status !== 'FAILED' && status !== 'MISSING') return null
  return <div className="vt-chat-notice">
    {status === 'MISSING' ? '当前配置尚未建立向量索引。' : '向量索引构建失败。'}仍可按时间或关键词提问。
    <button type="button" disabled={busy} onClick={() => refresh(true)}>重建索引</button>
  </div>
}

function Citations({ citations, events, taskId }) {
  return <ul className="vt-chat-citations" aria-label="回答引用">
    {citations.map(citation => {
      const target = evidenceAt(events, citation)
      const label = `[#${citation.seq}] ${displayTime(citation.startSeconds)} – ${displayTime(citation.endSeconds)}`
      return <li key={citation.seq}>
        {target ? <a href={`#task-${taskId}-${target.key}`}>{label}</a> : <span>{label}</span>}
        {citation.frameUrl && <a href={citation.frameUrl} target="_blank" rel="noopener">查看画面</a>}
      </li>
    })}
  </ul>
}

function SessionPicker({ sessions, current, onSelect, onNew, busy, legacy }) {
  const newButton = <button type="button" className="vt-chat-new" onClick={onNew} disabled={busy || legacy}>
    <ChatIcon name="plus" />新建对话
  </button>
  const entries = legacy && current != null ? [{ conversationId: current, title: '当前对话' }] : sessions
  return <>
    <nav className="vt-chat-sidebar" aria-label="会话列表">
      <div className="vt-chat-sidehead"><span>会话列表</span></div>
      {newButton}
      {entries.length > 0 ? <ul className="vt-chat-sessions">
        {entries.map(item => <li key={item.conversationId}>
          <button type="button" title={item.title} disabled={busy} aria-current={current === item.conversationId ? 'true' : undefined}
            onClick={() => onSelect(item.conversationId)}>
            <ChatIcon name="chat" /><span>{item.title}</span>
          </button>
        </li>)}
      </ul> : <p className="vt-chat-no-sessions">暂无会话</p>}
    </nav>
    <div className="vt-chat-mobile">
      <select aria-label="会话列表" value={current ?? ''} disabled={busy || !entries.length}
        onChange={event => onSelect(Number(event.target.value))}>
        {current == null && <option value="">会话列表</option>}
        {entries.map(item => <option key={item.conversationId} value={item.conversationId}>{item.title}</option>)}
      </select>
      {newButton}
    </div>
  </>
}

function Messages({ messages, pending, events, taskId }) {
  return <div role="log" aria-label="问答记录" aria-relevant="additions">
    {(messages.length > 0 || pending) && <ol className="vt-chat-messages">
      {messages.map((message, index) => <li className={message.role === 'USER' ? 'vt-chat-user' : 'vt-chat-assistant'}
        key={message.id ?? `local-${index}`}>
        <strong>{message.role === 'USER' ? '你' : 'VideoTrace'}</strong>
        <p>{message.content}</p>
        {message.role === 'ASSISTANT' && !!message.citations?.length &&
          <Citations citations={message.citations} events={events} taskId={taskId} />}
        {message.role === 'ASSISTANT' && message.agent &&
          <AgentTrace trace={message.agent} taskId={taskId} events={events} />}
      </li>)}
      {pending && <>
        <li className="vt-chat-user"><strong>你</strong><p>{pending}</p></li>
        <li className="vt-chat-assistant"><strong>VideoTrace</strong><p className="vt-chat-thinking">正在回答…</p></li>
      </>}
    </ol>}
  </div>
}

function selectionStorage(key, id) {
  try {
    if (id === undefined) return Number(sessionStorage.getItem(key)) || null
    if (id == null) sessionStorage.removeItem(key)
    else sessionStorage.setItem(key, String(id))
  } catch {
    // Chat stays usable when the browser disables session storage.
  }
}

export default function AskPanel({ taskId, generation = '', indexStatus = 'PENDING', events }) {
  const selectionKey = `videotrace.chat.${taskId}.${generation}`
  const [sessions, setSessions] = useState([])
  const [legacy, setLegacy] = useState(false)
  const [current, setCurrent] = useState(null)
  const [conversation, setConversation] = useState(emptyConversation)
  const [historyStatus, setHistoryStatus] = useState('loading')
  const [historyError, setHistoryError] = useState('')
  const [question, setQuestion] = useState('')
  const [error, setError] = useState('')
  const [sending, setSending] = useState([])
  const [creating, setCreating] = useState(false)
  const selected = useRef(null)
  const historyRequest = useRef(null)
  const createRequest = useRef(null)
  const requests = useRef(new Set())
  const drafts = useRef(new Map())
  const scrollArea = useRef(null)
  const input = useRef(null)
  const selectId = useCallback(id => {
    selected.current = id
    setCurrent(id)
    selectionStorage(selectionKey, id)
  }, [selectionKey])

  // A single replaceable read owns both the directory and the thread. Late reads
  // from another selection or another published generation cannot apply here.
  const restore = useCallback(async ({ preferred, list = true, single = false, keepLocal = false } = {}) => {
    historyRequest.current?.abort()
    const request = new AbortController()
    historyRequest.current = request
    setHistoryStatus('loading')
    setHistoryError('')
    try {
      let id = preferred
      let oldServer = single
      if (list) {
        const items = await readSessions(taskId, request.signal)
        if (request.signal.aborted) return
        oldServer = items == null
        setLegacy(oldServer)
        setSessions(items ?? [])
        if (items) {
          const wanted = preferred ?? selectionStorage(selectionKey)
          id = items.some(item => item.conversationId === wanted) ? wanted : items[0]?.conversationId ?? null
        }
      }
      if (!oldServer) {
        if (selected.current !== id) setConversation(emptyConversation)
        selectId(id)
      }
      const saved = oldServer || id != null ? await readConversation(taskId, request.signal, oldServer ? null : id) : null
      if (request.signal.aborted) return
      if (saved) {
        selectId(saved.conversationId)
        setConversation(previous => {
          if (!oldServer || previous.conversationId !== saved.conversationId || !saved.messages.length) return saved
          const older = previous.messages.filter(message => message.turnNo < saved.messages[0].turnNo)
          return { ...saved, messages: [...older, ...saved.messages] }
        })
      } else if (!keepLocal) {
        selectId(null)
        setConversation(emptyConversation)
      }
      setHistoryStatus('ready')
    } catch (cause) {
      if (request.signal.aborted) return
      setHistoryError(cause instanceof TypeError ? '无法连接问答服务。' : cause.message)
      setHistoryStatus('error')
    } finally {
      if (historyRequest.current === request) historyRequest.current = null
    }
  }, [taskId, selectionKey, selectId])

  useEffect(() => {
    restore()
    return () => {
      historyRequest.current?.abort()
      createRequest.current?.abort()
      for (const operation of requests.current) operation.request.abort()
    }
  }, [restore])

  const currentOperation = sending.find(item => item.id === current)
  const pending = currentOperation?.text || ''
  useEffect(() => {
    if (scrollArea.current) scrollArea.current.scrollTop = scrollArea.current.scrollHeight
  }, [conversation.messages, pending, current])

  function switchTo(id) {
    if (id === selected.current) return
    drafts.current.set(selected.current, { question, error })
    const draft = drafts.current.get(id)
    selectId(id)
    setError(draft?.error ?? '')
    setQuestion(draft?.question ?? '')
    setConversation(emptyConversation)
    restore({ preferred: id, list: false })
  }

  function openNewSession(item) {
    historyRequest.current?.abort()
    selectId(item.conversationId)
    setSessions(items => [item, ...items.filter(other => other.conversationId !== item.conversationId)])
    setConversation({ conversationId: item.conversationId, messages: [] })
    setHistoryError('')
    setHistoryStatus('ready')
  }

  async function newChat() {
    if (createRequest.current || legacy) return
    const request = new AbortController()
    createRequest.current = request
    setCreating(true)
    drafts.current.set(selected.current, { question, error })
    setError('')
    try {
      const item = await createSession(taskId, request.signal)
      if (request.signal.aborted) return
      openNewSession(item)
      setQuestion('')
      input.current?.focus()
    } catch (cause) {
      if (!request.signal.aborted) setError(cause.message)
    } finally {
      if (createRequest.current === request) createRequest.current = null
      if (!request.signal.aborted) setCreating(false)
    }
  }

  function updateSending() {
    setSending(Array.from(requests.current, ({ id, text }) => ({ id, text })))
  }

  async function ask(event) {
    event.preventDefault()
    const submitted = question.trim()
    if (historyStatus !== 'ready' || createRequest.current || !submitted) return
    const request = new AbortController()
    let id = selected.current
    if ([...requests.current].some(item => item.id === id)) return
    const operation = { id, text: submitted, request }
    requests.current.add(operation)
    updateSending()
    setError('')
    try {
      if (!legacy && id == null) {
        const item = await createSession(taskId, request.signal)
        if (request.signal.aborted) return
        openNewSession(item)
        id = item.conversationId
        operation.id = id
        updateSending()
      }
      const result = await askTask(taskId, submitted, request.signal, id)
      if (request.signal.aborted) return
      const resultId = result.conversationId ?? id
      if (drafts.current.get(id)?.question.trim() === submitted) drafts.current.delete(id)
      if (!legacy) {
        setSessions(items => {
          const entry = items.find(item => item.conversationId === id)
          if (!entry) return items
          const next = { ...entry, title: entry.title === '新对话' ? [...submitted].slice(0, 60).join('') : entry.title }
          return [next, ...items.filter(item => item.conversationId !== id)]
        })
      }
      if (selected.current === id) {
        selectId(resultId)
        setConversation(previous => ({ conversationId: resultId,
          messages: [...previous.messages, { role: 'USER', content: submitted },
            { role: 'ASSISTANT', id: result.messageId, content: result.answer, citations: result.citations,
              agent: result.agent }] }))
        operation.id = resultId
        operation.text = ''
        updateSending()
        setQuestion(value => value === question ? '' : value)
        if (resultId != null) await restore({ preferred: resultId, keepLocal: true })
      }
    } catch (cause) {
      if (request.signal.aborted) return
      const failure = cause instanceof TypeError ? '连接中断，请核对问答记录后再重试。' : cause.message
      if (selected.current !== id) {
        drafts.current.set(id, { question: drafts.current.get(id)?.question ?? submitted, error: failure })
        return
      }
      operation.text = ''
      updateSending()
      setError(failure)
      if (cause.status === 409 || cause instanceof TypeError) await restore({ preferred: id, keepLocal: cause instanceof TypeError })
    } finally {
      requests.current.delete(operation)
      if (!request.signal.aborted) updateSending()
    }
  }

  const title = sessions.find(item => item.conversationId === current)?.title ?? (legacy && current != null ? '当前对话' : '新对话')
  const starting = creating || sending.some(item => item.id == null)
  const canSend = historyStatus === 'ready' && !currentOperation && !creating && !!question.trim()
  function composerKey(event) {
    if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && event.nativeEvent.keyCode !== 229) {
      event.preventDefault()
      if (canSend) event.currentTarget.form.requestSubmit()
    }
  }

  return <section className="vt-chat" aria-label="视频问答">
    <div className="vt-chat-layout">
      <SessionPicker sessions={sessions} current={current} onSelect={switchTo} onNew={newChat}
        busy={starting || (historyStatus !== 'ready' && !sessions.length)} legacy={legacy} />
      <div className="vt-chat-thread">
        <header className="vt-chat-threadhead">
          <ChatIcon name="chat" size={18} /><h3 title={title}>{title}</h3>
        </header>
        <IndexNotice taskId={taskId} indexStatus={indexStatus} />
        <div className="vt-chat-scroll" ref={scrollArea}>
          {historyStatus === 'ready' && !conversation.messages.length && !pending && <div className="vt-chat-empty">
            <span className="vt-chat-mark"><ChatIcon name="spark" size={23} /></span>
            <h4>向视频提问</h4><p>询问视频中的观点，或从一个时间点开始。</p>
          </div>}
          <Messages messages={conversation.messages} pending={pending} taskId={taskId} events={events} />
          {historyStatus === 'loading' && <p className="vt-chat-loading" role="status">正在读取问答记录…</p>}
          {historyStatus === 'error' && <div className="vt-chat-notice" role="alert">{historyError}
            <button type="button" onClick={() => restore({ preferred: selected.current })}>重新读取问答记录</button>
          </div>}
        </div>
        <div className="vt-chat-foot">
          {error && <p className="vt-chat-error" role="alert">{error}</p>}
          <form className="vt-chat-compose" onSubmit={ask}>
            <textarea ref={input} aria-label="聊点什么，或者问问这段视频？" placeholder="问问这段视频…"
              value={question} onChange={event => setQuestion(event.target.value)} onKeyDown={composerKey}
              maxLength={500} rows={2} readOnly={creating} required />
            <div className="vt-chat-compose-actions">
              <span>Enter 发送 · Shift + Enter 换行</span>
              <button type="submit" aria-label={pending ? '正在回答…' : '提问'} title={pending ? '正在回答…' : '提问'} disabled={!canSend}>
                <ChatIcon name="send" size={18} />
              </button>
            </div>
          </form>
        </div>
      </div>
    </div>
  </section>
}
