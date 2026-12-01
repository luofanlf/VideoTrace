import { useCallback, useEffect, useRef, useState } from 'react'
import { displayTime, readReportChapters } from './parseTask.js'
import ReportSections from './ReportSections.jsx'

export default function ReportChapters({ taskId, events, title = '章节' }) {
  const [chapters, setChapters] = useState([])
  const [entries, setEntries] = useState({})
  const [listError, setListError] = useState('')
  const controller = useRef(null)
  const requested = useRef(new Set())

  const loadList = useCallback(async () => {
    const { signal } = controller.current
    setListError('')
    try {
      const headings = await readReportChapters(taskId, null, signal)
      if (!signal.aborted) setChapters(headings)
    } catch (error) {
      if (!signal.aborted) setListError(error.message)
    }
  }, [taskId])

  useEffect(() => {
    const request = new AbortController()
    controller.current = request
    requested.current.clear()
    loadList()
    return () => request.abort()
  }, [loadList])

  async function loadChapter(index) {
    if (requested.current.has(index)) return
    requested.current.add(index)
    const { signal } = controller.current
    setEntries(previous => ({ ...previous, [index]: null }))
    try {
      const detail = await readReportChapters(taskId, index, signal)
      if (!signal.aborted) setEntries(previous => ({ ...previous, [index]: { detail } }))
    } catch (error) {
      if (signal.aborted) return
      requested.current.delete(index)
      setEntries(previous => ({ ...previous, [index]: { error: error.message } }))
    }
  }

  return (
    <section className="report-chapters" aria-label={title}>
      <h4>{title}</h4>
      {listError ? (
        <p role="alert">{listError} <button className="secondary" onClick={loadList}>重新读取</button></p>
      ) : !chapters.length && <p role="status">正在读取章节目录…</p>}
      {chapters.map(chapter => {
        const entry = entries[chapter.index]
        return (
          <details key={chapter.index} onToggle={event => {
            if (event.target === event.currentTarget && event.currentTarget.open) loadChapter(chapter.index)
          }}>
            <summary><span>{displayTime(chapter.startSeconds)} – {displayTime(chapter.endSeconds)}</span> {chapter.title}</summary>
            {entry?.detail ? (
              <>
                <p>{entry.detail.summary}</p>
                <ReportSections sections={entry.detail.sections} events={events} taskId={taskId} />
              </>
            ) : entry?.error ? (
              <p role="alert">{entry.error} <button className="secondary" onClick={() => loadChapter(chapter.index)}>重试</button></p>
            ) : <p role="status">正在读取本章…</p>}
          </details>
        )
      })}
    </section>
  )
}
