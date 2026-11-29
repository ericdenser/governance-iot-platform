<script setup lang="ts">
import { ref, watch } from 'vue'
import AppLayout from '@/components/AppLayout.vue'
import DeviceMap from '@/components/DeviceMap.vue'
import { CONN_STATES } from '@/utils/connection'
import { statusText } from '@/utils/statusLabels'

const STORAGE_KEY = 'map_view_config'

interface MapConfig {
  statusFilter: string[]
  autoFit: boolean
}

const loadConfig = (): MapConfig => {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (raw) {
      const c = JSON.parse(raw)
      return {
        // Old configs stored device statuses; keep only connection states
        statusFilter: Array.isArray(c.statusFilter) ? c.statusFilter.filter((x: string) => (CONN_STATES as string[]).includes(x)) : [],
        autoFit: c.autoFit !== false,
      }
    }
  } catch { /* config corrompida — usa default */ }
  return { statusFilter: [], autoFit: true }
}

const config = ref<MapConfig>(loadConfig())

watch(config, (c) => localStorage.setItem(STORAGE_KEY, JSON.stringify(c)), { deep: true })

const toggleStatus = (s: string) => {
  const i = config.value.statusFilter.indexOf(s)
  if (i >= 0) config.value.statusFilter.splice(i, 1)
  else config.value.statusFilter.push(s)
}

const clearFilter = () => { config.value.statusFilter = [] }
</script>

<template>
  <AppLayout>
    <div class="map-page">
      <div class="map-toolbar">
        <div class="chips">
          <button
            class="chip"
            :class="{ active: !config.statusFilter.length }"
            @click="clearFilter"
          >Todos</button>
          <button
            v-for="s in CONN_STATES"
            :key="s"
            class="chip"
            :class="{ active: config.statusFilter.includes(s) }"
            :data-status="s"
            @click="toggleStatus(s)"
          >
            <span class="chip-dot" />
            {{ statusText('conn', s) }}
          </button>
        </div>
        <div class="toolbar-right">
          <label class="autofit-toggle">
            <input v-model="config.autoFit" type="checkbox" />
            Auto-ajustar zoom
          </label>
        </div>
      </div>

      <div class="map-container">
        <DeviceMap
          :status-filter="config.statusFilter"
          :auto-fit="config.autoFit"
          :scroll-wheel-zoom="true"
        />
      </div>
    </div>
  </AppLayout>
</template>

<style scoped>
.map-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  height: calc(100vh - var(--header-height) - var(--space-6) * 2);
  height: calc(100dvh - var(--header-height) - var(--space-6) * 2);
  min-height: 400px;
}

.map-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
}

.chips {
  display: flex;
  gap: var(--space-2);
  flex-wrap: wrap;
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-pill);
  border: 1px solid var(--border);
  background: transparent;
  color: var(--text-muted);
  font-family: var(--font-sans);
  font-size: var(--text-xs);
  font-weight: 500;
  cursor: pointer;
  transition: color var(--transition), background-color var(--transition), border-color var(--transition);
}

.chip:hover { color: var(--text); background: var(--panel); }

.chip.active {
  color: var(--primary);
  background: var(--primary-dim);
  border-color: var(--primary-border);
}

.chip-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--status-unknown);
}
.chip[data-status="online"] .chip-dot { background: var(--status-active); }
.chip[data-status="offline"] .chip-dot { background: var(--status-unknown); }
.chip[data-status="pending"] .chip-dot { background: var(--status-pending); }

.toolbar-right {
  display: flex;
  align-items: center;
  gap: var(--space-4);
}

.autofit-toggle {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: var(--text-xs);
  color: var(--text-muted);
  cursor: pointer;
  white-space: nowrap;
}

.map-container {
  flex: 1;
  min-height: 0;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  overflow: hidden;
}
</style>
