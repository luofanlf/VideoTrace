import { displayTime, evidenceAt } from './parseTask.js'

export default function ReportSections({ sections, events, taskId }) {
  if (!sections?.length) return null
  return (
    <ul className="report-sections">
      {sections.map((section, index) => {
        const target = evidenceAt(events, section)
        const start = displayTime(section.startSeconds)
        return (
          <li key={index}>
            {target && (
              <a href={`#task-${taskId}-${target.key}`} className="report-citation"
                 aria-label={`查看 ${start} 的时间轴依据`}>
                {start}{section.endSeconds > section.startSeconds && ' – ' + displayTime(section.endSeconds)}
              </a>
            )}
            <p>{section.text}</p>
          </li>
        )
      })}
    </ul>
  )
}
