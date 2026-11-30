<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { askTask, displayTime, readIndexStatus } from './parseTask.js'

const props = defineProps({ taskId: { type: Number, required: true }, indexStatus: String, events: Array })
const question = ref('')
const result = ref(null)
const asking = ref(false)
const retrying = ref(false)
const error = ref('')
const indexError = ref('')
const status = ref(props.indexStatus || 'PENDING')
const controller = new AbortController()
let timer

async function refresh(retry = false) {
  clearTimeout(timer)
  indexError.value = ''
  retrying.value = true
  try {
    status.value = await readIndexStatus(props.taskId, retry, controller.signal)
    if (['PENDING', 'BUILDING'].includes(status.value) && !controller.signal.aborted) {
      timer = setTimeout(refresh, 3000)
    }
  } catch (cause) {
    if (!controller.signal.aborted) indexError.value = cause.message
  } finally {
    retrying.value = false
  }
}

async function ask() {
  if (asking.value || !question.value.trim()) return
  asking.value = true
  error.value = ''
  result.value = null
  try {
    result.value = await askTask(props.taskId, question.value, controller.signal)
  } catch (cause) {
    if (!controller.signal.aborted) error.value = cause instanceof TypeError ? '无法连接问答服务，请重试。' : cause.message
  } finally {
    asking.value = false
  }
}

function evidenceHref(citation) {
  const item = props.events?.find(event => event.time >= citation.startSeconds && event.time < citation.endSeconds)
  return item ? '#task-' + props.taskId + '-' + item.key : null
}

onMounted(() => { if (['PENDING', 'BUILDING'].includes(status.value)) refresh() })
onBeforeUnmount(() => { clearTimeout(timer); controller.abort() })
</script>

<template>
  <section class="video-report ask-panel" aria-label="视频问答">
    <h3>视频问答</h3>
    <p v-if="status === 'PENDING' || status === 'BUILDING'" role="status">正在建立向量索引，当前可按时间或关键词提问。</p>
    <p v-if="status === 'FAILED' || status === 'MISSING'">
      {{ status === 'MISSING' ? '当前配置尚未建立向量索引。' : '向量索引构建失败。' }}仍可按时间或关键词提问。
      <button type="button" class="secondary" :disabled="retrying" @click="refresh(true)">重建索引</button>
    </p>
    <p v-if="indexError" role="alert">{{ indexError }} <button class="secondary" :disabled="retrying" @click="refresh()">刷新状态</button></p>
    <form @submit.prevent="ask">
      <label :for="'question-' + taskId">关于这段视频，你想问什么？</label>
      <textarea :id="'question-' + taskId" v-model="question" rows="2" maxlength="500" required></textarea>
      <button type="submit" class="primary" :disabled="asking || !question.trim()">{{ asking ? '正在查找证据…' : '提问' }}</button>
    </form>
    <p v-if="error" class="alert" role="alert">{{ error }}</p>
    <div v-if="result" aria-live="polite">
      <p class="report-summary">{{ result.answer }}</p>
      <ul v-if="result.citations.length" aria-label="回答引用">
        <li v-for="c in result.citations" :key="c.seq">
          <a v-if="evidenceHref(c)" class="report-citation" :href="evidenceHref(c)">[#{{ c.seq }}] {{ displayTime(c.startSeconds) }} – {{ displayTime(c.endSeconds) }}</a>
          <span v-else>[#{{ c.seq }}] {{ displayTime(c.startSeconds) }} – {{ displayTime(c.endSeconds) }}</span>
          <a v-if="c.frameUrl" :href="c.frameUrl" target="_blank" rel="noopener">查看画面</a>
        </li>
      </ul>
    </div>
  </section>
</template>
