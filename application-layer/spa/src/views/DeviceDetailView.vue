<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppSkeleton from '@/components/AppSkeleton.vue'
import EmptyState from '@/components/EmptyState.vue'
import AppLayout from '@/components/AppLayout.vue'
import AppCard from '@/components/AppCard.vue'
import StatusLabel from '@/components/StatusLabel.vue'
import AppButton from '@/components/AppButton.vue'
import AppPagination from '@/components/AppPagination.vue'
import BatteryBar from '@/components/BatteryBar.vue'
import EventList from '@/components/EventList.vue'
import ErrorList from '@/components/ErrorList.vue'
import { devicesApi } from '@/services/devices'
import { sensorsApi } from '@/services/sensors'
import { useAuthStore } from '@/stores/auth'
import { useLiveStateStore } from '@/stores/liveState'
import { confirm } from '@/composables/useConfirm'
import { toast } from '@/composables/useToast'
import { errorMessage } from '@/utils/errors'
import { hardwareLabel } from '@/utils/chips'
import type {
  DeviceDetailDTO,
  DeviceStatus,
  CommandRecordResponseDTO,
  EventRegistryResponseDTO,
  ErrorRecordResponseDTO,
} from '@/types/models'


const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const deviceId = route.params.id as string

const liveStore = useLiveStateStore()
const device = ref<DeviceDetailDTO | null>(null)
const tab = ref<'info' | 'commands' | 'events' | 'errors'>('info')
const loading = ref(true)

const liveState = computed(() => liveStore.devices.get(deviceId))
const liveStatus = computed(() => (liveState.value?.status as DeviceStatus) ?? device.value?.status)
const liveLastSeen = computed(() => liveState.value?.lastSeen ?? device.value?.lastSeen ?? '')
const liveHealth = computed(() => liveState.value?.health ?? device.value?.health)
const liveHealthReason = computed(() => {
  const r = liveState.value?.healthReason !== undefined ? liveState.value.healthReason : device.value?.healthReason
  const labels: Record<string, string> = { LOW_BATTERY: 'Bateria baixa', HIGH_TEMP: 'Temperatura alta' }
  return (r ?? '').split(',').filter(Boolean).map(x => labels[x] ?? x).join(' · ')
})

const commands = ref<CommandRecordResponseDTO[]>([])
const events = ref<EventRegistryResponseDTO[]>([])
const errors = ref<ErrorRecordResponseDTO[]>([])
const cmdPage = ref(0); const cmdTotal = ref(0)
const evPage  = ref(0); const evTotal  = ref(0)
const errPage = ref(0); const errTotal = ref(0)

const revoking = ref(false)
const deleting = ref(false)


const liveBatteryMv = computed(() => liveState.value?.batteryMv ?? device.value?.batteryMv ?? null)
const liveBatteryTs = computed(() => liveState.value?.batteryTs ?? device.value?.batteryTs ?? null)
const fmt = (iso: string | null | undefined) => iso ? new Date(iso).toLocaleString('pt-BR') : '—'

const loadCommands = async () => {
  const r = await devicesApi.getCommands(deviceId, cmdPage.value)
  commands.value = r.data.content ?? []; cmdTotal.value = r.data.page?.totalPages ?? 1
}
const loadEvents = async () => {
  const r = await devicesApi.getEvents(deviceId, evPage.value)
  events.value = r.data.content ?? []; evTotal.value = r.data.page?.totalPages ?? 1
}
const loadErrors = async () => {
  const r = await devicesApi.getErrors(deviceId, errPage.value)
  errors.value = r.data.content ?? []; errTotal.value = r.data.page?.totalPages ?? 1
}
// Open WIFI_ON_BACKUP: the primary failed and the device runs on the backup network
const onBackupNetwork = computed(() =>
  errors.value.some(e => e.error === 'WIFI_ON_BACKUP' && e.status === 'PENDING'))

