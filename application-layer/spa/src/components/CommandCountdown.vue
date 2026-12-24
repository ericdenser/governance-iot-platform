<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { COMMAND_LABEL } from '@/utils/commandLabels'
import type { PendingCommandDTO } from '@/types/models'

// Command being executed and how long the platform still waits for the answer
const props = defineProps<{ pending: PendingCommandDTO | null | undefined }>()

const now = ref(Date.now())
const deadline = ref<number | null>(null)

watch(() => props.pending, p => {
  now.value = Date.now()
  if (!p) { deadline.value = null; return }
  const next = now.value + p.remainingS * 1000
  // each poll rounds to the second: keep the current count unless it really changed
  if (deadline.value === null || Math.abs(next - deadline.value) > 2000) deadline.value = next
}, { immediate: true })

const timer = setInterval(() => { now.value = Date.now() }, 1000)
onUnmounted(() => clearInterval(timer))

const label = computed(() => props.pending ? COMMAND_LABEL[props.pending.command] : 'Comando em andamento')

const left = computed(() => {
  if (deadline.value === null) return null
  const s = Math.max(0, Math.round((deadline.value - now.value) / 1000))
  const two = (n: number) => String(n).padStart(2, '0')
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  return h ? `${h}:${two(m)}:${two(s % 60)}` : `${m}:${two(s % 60)}`
})
</script>

<template>
  <span class="running" title="Tempo que a plataforma ainda espera a resposta do device">
    <svg class="ring" viewBox="0 0 16 16" aria-hidden="true">
      <circle cx="8" cy="8" r="6" class="track" />
      <path d="M8 2 A6 6 0 0 1 14 8" />
    </svg>
    <span class="what">{{ label }}</span>
    <span v-if="left" class="left mono">{{ left }}</span>
  </span>
</template>

<style scoped>
.running { display: inline-flex; align-items: center; gap: 6px; min-width: 0; font-size: var(--text-sm); font-weight: 500; color: var(--accent); }
.ring { width: 14px; height: 14px; flex-shrink: 0; fill: none; stroke: currentColor; stroke-width: 2; stroke-linecap: round; animation: turn 0.9s linear infinite; }
.ring .track { opacity: 0.25; }
.what { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.left { font-size: var(--text-xs); font-variant-numeric: tabular-nums; color: var(--text-muted); }
@keyframes turn { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .ring { animation-duration: 4s; } }
</style>
