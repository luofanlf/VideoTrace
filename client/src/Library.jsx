import { useId } from 'react'
import { retentionText, shortDate } from './retention.js'

export const statusNames = { SUCCEEDED: '解析完成', RUNNING: '正在解析', QUEUED: '等待解析', FAILED: '解析失败' }
export function fileSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 ** 2) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / 1024 ** 2).toFixed(1) + ' MiB'
}

export default function Library({ items, state, reload, open }) {
  const id = useId()
  return <section className="library" aria-labelledby={id}>
    <div className="section-heading"><h2 id={id}>最近上传</h2>
      <button type="button" className="text-button" disabled={state === 'loading'} onClick={reload}><span aria-hidden="true">↻</span> 刷新</button>
    </div>
    {state === 'error' && <p role="alert" className="library-feedback">暂时无法读取视频列表，请刷新重试。</p>}
    <div className="file-table"><table><thead><tr><th>视频名称</th><th>文件大小</th><th>上传时间</th><th>解析状态</th><th><span className="sr-only">操作</span></th></tr></thead>
      <tbody>{items.map(item => <tr key={item.mediaId}>
        <td><button className="file-link" onClick={() => open(item)}><span className="file-icon" aria-hidden="true">▷</span><span>{item.filename}</span></button>
          {retentionText(item, true) && <p className="file-retention">{retentionText(item, true)}</p>}
        </td>
        <td>{fileSize(item.totalSize)}</td><td>{shortDate.format(new Date(item.createdAt))}</td>
        <td><span className={'file-status '+(item.status === 'SUCCEEDED' ? 'ready' : '')}>{statusNames[item.status] || '待解析'}</span></td>
        <td><button className="row-link" aria-label={'打开 '+item.filename} onClick={() => open(item)}>打开 <span aria-hidden="true">↗</span></button></td>
      </tr>)}</tbody></table></div>
    {!items.length && state !== 'error' && <p className="library-feedback">{state === 'loading' ? '正在读取视频…' : '上传的视频会出现在这里。'}</p>}
  </section>
}
