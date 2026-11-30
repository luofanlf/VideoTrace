<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { displayTime, readReportChapters } from './parseTask.js'
import ReportSections from './ReportSections.vue'

const props = defineProps({ taskId: Number, events: Array, title: { type: String, default: '章节' } })
const chapters = ref([])
const details = ref({})
const pending = ref({})
const errors = ref({})
const listError = ref('')
const controller = new AbortController()

async function loadList() {
  listError.value = ''
  try {
    chapters.value = await readReportChapters(props.taskId, null, controller.signal)
  } catch (error) {
    if (!controller.signal.aborted) listError.value = error.message
  }
}

async function loadChapter(index) {
  if (pending.value[index] || details.value[index]) return
  pending.value[index] = true
  errors.value[index] = ''
  try {
    details.value[index] = await readReportChapters(props.taskId, index, controller.signal)
  } catch (error) {
    if (!controller.signal.aborted) errors.value[index] = error.message
  } finally {
    pending.value[index] = false
  }
}
onMounted(loadList)
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="report-chapters" :aria-label="title">
    <h4>{{ title }}</h4>
    <p v-if="listError" role="alert">{{ listError }} <button class="secondary" @click="loadList">重新读取</button></p>
    <p v-else-if="!chapters.length" role="status">正在读取章节目录…</p>
    <details v-for="chapter in chapters" :key="chapter.index"
             @toggle="event => { if (event.target.open) loadChapter(chapter.index) }">
      <summary><span>{{ displayTime(chapter.startSeconds) }} – {{ displayTime(chapter.endSeconds) }}</span> {{ chapter.title }}</summary>
      <template v-if="details[chapter.index]">
        <p>{{ details[chapter.index].summary }}</p>
        <ReportSections :sections="details[chapter.index].sections" :events="events" :task-id="taskId" />
      </template>
      <p v-else-if="errors[chapter.index]" role="alert">{{ errors[chapter.index] }} <button class="secondary" @click="loadChapter(chapter.index)">重试</button></p>
      <p v-else role="status">正在读取本章…</p>
    </details>
  </section>
</template>