const changeCmdPage  = (p: number) => { cmdPage.value  = p; loadCommands() }
const changeEvPage   = (p: number) => { evPage.value   = p; loadEvents()   }
const changeErrPage  = (p: number) => { errPage.value  = p; loadErrors()   }

const switchTab = async (t: typeof tab.value) => {
  tab.value = t
  if (t === 'commands' && !commands.value.length) await loadCommands()
  if (t === 'events'   && !events.value.length)   await loadEvents()
  if (t === 'errors'   && !errors.value.length)    await loadErrors()
}

const revoke = async () => {
  const ok = await confirm({
    title: 'Revogar dispositivo?',
    message: 'O certificado será marcado como inválido e o device perderá acesso ao broker. Esta ação não pode ser desfeita.',
    confirmText: 'Revogar',
    danger: true,
  })
  if (!ok) return
  revoking.value = true
  try {
    await devicesApi.revoke(deviceId)
    await loadDevice()
    toast.success('Dispositivo revogado')
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Erro ao revogar dispositivo.'))
  } finally { revoking.value = false }
}

const deleteDevice = async () => {
  const ok = await confirm({
    title: 'Excluir dispositivo?',
    message: "Todos os registros desse dispositivo serão apagados.",
    confirmText: 'Excluir',
    danger: true,
  })

  if (!ok) return
  deleting.value = true;
  try {
    await devicesApi.delete(deviceId)
    toast.success('Dispositivo excluido')
    router.push('/devices')
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Erro ao deletar dispositivo'))
  } finally { deleting.value = false}
}

const loadDevice = async () => {
  const r = await devicesApi.get(deviceId)
  device.value = r.data
}

// sensorStatus is keyed by code
const sensorNames = ref<Record<string, string>>({})
const sensorName = (code: string) => sensorNames.value[code] ?? code

onMounted(async () => {
  try { await loadDevice() } catch { router.push('/devices') }
  finally { loading.value = false }
  // first error page up front: it tells whether the device is on its backup network
  loadErrors().catch(() => {})
  sensorsApi.list()
    .then(r => { sensorNames.value = Object.fromEntries((r.data ?? []).map(s => [s.code, s.name])) })
    .catch(() => {})
})
</script>

