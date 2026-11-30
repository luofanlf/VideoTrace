<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { displayTime, observeParse, readParseConfig, resumeParse, timelineEvents } from './parseTask.js'
import AskPanel from './AskPanel.vue'
import ReportChapters from './ReportChapters.vue'
import ReportSections from './ReportSections.vue'

const props = defineProps({ mediaId: { type: Number, required: true } })
const task = shallowRef(null)
const config = shallowRef(null)
const error = ref('')
const busy = ref(false)
const submitting = ref(false)
let request
const statusText = {
  QUEUED: '等待解析', RUNNING: '正在解析视频', SUCCEEDED: '解析完成', FAILED: '解析失败',
}
const timeline = computed(() => task.value?.status === 'SUCCEEDED' ? task.value.timeline : null)
const events = computed(() => timeline.value ? timelineEvents(timeline.value) : [])
const report = computed(() => timeline.value?.report)
const speechLabel = computed(() => {
  if (!timeline.value?.hasAudio) return '无音轨'
  if (timeline.value.transcriptSource === '模拟') return '模拟转写'
  return timeline.value.transcriptSource || '语音转写'
})
const eventId = key => 'task-' + task.value.taskId + '-' + key

async function load(action = 'lookup') {
  if (busy.value) return
  if (action === 'submit' && !config.value?.configured) return
  if (action === 'resume' && !task.value?.retryable) return
  busy.value = true
  submitting.value = action === 'submit'
  error.value = ''
  request = new AbortController()
  const signal = request.signal
  try {
    const publish = result => { task.value = result }
    if (action === 'resume') await resumeParse(task.value.taskId, signal, publish)
    else await observeParse(props.mediaId, submitting.value, signal, publish)
    // Lookup stays usable even while a provider is offline or its key is being changed.
    if (!task.value) config.value = await readParseConfig(signal)
  } catch (cause) {
    if (!signal.aborted) {
      error.value = cause instanceof TypeError ? '无法连接解析服务，恢复连接后可重新查询任务。' : cause.message
    }
  } finally {
    if (!signal.aborted) busy.value = false
  }
}
onMounted(() => load())
onBeforeUnmount(() => request?.abort())
</script>

<template>
  <section class="parse-panel" aria-labelledby="parse-heading">
    <div class="transfer-head">
      <div>
        <h2 id="parse-heading">内容解析</h2>
        <p role="status">
          <template v-if="task">{{ statusText[task.status] }} · 任务 {{ task.taskId }}</template>
          <template v-else-if="busy">{{ submitting ? '正在提交解析任务…' : '正在查询解析记录…' }}</template>
          <template v-else-if="!error && config?.provider === 'deepseek'">
            <template v-if="config.configured && config.pipeline === 'timeline'">解析语音并生成带时间引用的大纲，完成后即可提问。</template>
            <template v-else-if="config.configured">开始解析后，会将音轨和关键帧发送给 DeepSeek，识别语音和画面文字，再生成视频报告。</template>
            <template v-else>请在本机服务的 .env 中设置 DEEPSEEK_API_KEY，重启后重新打开此视频。</template>
          </template>
          <template v-else-if="!error && config?.provider === 'mock'">提取镜头画面和带时间戳的模拟转写。</template>
        </p>
      </div>
      <button v-if="error" class="secondary" @click="load()">重新查询</button>
      <button v-else-if="task?.status === 'FAILED' && task.retryable" class="primary" :disabled="busy" @click="load('resume')">继续解析</button>
      <button v-else-if="!busy && !task" class="primary" :disabled="!config?.configured" @click="load('submit')">开始解析</button>
    </div>
    <p v-if="error || task?.status === 'FAILED'" class="alert" role="alert">{{ error || task.error || '视频解析失败。' }}</p>
    <template v-if="timeline">
      <section v-if="report" class="video-report" aria-labelledby="report-heading">
        <h3 id="report-heading">视频报告</h3>
        <p class="report-summary">{{ report.summary }}</p>
        <ReportSections :sections="report.sections" :events="events" :task-id="task.taskId" />
        <ReportChapters v-if="timeline.chapterCount" :key="task.taskId" :task-id="task.taskId" :events="events" />
      </section>
      <ReportChapters v-if="!report && timeline.chapterCount" :key="task.taskId" :task-id="task.taskId" :events="events"
                      title="视频大纲" />
      <AskPanel v-if="task.pipeline === 'timeline'" :key="'ask-' + task.taskId" :task-id="task.taskId"
                :index-status="task.indexStatus" :events="events" />
      <div class="timeline-head">
        <h3>视频时间轴</h3>
        <p>时长 {{ displayTime(timeline.durationSeconds) }} · {{ timeline.frames.length }} 个画面 · {{ speechLabel }}</p>
      </div>
      <ol class="timeline">
        <li v-for="item in events" :key="item.key" :id="eventId(item.key)" tabindex="-1">
          <div class="timeline-stamp">
            <span>{{ displayTime(item.time) }}</span>
            <small v-if="item.type === 'segment'">至 {{ displayTime(item.end) }}</small>
          </div>
          <img v-if="item.type === 'frame'" loading="lazy" :src="item.url" :alt="displayTime(item.time) + ' 的镜头画面'">
          <div v-else class="transcript"><small>{{ item.type === 'ocr' ? '画面文字（OCR）' : speechLabel }}</small><p>{{ item.text }}</p></div>
        </li>
      </ol>
    </template>
  </section>
</template>
