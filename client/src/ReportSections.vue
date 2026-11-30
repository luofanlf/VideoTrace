<script setup>
import { computed } from 'vue'
import { displayTime, evidenceAt } from './parseTask.js'

const props = defineProps({ sections: Array, events: Array, taskId: Number })
const linked = computed(() => (props.sections ?? []).map(section => ({
  ...section, target: evidenceAt(props.events, section)?.key,
})))
</script>

<template>
  <ul v-if="linked.length" class="report-sections">
    <li v-for="(section, i) in linked" :key="i">
      <a v-if="section.target" :href="'#task-' + taskId + '-' + section.target" class="report-citation"
         :aria-label="'查看 ' + displayTime(section.startSeconds) + ' 的时间轴依据'">
        {{ displayTime(section.startSeconds) }}<template v-if="section.endSeconds > section.startSeconds"> – {{ displayTime(section.endSeconds) }}</template>
      </a>
      <p>{{ section.text }}</p>
    </li>
  </ul>
</template>
