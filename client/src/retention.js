export const shortDate = new Intl.DateTimeFormat('zh-CN', {
  month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
})

export function retentionText(item, compact = false) {
  const details = []
  if (item?.sourceAvailable === false) details.push('原片已到期')
  else if (!compact && item?.sourceExpiresAt) details.push('原片保留至 ' + shortDate.format(new Date(item.sourceExpiresAt)))
  if (item?.resultsExpireAt) {
    details.push((compact ? '结果至 ' : '解析结果和问答保留至 ') + shortDate.format(new Date(item.resultsExpireAt)))
  }
  return details.join(' · ')
}

// The 30-day retention period can exceed the browser's maximum timeout.
export function watchExpiries(values, refresh) {
  const now = Date.now()
  const deadlines = [...new Set(values.map(value => Date.parse(value)).filter(time => time > now))].sort((a, b) => a - b)
  let timer
  function schedule() {
    if (!deadlines.length) return
    const delay = deadlines[0] - Date.now()
    if (delay > 0) {
      timer = setTimeout(schedule, Math.min(delay, 2147483647))
    } else {
      while (deadlines.length && deadlines[0] <= Date.now()) deadlines.shift()
      refresh()
      schedule()
    }
  }
  schedule()
  return () => clearTimeout(timer)
}
