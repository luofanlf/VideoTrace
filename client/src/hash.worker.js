import { hashFile } from './hash.js'

self.onmessage = async ({ data: file }) => {
  try {
    const result = await hashFile(file, bytes => self.postMessage({ bytes }))
    self.postMessage({ result })
  } catch (error) {
    self.postMessage({ error: error.message || '无法读取文件' })
  }
}
