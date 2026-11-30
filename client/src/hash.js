import SparkMD5 from 'spark-md5'

export const CHUNK_SIZE = 5 * 1024 * 1024
export const MAX_CHUNKS = 410

// Keep just one slice in memory. Save its checksum while those bytes are here,
// so retrying a chunk never has to scan the rest of the file again.
export async function hashFile(file, onProgress = () => {}) {
  const digest = new SparkMD5.ArrayBuffer()
  const chunkDigests = []
  for (let offset = 0; offset < file.size; offset += CHUNK_SIZE) {
    const bytes = await file.slice(offset, offset + CHUNK_SIZE).arrayBuffer()
    digest.append(bytes)
    chunkDigests.push(SparkMD5.ArrayBuffer.hash(bytes))
    onProgress(offset + bytes.byteLength)
  }
  return { identifier: digest.end(), chunkDigests }
}
