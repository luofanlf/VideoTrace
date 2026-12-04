import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { displayTime, observeParse, readParseConfig, resumeParse, timelineEvents } from './parseTask.js'
import AskPanel from './AskPanel.jsx'
import ReportChapters from './ReportChapters.jsx'
import ReportSections from './ReportSections.jsx'
import { watchExpiries, retentionText } from './retention.js'

const statusText = {
  QUEUED: '等待解析', RUNNING: '正在解析视频', SUCCEEDED: '解析完成', FAILED: '解析失败',
}

function configDescription(config) {
  if (config?.provider === 'mock') return '提取镜头画面和带时间戳的模拟转写。'
  if (config?.provider !== 'deepseek') return ''
  if (!config.configured) return '请在本机服务的 .env 中设置 DEEPSEEK_API_KEY，重启后重新打开此视频。'
  if (config.pipeline === 'timeline') return '解析语音并生成带时间引用的大纲，完成后即可提问。'
  return '开始解析后，会将音轨和关键帧发送给 DeepSeek，识别语音和画面文字，再生成视频报告。'
}

function transcriptLabel(timeline) {
  if (!timeline?.hasAudio) return '无音轨'
  if (timeline.transcriptSource === '模拟') return '模拟转写'
  return timeline.transcriptSource || '语音转写'
}

export default function ParseTimeline({ mediaId, chatView, onPublished, onReupload, uploadBusy }) {
  const [task, setTask] = useState(null)
  const [config, setConfig] = useState(null)
  const [error, setError] = useState('')
  const [requiresUpload, setRequiresUpload] = useState(false)
  const [action, setAction] = useState('lookup')
  const request = useRef(null)

  const load = useCallback(async (nextAction = 'lookup', taskId = null) => {
    if (request.current) return
    const controller = new AbortController()
    const signal = controller.signal
    request.current = controller
    setAction(nextAction)
    setError('')
    setRequiresUpload(false)
    try {
      let latestTask = null
      const publish = result => {
        if (signal.aborted) return
        latestTask = result
        setTask(result)
      }
      if (nextAction === 'resume') await resumeParse(taskId, signal, publish)
      else await observeParse(mediaId, nextAction === 'submit', signal, publish)
      if (!latestTask && !signal.aborted) {
        const result = await readParseConfig(signal)
        if (!signal.aborted) setConfig(result)
      }
    } catch (cause) {
      if (!signal.aborted) {
        if (cause.status === 410) {
          setTask(null)
          setRequiresUpload(true)
        }
        setError(cause instanceof TypeError ? '无法连接解析服务，恢复连接后可重新查询任务。' : cause.message)
      }
    } finally {
      if (request.current === controller) {
        request.current = null
        setAction(null)
      }
    }
  }, [mediaId])

  useEffect(() => {
    load()
    return () => {
      request.current?.abort()
      request.current = null
    }
  }, [load])

  const published = task?.status === 'SUCCEEDED'
  useEffect(() => { if (published) onPublished?.() }, [published, onPublished])
  useEffect(() => watchExpiries([task?.sourceExpiresAt, task?.resultsExpireAt], () => {
    if (Date.parse(task?.resultsExpireAt) <= Date.now()) setTask(null)
    load()
  }), [task, load])
  const timeline = task?.status === 'SUCCEEDED' ? task.timeline : null
  const events = useMemo(() => timeline ? timelineEvents(timeline) : [], [timeline])
  const report = timeline?.report
  const speechLabel = transcriptLabel(timeline)
  let description = error ? '' : configDescription(config)
  if (action) description = action === 'submit' ? '正在提交解析任务…' : '正在查询解析记录…'
  if (task) description = statusText[task.status] + ' · 任务 ' + task.taskId

  return (
    <section className={chatView ? 'parse-panel expanded-chat' : 'parse-panel'} aria-label="视频解析结果">
      {!(chatView && published && timeline && task.pipeline === 'timeline') && <div className="transfer-head">
        <div>
          <h2 id="parse-heading">内容解析</h2>
          <p role="status">{description}</p>
        </div>
        {error && !requiresUpload && <button className="secondary" onClick={() => load()}>重新查询</button>}
        {requiresUpload && <button className="primary" disabled={uploadBusy} onClick={onReupload}>补传原片</button>}
        {!error && task?.status === 'FAILED' && task.retryable && (
          <button className="primary" disabled={!!action} onClick={() => load('resume', task.taskId)}>继续解析</button>
        )}
        {!error && !action && !task && (
          <button className="primary" disabled={!config?.configured} onClick={() => load('submit')}>开始解析</button>
        )}
      </div>}
      {(error || task?.status === 'FAILED') && <p className="alert" role="alert">{error || task?.error || '视频解析失败。'}</p>}
      {retentionText(task) && <div className="task-retention"><p>{retentionText(task)}</p>
        {task.sourceAvailable === false && <button className="row-link" disabled={uploadBusy} onClick={onReupload}>补传原片</button>}
      </div>}
      {timeline && (
        <>
          {report && (
            <section className="video-report" aria-labelledby="report-heading">
              <h3 id="report-heading">视频报告</h3>
              <p className="report-summary">{report.summary}</p>
              <ReportSections sections={report.sections} events={events} taskId={task.taskId} />
              {!!timeline.chapterCount && <ReportChapters key={task.taskId} taskId={task.taskId} events={events} />}
            </section>
          )}
          {!chatView && !report && !!timeline.chapterCount && <ReportChapters key={task.taskId} taskId={task.taskId} events={events} title="视频大纲" />}
          {task.pipeline === 'timeline' && <AskPanel key={`${task.taskId}-${task.generation ?? ''}`} taskId={task.taskId} indexStatus={task.indexStatus} generation={task.generation} events={events} />}
          {chatView && !report && !!timeline.chapterCount && <ReportChapters key={task.taskId} taskId={task.taskId} events={events} title="视频大纲" />}
          <div className="timeline-head">
            <h3>视频时间轴</h3>
            <p>时长 {displayTime(timeline.durationSeconds)} · {timeline.frames.length} 个画面 · {speechLabel}</p>
          </div>
          <ol className="timeline">
            {events.map(item => (
              <li key={item.key} id={'task-' + task.taskId + '-' + item.key} tabIndex={-1}>
                <div className="timeline-stamp">
                  <span>{displayTime(item.time)}</span>
                  {item.type === 'segment' && <small>至 {displayTime(item.end)}</small>}
                </div>
                {item.type === 'frame'
                  ? <img loading="lazy" src={item.url} alt={displayTime(item.time) + ' 的镜头画面'} />
                  : <div className="transcript"><small>{item.type === 'ocr' ? '画面文字（OCR）' : speechLabel}</small><p>{item.text}</p></div>}
              </li>
            ))}
          </ol>
        </>
      )}
    </section>
  )
}
