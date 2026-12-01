import { useCallback, useEffect, useRef, useState } from 'react'
import { askTask, displayTime, readIndexStatus } from './parseTask.js'

function isBuilding(status) {
  return status === 'PENDING' || status === 'BUILDING'
}

export default function AskPanel({ taskId, indexStatus = 'PENDING', events }) {
  const [question, setQuestion] = useState('')
  const [result, setResult] = useState(null)
  const [asking, setAsking] = useState(false)
  const [retrying, setRetrying] = useState(false)
  const [error, setError] = useState('')
  const [indexError, setIndexError] = useState('')
  const [status, setStatus] = useState(indexStatus || 'PENDING')
  const indexRequest = useRef(null)
  const questionRequest = useRef(null)
  const timer = useRef(null)

  const refresh = useCallback(async function refreshIndex(rebuild = false) {
    if (indexRequest.current && !indexRequest.current.signal.aborted) return
    clearTimeout(timer.current)
    const request = new AbortController()
    indexRequest.current = request
    setIndexError('')
    setRetrying(true)
    try {
      const next = await readIndexStatus(taskId, rebuild, request.signal)
      if (request.signal.aborted) return
      setStatus(next)
      if (isBuilding(next)) timer.current = setTimeout(() => refreshIndex(), 3000)
    } catch (cause) {
      if (!request.signal.aborted) setIndexError(cause.message)
    } finally {
      if (indexRequest.current === request) indexRequest.current = null
      if (!request.signal.aborted) setRetrying(false)
    }
  }, [taskId])

  useEffect(() => {
    const initial = indexStatus || 'PENDING'
    setStatus(initial)
    if (isBuilding(initial)) refresh()
    return () => {
      clearTimeout(timer.current)
      indexRequest.current?.abort()
    }
  }, [indexStatus, refresh])

  useEffect(() => () => questionRequest.current?.abort(), [taskId])

  async function ask(event) {
    event.preventDefault()
    if (questionRequest.current || !question.trim()) return
    const request = new AbortController()
    questionRequest.current = request
    setAsking(true)
    setError('')
    setResult(null)
    try {
      const answer = await askTask(taskId, question, request.signal)
      if (!request.signal.aborted) setResult(answer)
    } catch (cause) {
      if (!request.signal.aborted) setError(cause instanceof TypeError ? '无法连接问答服务，请重试。' : cause.message)
    } finally {
      if (questionRequest.current === request) questionRequest.current = null
      if (!request.signal.aborted) setAsking(false)
    }
  }

  return (
    <section className="video-report ask-panel" aria-label="视频问答">
      <h3>视频问答</h3>
      {isBuilding(status) && <p role="status">正在建立向量索引，当前可按时间或关键词提问。</p>}
      {(status === 'FAILED' || status === 'MISSING') && (
        <p>
          {status === 'MISSING' ? '当前配置尚未建立向量索引。' : '向量索引构建失败。'}仍可按时间或关键词提问。{' '}
          <button type="button" className="secondary" disabled={retrying} onClick={() => refresh(true)}>重建索引</button>
        </p>
      )}
      {indexError && <p role="alert">{indexError} <button className="secondary" disabled={retrying} onClick={() => refresh()}>刷新状态</button></p>}
      <form onSubmit={ask}>
        <label htmlFor={`question-${taskId}`}>关于这段视频，你想问什么？</label>
        <textarea id={`question-${taskId}`} value={question} onChange={event => setQuestion(event.target.value)}
                  rows={2} maxLength={500} required />
        <button type="submit" className="primary" disabled={asking || !question.trim()}>{asking ? '正在查找证据…' : '提问'}</button>
      </form>
      {error && <p className="alert" role="alert">{error}</p>}
      {result && (
        <div aria-live="polite">
          <p className="report-summary">{result.answer}</p>
          {result.citations.length > 0 && (
            <ul aria-label="回答引用">
              {result.citations.map(citation => {
                const target = events?.find(item => item.time >= citation.startSeconds && item.time < citation.endSeconds)
                const label = `[#${citation.seq}] ${displayTime(citation.startSeconds)} – ${displayTime(citation.endSeconds)}`
                return (
                  <li key={citation.seq}>
                    {target
                      ? <a className="report-citation" href={`#task-${taskId}-${target.key}`}>{label}</a>
                      : <span>{label}</span>}
                    {citation.frameUrl && <a href={citation.frameUrl} target="_blank" rel="noopener">查看画面</a>}
                  </li>
                )
              })}
            </ul>
          )}
        </div>
      )}
    </section>
  )
}
