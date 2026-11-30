export function prepareFile(file, onProgress, signal) {
  signal.throwIfAborted()
  const worker = new Worker(new URL('./hash.worker.js', import.meta.url), { type: 'module' })
  return new Promise((resolve, reject) => {
    const cleanup = () => {
      worker.terminate()
      signal.removeEventListener('abort', abort)
    }
    const abort = () => {
      cleanup()
      reject(signal.reason)
    }
    signal.addEventListener('abort', abort, { once: true })
    worker.onmessage = ({ data }) => {
      if (typeof data.bytes === 'number') {
        onProgress(data.bytes)
      } else {
        cleanup()
        if (data.error) reject(new Error(data.error))
        else resolve(data.result)
      }
    }
    worker.onerror = () => {
      cleanup()
      reject(new Error('文件校验失败，请重新选择文件。'))
    }
    worker.postMessage(file)
  })
}
