<script setup lang="ts">
import { computed, ref } from 'vue'
import { hex } from '@/utils/chips'
import type { HardwareProfileDTO } from '@/types/models'
import type { HardwareFileKind } from '@/services/hardware'

// Schematic map of what an install package writes to the flash (not to scale)
const props = defineProps<{
  profile: HardwareProfileDTO
  editable: boolean
  uploading: HardwareFileKind | null
}>()
const emit = defineEmits<{ (e: 'upload', kind: HardwareFileKind, file: File): void }>()

interface Segment {
  key: string
  name: string
  role: string
  address: number | null
  weight: number
  file?: { kind: HardwareFileKind; present: boolean }
  tone: 'system' | 'data' | 'app'
}

const segments = computed<Segment[]>(() => {
  const p = props.profile
  if (p.family === 'ESP8266') {
    return [
      { key: 'fw', name: 'Firmware', role: 'Inclui o bootloader', address: 0, weight: 5, tone: 'app' },
      { key: 'fs', name: 'LittleFS', role: 'Wi-Fi e token do device', address: p.fsOffset, weight: 3, tone: 'data' },
    ]
  }
  return [
    { key: 'boot', name: 'Bootloader', role: 'Igual para todos os devices', address: p.bootloaderOffset, weight: 2.2,
      tone: 'system', file: { kind: 'bootloader', present: p.hasBootloader } },
    { key: 'pt', name: 'Partições', role: 'Layout da flash', address: p.partitionTableOffset, weight: 2,
      tone: 'system', file: { kind: 'partition-table', present: p.hasPartitionTable } },
    { key: 'nvs', name: 'NVS', role: `Credenciais do device${p.nvsSize ? `, ${p.nvsSize / 1024} KB` : ''}`,
      address: p.nvsOffset, weight: 2, tone: 'data' },
    { key: 'ota', name: 'OTA data', role: 'Qual app dá boot', address: p.otadataOffset, weight: 1.8, tone: 'data' },
    { key: 'app', name: 'Aplicação', role: 'Firmware de provisionamento, depois OTA', address: p.appOffset, weight: 4, tone: 'app' },
  ]
})

const missing = computed(() => segments.value.filter(s => s.file && !s.file.present).map(s => s.name))

const input = ref<HTMLInputElement | null>(null)
let target: HardwareFileKind | null = null

const pick = (kind: HardwareFileKind) => {
  target = kind
  input.value?.click()
}

const onFile = (e: Event) => {
  const el = e.target as HTMLInputElement
  const file = el.files?.[0]
  if (file && target) emit('upload', target, file)
  el.value = ''
}
</script>

<template>
  <figure class="flash">
    <ol class="strip" aria-label="Mapa da flash">
      <li v-for="s in segments" :key="s.key" class="seg" :class="[s.tone, { file: s.file, missing: s.file && !s.file.present }]"
          :style="{ flexGrow: s.weight }">
        <component :is="s.file && editable ? 'button' : 'div'" class="seg-body"
                   :type="s.file && editable ? 'button' : undefined"
                   :disabled="s.file && editable ? uploading !== null : undefined"
                   :aria-label="s.file && editable ? `Enviar ${s.name.toLowerCase()} (${s.file.present ? 'substituir' : 'falta enviar'})` : undefined"
                   @click="s.file && editable ? pick(s.file.kind) : undefined">
          <span class="seg-name">{{ s.name }}</span>
          <span class="seg-role">{{ s.role }}</span>
          <span v-if="s.file" class="seg-file" :class="{ ok: s.file.present }">
            <template v-if="uploading === s.file.kind">Enviando…</template>
            <template v-else-if="s.file.present">Arquivo enviado</template>
            <template v-else>{{ editable ? 'Enviar arquivo' : 'Falta o arquivo' }}</template>
          </span>
        </component>
        <span class="seg-addr">{{ hex(s.address) }}</span>
      </li>
    </ol>
    <figcaption class="caption">
      <template v-if="missing.length">
        Sem {{ missing.join(' e ').toLowerCase() }}, a plataforma não gera o pacote de instalação deste hardware.
      </template>
      <template v-else>Endereços em que o pacote de instalação grava cada parte. Fora de escala.</template>
    </figcaption>
    <input ref="input" type="file" accept=".bin" hidden @change="onFile" />
  </figure>
</template>

<style scoped>
.flash { margin: 0; display: flex; flex-direction: column; gap: var(--space-2); }

.strip {
  list-style: none;
  display: flex;
  gap: 2px;
  padding: 2px;
  background: var(--border);
  border-radius: var(--radius-md);
}

.seg { flex-basis: 0; min-width: 0; display: flex; flex-direction: column; }
.seg:first-child .seg-body { border-radius: var(--radius-sm) 0 0 var(--radius-sm); }
.seg:last-child .seg-body { border-radius: 0 var(--radius-sm) var(--radius-sm) 0; }

.seg-body {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-height: 96px;
  padding: var(--space-3);
  background: var(--panel);
  border: none;
  color: var(--text);
  font-family: var(--font-sans);
  text-align: left;
}
.seg.app .seg-body { background: var(--accent-dim); }
.seg.data .seg-body { background: var(--muted); }

/* A file still to upload: hatched, so the gap in the layout reads at a glance */
.seg.missing .seg-body {
  background:
    repeating-linear-gradient(135deg, var(--warning-dim) 0 6px, transparent 6px 12px),
    var(--panel);
}
button.seg-body { cursor: pointer; transition: background-color var(--transition), box-shadow var(--transition); }
button.seg-body:hover:not(:disabled) { box-shadow: inset 0 0 0 1px var(--accent-border); }
button.seg-body:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
button.seg-body:disabled { cursor: progress; }

.seg-name { font-size: var(--text-sm); font-weight: 600; }
.seg-role { font-size: var(--text-xs); color: var(--text-muted); overflow-wrap: anywhere; }
.seg-file { margin-top: auto; padding-top: var(--space-2); font-size: var(--text-xs); color: var(--warning); }
.seg-file.ok { color: var(--success); }

.seg-addr {
  padding: var(--space-1) var(--space-1) 0;
  font-family: var(--font-mono);
  font-size: var(--text-xs);
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
  background: var(--surface);
}

.caption { font-size: var(--text-xs); color: var(--text-muted); max-width: 70ch; }

/* Narrow panes: the strip turns into a list, address on the right */
@media (max-width: 720px) {
  .strip { flex-direction: column; }
  .seg { flex-direction: row; align-items: stretch; }
  .seg-body { min-height: 0; border-radius: 0 !important; }
  .seg-addr { display: flex; align-items: center; padding: 0 var(--space-3); min-width: 76px; }
}
</style>
