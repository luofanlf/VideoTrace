<script setup>
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { CHUNK_SIZE } from './hash.js'
import { prepareFile } from './prepare.js'
import { uploadFile, validateFile } from './upload.js'
import ParseTimeline from './ParseTimeline.vue'

const picker = ref(null)
const selected = shallowRef(null)
const prepared = shallowRef(null)
const job = shallowRef(null)
const state = ref({})
const notice = ref('')
const dragging = ref(false)
const labels = {
  hashing: '计算文件指纹', checking: '查询上传记录', uploading: '传输分片',
  merging: '合并并校验文件', paused: '已暂停', done: '上传完成', error: '上传中断',
}
const totalChunks = computed(() => Math.ceil((selected.value?.size || 0) / CHUNK_SIZE))
const phase = computed(() => state.value.phase)
const hashing = computed(() => phase.value === 'hashing')
const percent = computed(() => {
  if (!selected.value) return 0
  const count = hashing.value ? state.value.hashBytes : state.value.bytes
  return Math.min(100, Math.floor((count || 0) * 100 / selected.value.size))
})
function size(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 ** 2) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / 1024 ** 2).toFixed(1) + ' MiB'
}
function choose(file) {
  if (!file || job.value) return
  try { validateFile(file) }
  catch (error) { notice.value = error.message; return }
  selected.value = file
  prepared.value = null
  state.value = { bytes: 0, completed: 0 }
  start()
}
function selectChanged(event) {
  choose(event.target.files[0])
  event.target.value = ''
}
function drop(event) {
  dragging.value = false
  choose(event.dataTransfer.files[0])
}
async function start() {
  if (!selected.value || job.value) return
  const controller = new AbortController()
  job.value = controller
  const file = selected.value
  const update = patch => {
    if (!controller.signal.aborted) Object.assign(state.value, patch)
  }
  notice.value = ''
  try {
    if (!prepared.value) {
      update({ phase: 'hashing', hashBytes: 0 })
      prepared.value = await prepareFile(file, count => update({ hashBytes: count }), controller.signal)
    }
    await uploadFile(file, prepared.value, controller.signal, update)
  } catch (error) {
    if (controller.signal.aborted) state.value.phase = 'paused'
    else {
      state.value.phase = 'error'
      notice.value = error instanceof TypeError ? '无法连接上传服务。连接恢复后可以继续上传。' : error.message
    }
  } finally {
    job.value = null
  }
}
onBeforeUnmount(() => job.value?.abort())
</script>

<template>
  <header class="mast"><div class="rail"><span class="brand-mark" aria-hidden="true"><i></i><i></i><i></i></span><span class="brand">VideoTrace</span></div></header>
  <main>
    <h1>上传文件</h1>
    <section class="dropzone" :class="{ dragging, busy: job }" @dragenter.prevent="dragging = !job" @dragover.prevent @dragleave.self="dragging = false" @drop.prevent="drop">
      <div class="upload-sign" aria-hidden="true">↑</div>
      <div class="drop-copy"><h2>将文件拖到这里</h2><p>每次上传一个文件，最大 2,050 MiB。<br>上传中断后，重新选择原文件即可续传。</p></div>
      <input ref="picker" type="file" aria-label="选择要上传的文件" hidden @change="selectChanged">
      <button class="primary" :disabled="!!job" @click="picker.click()">选择文件</button>
    </section>
    <p v-if="notice" role="alert" class="alert">{{ notice }}</p>
    <section v-if="selected" class="transfer" aria-label="当前文件">
      <div class="transfer-head"><div><h2>{{ selected.name }}</h2><p>{{ size(selected.size) }} · {{ totalChunks }} 个分片</p></div>
        <button v-if="job" class="secondary" @click="job.abort()">暂停</button>
        <button v-else-if="['paused','error'].includes(phase)" class="primary" @click="start">继续上传</button>
      </div>
      <div class="progress-line"><span role="status">{{ state.instant && phase === 'done' ? '内容已存在，秒传完成' : labels[phase] }}</span><strong>{{ percent }}%</strong></div>
      <progress :value="percent" max="100" :aria-label="hashing ? '文件校验进度' : '文件传输进度'"></progress>
      <dl>
        <div><dt>已确认分片</dt><dd>{{ state.completed || 0 }} / {{ totalChunks }}</dd></div>
        <div v-if="state.resumed"><dt>复用分片</dt><dd>{{ state.resumed }}</dd></div>
        <div v-if="state.mediaId != null"><dt>媒体 ID</dt><dd>{{ state.mediaId }}</dd></div>
        <div v-if="prepared" class="hash-row"><dt>文件 MD5</dt><dd>{{ prepared.identifier }}</dd></div>
      </dl>
    </section>
    <ParseTimeline v-if="phase === 'done' && state.mediaId != null" :key="state.mediaId" :media-id="state.mediaId" />
  </main>
</template>
