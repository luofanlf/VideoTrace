import { useId, useState } from 'react'
import { displayTime, evidenceAt } from './parseTask.js'

const TYPE_LABEL = { PLAN: '计划', TOOL: '工具', OBSERVE: '观察', FINAL: '回答', FALLBACK: '回退' }
const TOOL_LABEL = { search: '检索', read_range: '精读', read_chapter: '读大纲', read_frames: '看画面' }
const RANGE = /(\d{2}):(\d{2}):(\d{2})[–-](\d{2}):(\d{2}):(\d{2})/

function seconds(hours, minutes, seconds) {
  return Number(hours) * 3600 + Number(minutes) * 60 + Number(seconds)
}

function timeRange(summary) {
  const match = RANGE.exec(summary || '')
  if (!match) return null
  return {
    startSeconds: seconds(match[1], match[2], match[3]),
    endSeconds: seconds(match[4], match[5], match[6]),
  }
}

function label(step) {
  if (step.type === 'TOOL') return TOOL_LABEL[step.tool] || step.tool || '工具'
  return TYPE_LABEL[step.type] || step.type
}

export default function AgentTrace({ trace, taskId, events }) {
  const [open, setOpen] = useState(false)
  const panelId = useId()
  if (!trace || !Array.isArray(trace.steps)) return null
  const rounds = trace.iterations ?? 0
  const tools = trace.toolCalls ?? 0
  const elapsed = ((trace.elapsedMs ?? 0) / 1000).toFixed(1)
  const fallback = trace.status === 'FALLBACK' ? ' · 已回退' : ''
  return <div className={`vt-agent-trace${trace.status === 'FALLBACK' ? ' is-fallback' : ''}`}>
    <button type="button" className="vt-agent-toggle" aria-expanded={open} aria-controls={panelId}
      onClick={() => setOpen(value => !value)}>
      <span className="vt-agent-caret" aria-hidden="true">{open ? '▾' : '▸'}</span>
      <span>调查过程 · {rounds} 轮 · {tools} 次工具 · {elapsed}s{fallback}</span>
    </button>
    {open && <ol id={panelId} className="vt-agent-steps">
      {trace.steps.map((step, index) => {
        const range = timeRange(step.summary)
        const target = range && Array.isArray(events) ? evidenceAt(events, range) : null
        return <li key={step.index ?? index} className={`vt-agent-step is-${String(step.type || '').toLowerCase()}`}>
          <span className="vt-agent-type">{label(step)}</span>
          <span className="vt-agent-summary">{step.summary || '（无说明）'}</span>
          {target && <a className="vt-agent-jump" href={`#task-${taskId}-${target.key}`}>
            定位 {displayTime(range.startSeconds)}
          </a>}
        </li>
      })}
    </ol>}
  </div>
}