<template>
  <AppLayout>
    <AppSkeleton v-if="loading" variant="detail" :rows="6" />
    <div v-else-if="device" class="detail">

      <div class="detail-header">
        <div>
          <button class="back-btn" @click="$router.push('/devices')">← Dispositivos</button>
          <h1 class="device-name">{{ device.name }}</h1>
          <div class="device-meta">
            <StatusLabel v-if="liveStatus" kind="device" :code="liveStatus" />
            <StatusLabel v-if="liveHealth === 'WARNING'" kind="health" code="WARNING"
                         :label="liveHealthReason ? `Alerta: ${liveHealthReason}` : undefined" />
            <span class="hw-tag mono" title="Hardware">{{ hardwareLabel(device.chip, device.hardwareModel) }}</span>
            <span class="mono text-muted text-sm">{{ device.deviceId }}</span>
          </div>
        </div>
        <AppButton v-if="authStore.isAdmin && device.status !== 'REVOKED'"
                   variant="danger" size="sm" :loading="revoking" @click="revoke">
          Revogar
        </AppButton>
        <AppButton v-if="authStore.isAdmin && device.status === 'REVOKED'" 
                  variant="danger" size="sm" @click="deleteDevice">Excluir</AppButton>
      </div>

      <div class="tabs">
        <button class="tab-btn" :class="{ active: tab === 'info' }"     @click="switchTab('info')">Informações</button>
        <button class="tab-btn" :class="{ active: tab === 'commands' }" @click="switchTab('commands')">Comandos</button>
        <button class="tab-btn" :class="{ active: tab === 'events' }"   @click="switchTab('events')">Eventos</button>
        <button class="tab-btn" :class="{ active: tab === 'errors' }"   @click="switchTab('errors')">Erros</button>
      </div>

      <!-- INFO -->
      <AppCard v-if="tab === 'info'">
        <div class="info-grid">
          <div class="info-row"><span class="info-label">Hardware</span><span class="mono">{{ hardwareLabel(device.chip, device.hardwareModel) }}</span></div>
          <div class="info-row"><span class="info-label">MAC Address</span><span class="mono">{{ device.macAddress ?? '—' }}</span></div>
          <div v-if="device.wifiSsid || device.backupSsid" class="info-row">
            <span class="info-label">Wi-Fi</span>
            <span class="wifi-info">
              <span><span class="mono">{{ device.wifiSsid ?? '—' }}</span> <span class="text-muted text-sm">principal</span></span>
              <span v-if="device.backupSsid"><span class="mono">{{ device.backupSsid }}</span> <span class="text-muted text-sm">reserva</span></span>
              <span v-if="onBackupNetwork" class="wifi-warn text-sm">Rodando na rede reserva: a principal não conectou</span>
            </span>
          </div>
          <div class="info-row">
            <span class="info-label">Firmware</span>
            <span v-if="device.firmware && device.firmwareVersion">
              {{ device.firmware.firmwareName }}
              <span class="mono text-muted"> v{{ device.firmwareVersion.version }}</span>
              <span v-if="device.firmware.isProvisioning" class="text-muted"> · provisioning</span>
            </span>
            <span v-else class="text-muted">n/d</span>
          </div>
          <div class="info-row"><span class="info-label">Criado em</span><span>{{ fmt(device.createdAt) }}</span></div>
          <div class="info-row"><span class="info-label">Última atividade</span><span>{{ fmt(liveLastSeen) }}</span></div>
          <div class="info-row">
            <span class="info-label">Bateria</span>
            <span class="battery-info">
              <BatteryBar :mv="liveBatteryMv" :ts="liveBatteryTs" :device-status="liveStatus" size="lg" />
              <span v-if="liveBatteryMv != null" class="mono text-sm">{{ Math.round(liveBatteryMv) }} mV</span>
              <span v-if="liveBatteryTs" class="text-muted text-sm">· {{ fmt(liveBatteryTs) }}</span>
              <span v-else-if="liveBatteryMv == null" class="text-muted text-sm">Sem leitura</span>
            </span>
          </div>
          <div class="info-row"><span class="info-label">Provisionado por</span>
            <span v-if="device.issuedByUsername">
              {{ device.issuedByUsername }}
              <span class="text-muted text-xs"> ({{ device.issuedByActorId }})</span>
            </span>
            <span v-else class="text-muted">n/d</span>
          </div>
          <div v-if="device.sensorStatus && Object.keys(device.sensorStatus).length" class="info-row info-row-sensors">
            <span class="info-label">Sensores</span>
            <div class="sensor-chips">
              <span v-for="(active, code) in device.sensorStatus" :key="code" class="sensor-chip" :title="String(code)">
                <span class="sensor-name">{{ sensorName(String(code)) }}</span>
                <StatusLabel kind="sensor" :code="active ? 'ON' : 'OFF'" />
              </span>
            </div>
          </div>
        </div>
      </AppCard>

      <!-- Same lists as the Commands/Events/Errors pages, filtered to this device -->
      <AppCard v-if="tab === 'commands'">
        <table class="tbl">
          <thead><tr><th>Comando</th><th>Status</th><th>Enviado em</th><th>Concluído em</th></tr></thead>
          <tbody>
            <tr v-for="c in commands" :key="c.commandId">
              <td><span class="code-tag">{{ c.commandType }}</span></td>
              <td><StatusLabel kind="command" :code="c.status" /></td>
              <td class="text-muted text-sm">{{ fmt(c.sentAt) }}</td>
              <td class="text-muted text-sm">{{ fmt(c.completedAt) }}</td>
            </tr>
            <tr v-if="!commands.length"><td colspan="4"><EmptyState compact title="Nenhum comando enviado" hint="Comandos saem da tela de Comandos ou de um deploy de firmware." /></td></tr>
          </tbody>
        </table>
        <AppPagination :page="cmdPage" :total-pages="cmdTotal" @change="changeCmdPage" />
      </AppCard>

      <AppCard v-if="tab === 'events'">
        <EventList :events="events" :show-device="false" />
        <AppPagination :page="evPage" :total-pages="evTotal" @change="changeEvPage" />
      </AppCard>

      <AppCard v-if="tab === 'errors'">
        <ErrorList :errors="errors" :show-device="false" />
        <AppPagination :page="errPage" :total-pages="errTotal" @change="changeErrPage" />
      </AppCard>
    </div>
  </AppLayout>
</template>

<style scoped>
.detail { display: flex; flex-direction: column; gap: var(--space-4); }
.detail-header { display: flex; align-items: flex-start; justify-content: space-between; gap: var(--space-3); flex-wrap: wrap; }
.back-btn { background: none; border: none; color: var(--text-muted); cursor: pointer; font-size: var(--text-sm); margin-bottom: var(--space-2); padding: 0; }
.back-btn:hover { color: var(--text); }
.device-name { font-size: var(--text-2xl); font-weight: 700; color: var(--text); margin: 0 0 var(--space-2); }
.device-meta { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2) var(--space-3); }
.hw-tag { font-size: var(--text-xs); color: var(--text-secondary); border: 1px solid var(--border-strong); border-radius: var(--radius-sm); padding: 0 8px; }

.tabs { display: flex; flex-wrap: wrap; gap: var(--space-1); border-bottom: 1px solid var(--border); padding-bottom: 0; overflow-x: auto; }
.tab-btn { background: none; border: none; border-bottom: 2px solid transparent; color: var(--text-muted); cursor: pointer; font-size: var(--text-sm); font-weight: 500; padding: var(--space-2) var(--space-4); margin-bottom: -1px; transition: color var(--transition), background-color var(--transition), border-color var(--transition); }
.tab-btn:hover { color: var(--text); }
.tab-btn.active { color: var(--primary); border-bottom-color: var(--primary); }

.info-grid { display: flex; flex-direction: column; gap: 0; }
.info-row { display: flex; align-items: center; padding: var(--space-3) 0; border-bottom: 1px solid var(--border); gap: var(--space-4); }
.info-row:last-child { border-bottom: none; }
.info-label { width: 160px; min-width: 90px; font-size: var(--text-sm); color: var(--text-muted); flex-shrink: 0; }
.info-row-sensors { align-items: flex-start; }
.wifi-info { display: flex; flex-wrap: wrap; gap: var(--space-2) var(--space-4); align-items: baseline; }
.wifi-warn { color: var(--warning); }
.battery-info { display: inline-flex; align-items: center; flex-wrap: wrap; gap: var(--space-1) var(--space-3); }
.sensor-chips { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.sensor-chip { display: flex; align-items: center; gap: var(--space-2); background: var(--panel); border: 1px solid var(--border); border-radius: var(--radius-md); padding: 4px var(--space-2); font-size: var(--text-xs); }
.sensor-name { color: var(--text); font-weight: 500; }

.tbl { width: 100%; border-collapse: collapse; }
.tbl th { font-size: var(--text-xs); font-weight: 500; color: var(--text-muted); padding: 0 0 var(--space-3); text-align: left; }
.tbl td { padding: var(--space-3) 0; border-top: 1px solid var(--border); }
.mono { font-family: var(--font-mono); }
.text-sm { font-size: var(--text-sm); }
.text-xs { font-size: var(--text-xs); }
.text-muted { color: var(--text-muted); }

@media (max-width: 540px) {
  .info-row { flex-direction: column; align-items: flex-start; gap: var(--space-1); }
  .info-label { width: auto; }
}

</style>
