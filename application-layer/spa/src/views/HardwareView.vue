<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import AppLayout from '@/components/AppLayout.vue'
import AppButton from '@/components/AppButton.vue'
import AppSkeleton from '@/components/AppSkeleton.vue'
import EmptyState from '@/components/EmptyState.vue'
import FlashMap from '@/components/hardware/FlashMap.vue'
import HardwareFormModal from '@/components/hardware/HardwareFormModal.vue'
import { hardwareApi, type HardwareFileKind } from '@/services/hardware'
import { ELF_MACHINES, ESP_CHIPS, loadHardware } from '@/utils/chips'
import { errorMessage } from '@/utils/errors'
import { toast } from '@/composables/useToast'
import { confirm } from '@/composables/useConfirm'
import { COMMAND_LABEL } from '@/utils/commandLabels'
import type { HardwareFamily, HardwareProfileDTO, HardwareProfileRequest } from '@/types/models'

const FAMILY_LABEL: Record<HardwareFamily, string> = { ESP_IDF: 'ESP-IDF', ESP8266: 'ESP8266', LINUX: 'Linux' }

const profiles = ref<HardwareProfileDTO[]>([])
const loading = ref(true)
const selectedCode = ref<string | null>(null)
const selected = computed(() => profiles.value.find(p => p.code === selectedCode.value) ?? null)

// The list is grouped by family: it decides how a device is installed and updated
const groups = computed(() =>
  (Object.keys(FAMILY_LABEL) as HardwareFamily[])
    .map(family => ({ family, items: profiles.value.filter(p => p.family === family) }))
    .filter(g => g.items.length),
)

const load = async () => {
  const r = await hardwareApi.list()
  profiles.value = Array.isArray(r.data) ? r.data : []
  if (!selected.value && window.matchMedia('(min-width: 900px)').matches) selectedCode.value = profiles.value[0]?.code ?? null
}

// Other screens read the catalog through chips.ts: refresh it after every change
const replace = (p: HardwareProfileDTO) => {
  const i = profiles.value.findIndex(x => x.code === p.code)
  if (i >= 0) profiles.value.splice(i, 1, p); else profiles.value.push(p)
  loadHardware(true)
}

const identity = (p: HardwareProfileDTO): string => {
  if (p.family === 'ESP_IDF') return p.imageChipId != null ? (ESP_CHIPS[p.imageChipId] ?? `chip id ${p.imageChipId}`) : 'chip não definido'
  if (p.family === 'LINUX') return p.elfMachine != null ? (ELF_MACHINES[p.elfMachine] ?? `e_machine ${p.elfMachine}`) : 'qualquer arquitetura'
  return 'Arduino'
}

const familyLine = (p: HardwareProfileDTO): string => {
  if (p.family === 'ESP_IDF') return `ESP-IDF, chip ${identity(p)}`
  if (p.family === 'LINUX') return p.elfMachine != null ? `Linux, agente ${identity(p)}` : 'Linux, qualquer arquitetura'
  return 'ESP8266 com Arduino'
}

const usageText = (n: number) =>
  n === 0 ? 'Nenhum device ou firmware usa este hardware.' : `${n} ${n === 1 ? 'device ou firmware usa' : 'devices e firmwares usam'} este hardware.`

// ── Form ──────────────────────────────────────────────────────────────────
const formOpen = ref(false)
const editing = ref<HardwareProfileDTO | null>(null)

const openCreate = () => { editing.value = null; formOpen.value = true }
const openEdit = (p: HardwareProfileDTO) => { editing.value = p; formOpen.value = true }

const onSaved = (p: HardwareProfileDTO) => {
  formOpen.value = false
  replace(p)
  selectedCode.value = p.code
  toast.success(editing.value ? 'Hardware atualizado' : 'Hardware cadastrado')
}

// ── Actions ───────────────────────────────────────────────────────────────
const busy = ref(false)

const toRequest = (p: HardwareProfileDTO, active: boolean): HardwareProfileRequest => ({
  label: p.label, family: p.family, commands: p.commands, imageChipId: p.imageChipId, elfMachine: p.elfMachine,
  bootloaderOffset: p.bootloaderOffset, partitionTableOffset: p.partitionTableOffset, nvsOffset: p.nvsOffset,
  nvsSize: p.nvsSize, otadataOffset: p.otadataOffset, appOffset: p.appOffset, fsOffset: p.fsOffset,
  wifiInPackage: p.wifiInPackage, tempHighC: p.tempHighC, active,
})

const toggleActive = async (p: HardwareProfileDTO) => {
  busy.value = true
  try {
    const r = await hardwareApi.update(p.code, toRequest(p, !p.active))
    replace(r.data)
    toast.success(r.data.active ? 'Hardware ativado' : 'Hardware desativado')
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Não foi possível alterar o hardware.'))
  } finally { busy.value = false }
}

const remove = async (p: HardwareProfileDTO) => {
  const ok = await confirm({
    title: `Excluir ${p.label}?`,
    message: 'O hardware sai do catálogo junto com o bootloader e a tabela de partições enviados.',
    confirmText: 'Excluir hardware', danger: true,
  })
  if (!ok) return
  busy.value = true
  try {
    await hardwareApi.remove(p.code)
    profiles.value = profiles.value.filter(x => x.code !== p.code)
    selectedCode.value = null
    loadHardware(true)
    toast.success('Hardware excluído')
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Não foi possível excluir o hardware.'))
  } finally { busy.value = false }
}

const uploading = ref<HardwareFileKind | null>(null)

const upload = async (kind: HardwareFileKind, file: File) => {
  if (!selected.value) return
  uploading.value = kind
  try {
    const r = await hardwareApi.upload(selected.value.code, kind, file)
    replace(r.data)
    toast.success(kind === 'bootloader' ? 'Bootloader enviado' : 'Tabela de partições enviada')
  } catch (e: unknown) {
    toast.error(errorMessage(e, 'Arquivo recusado.'))
  } finally { uploading.value = null }
}

// A failed query must not look like an empty catalog
const loadError = ref('')
const reload = async () => {
  loading.value = true
  loadError.value = ''
  try { await load() }
  catch (e: unknown) { loadError.value = errorMessage(e, 'Tente de novo em instantes.') }
  finally { loading.value = false }
}
onMounted(reload)
</script>

<template>
  <AppLayout>
    <div class="hardware" :class="{ 'has-selection': selected }">

      <section class="pane list-pane" aria-label="Hardware cadastrado">
        <header class="pane-head">
          <span class="pane-count">{{ profiles.length }} {{ profiles.length === 1 ? 'tipo' : 'tipos' }}</span>
          <AppButton size="sm" variant="primary" @click="openCreate">Novo hardware</AppButton>
        </header>

        <AppSkeleton v-if="loading" variant="list" :rows="4" />
        <EmptyState v-else-if="loadError" compact title="Não foi possível carregar o hardware" :hint="loadError">
          <AppButton size="sm" @click="reload">Tentar de novo</AppButton>
        </EmptyState>
        <EmptyState v-else-if="!profiles.length" compact title="Nenhum hardware cadastrado"
          hint="Cadastre o primeiro tipo de placa para poder provisionar devices." />
        <template v-else>
          <div v-for="g in groups" :key="g.family" class="family-group">
            <h2 class="family-title">{{ FAMILY_LABEL[g.family] }}</h2>
            <ul class="hw-list">
              <li v-for="p in g.items" :key="p.code">
                <button type="button" class="hw-row" :class="{ active: p.code === selectedCode, inactive: !p.active }"
                        :aria-current="p.code === selectedCode ? 'true' : undefined" @click="selectedCode = p.code">
                  <span class="hw-name">{{ p.label }}</span>
                  <span class="hw-state">{{ p.active ? identity(p) : 'Desativado' }}</span>
                  <span class="hw-code">{{ p.code }}</span>
                </button>
              </li>
            </ul>
          </div>
        </template>
      </section>

      <section class="pane detail-pane" aria-label="Detalhes do hardware">
        <EmptyState v-if="!selected" title="Selecione um hardware"
          hint="Endereços de gravação, arquivos e comandos aceitos aparecem aqui." />

        <template v-else>
          <button type="button" class="back-btn" @click="selectedCode = null">← Hardware</button>

          <header class="detail-head">
            <div class="detail-title">
              <h1 class="detail-name">{{ selected.label }}</h1>
              <p class="detail-sub">
                <span class="mono">{{ selected.code }}</span>
                <span>{{ familyLine(selected) }}</span>
              </p>
            </div>
            <div class="detail-actions">
              <AppButton size="sm" variant="secondary" @click="openEdit(selected)">Editar</AppButton>
              <AppButton size="sm" variant="ghost" :disabled="busy" @click="toggleActive(selected)">
                {{ selected.active ? 'Desativar' : 'Ativar' }}
              </AppButton>
            </div>
          </header>

          <p v-if="!selected.active" class="notice">
            Desativado: não aparece ao provisionar devices nem ao criar firmwares. Os que já usam este hardware continuam funcionando.
          </p>

          <section class="block">
            <h2 class="block-title">{{ selected.family === 'LINUX' ? 'Instalação' : 'Gravação' }}</h2>
            <FlashMap v-if="selected.family !== 'LINUX'" :profile="selected" :editable="true" :uploading="uploading"
                      @upload="upload" />
            <p v-else class="text">
              Sem gravação: o pacote traz o agente e um instalador. Na placa, <span class="mono">sh install.sh</span>
              instala o serviço, e o desinstalador fica em <span class="mono">sudo governance-uninstall</span>.
              <template v-if="selected.elfMachine != null"> O agente precisa ser {{ ELF_MACHINES[selected.elfMachine] ?? 'da mesma arquitetura' }}.</template>
            </p>
          </section>

          <section class="block">
            <h2 class="block-title">Comandos aceitos</h2>
            <ul class="cmds">
              <li v-for="(label, cmd) in COMMAND_LABEL" :key="cmd" class="cmd" :class="{ off: !selected.commands.includes(cmd) }">
                <span class="cmd-mark" aria-hidden="true">{{ selected.commands.includes(cmd) ? '✓' : '–' }}</span>
                <span>{{ label }}</span>
                <span v-if="!selected.commands.includes(cmd)" class="sr-only">(não aceito)</span>
              </li>
            </ul>
          </section>

          <dl class="facts">
            <div class="fact">
              <dt>Alerta de temperatura</dt>
              <dd>Acima de <strong>{{ selected.tempHighC }} °C</strong></dd>
            </div>
            <div class="fact">
              <dt>Wi-Fi no pacote</dt>
              <dd>{{ selected.wifiInPackage ? 'Sim, informado ao gerar o pacote' : 'Não, usa a rede do sistema' }}</dd>
            </div>
            <div class="fact">
              <dt>Uso</dt>
              <dd>{{ usageText(selected.usage) }}</dd>
            </div>
          </dl>

          <footer class="danger-zone">
            <AppButton size="sm" variant="danger-ghost" :disabled="busy || selected.usage > 0" @click="remove(selected)">
              Excluir hardware
            </AppButton>
            <span v-if="selected.usage > 0" class="danger-hint">Em uso: desative em vez de excluir.</span>
          </footer>
        </template>
      </section>
    </div>

    <HardwareFormModal :show="formOpen" :profile="editing" @close="formOpen = false" @saved="onSaved" />
  </AppLayout>
</template>

<style scoped>
.hardware { display: grid; grid-template-columns: minmax(220px, 280px) minmax(0, 1fr); gap: var(--space-4); align-items: start; }

.pane { background: var(--surface); border: 1px solid var(--border); border-radius: var(--radius-lg); min-width: 0; }
.list-pane { padding: var(--space-3); }
.detail-pane { padding: var(--space-5); display: flex; flex-direction: column; gap: var(--space-6); }
.mono { font-family: var(--font-mono); }

/* ── List ─────────────────────────────────────────────────────────────── */
.pane-head { display: flex; align-items: center; justify-content: space-between; gap: var(--space-2); padding: var(--space-1) var(--space-2) var(--space-3); }
.pane-count { font-size: var(--text-xs); color: var(--text-muted); }

.family-group + .family-group { margin-top: var(--space-3); }
.family-title { margin: 0; padding: var(--space-2) var(--space-3) var(--space-1); font-size: var(--text-xs); font-weight: 500; color: var(--text-muted); }
.hw-list { list-style: none; display: flex; flex-direction: column; gap: 2px; }
.hw-row {
  display: grid; grid-template-columns: minmax(0, 1fr) auto; column-gap: var(--space-2); row-gap: 2px;
  width: 100%; padding: var(--space-2) var(--space-3);
  background: none; border: none; border-left: 2px solid transparent; border-radius: var(--radius-sm);
  font-family: var(--font-sans); text-align: left; cursor: pointer;
  transition: background-color var(--transition);
}
.hw-row:hover { background: var(--panel); }
.hw-row.active { background: var(--panel); border-left-color: var(--accent); }
.hw-row:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
.hw-name { font-size: var(--text-sm); font-weight: 500; color: var(--text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.hw-state { font-size: var(--text-xs); color: var(--text-secondary); white-space: nowrap; }
.hw-code { grid-column: 1 / -1; font-family: var(--font-mono); font-size: var(--text-xs); color: var(--text-muted); }
.hw-row.inactive .hw-name { color: var(--text-muted); }
.hw-row.inactive .hw-state { color: var(--warning); }

/* ── Detail ───────────────────────────────────────────────────────────── */
.back-btn { display: none; align-self: flex-start; background: none; border: none; padding: 0; color: var(--text-muted); font-family: var(--font-sans); font-size: var(--text-sm); cursor: pointer; }
.back-btn:hover { color: var(--text); }

.detail-head { display: flex; align-items: flex-start; justify-content: space-between; gap: var(--space-3); flex-wrap: wrap; }
.detail-title { min-width: 0; }
.detail-name { margin: 0; font-size: var(--text-2xl); font-weight: 600; letter-spacing: -0.01em; overflow-wrap: anywhere; }
.detail-sub { display: flex; flex-wrap: wrap; gap: var(--space-1) var(--space-4); margin: var(--space-1) 0 0; font-size: var(--text-sm); color: var(--text-muted); }
.detail-actions { display: flex; gap: var(--space-2); }

.notice { margin: 0; padding: var(--space-3) var(--space-4); border-left: 2px solid var(--warning); background: var(--warning-dim); font-size: var(--text-sm); color: var(--text); max-width: 80ch; }

.block { display: flex; flex-direction: column; gap: var(--space-3); }
.block-title { margin: 0; font-size: var(--text-md); font-weight: 600; }
.text { margin: 0; font-size: var(--text-sm); color: var(--text-secondary); max-width: 72ch; line-height: 1.6; }

.cmds { list-style: none; display: flex; flex-wrap: wrap; gap: var(--space-2); }
.cmd {
  display: inline-flex; align-items: center; gap: var(--space-2);
  padding: var(--space-1) var(--space-3); border: 1px solid var(--border-strong); border-radius: var(--radius-pill);
  font-size: var(--text-sm); color: var(--text);
}
.cmd-mark { color: var(--success); font-weight: 600; }
.cmd.off { border-style: dashed; border-color: var(--border); color: var(--text-muted); }
.cmd.off .cmd-mark { color: var(--text-muted); }

.facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: var(--space-4); margin: 0; padding-top: var(--space-4); border-top: 1px solid var(--border); }
.fact dt { font-size: var(--text-xs); color: var(--text-muted); }
.fact dd { margin: var(--space-1) 0 0; font-size: var(--text-sm); color: var(--text); }
.fact strong { font-weight: 600; font-variant-numeric: tabular-nums; }

.danger-zone { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }
.danger-hint { font-size: var(--text-xs); color: var(--text-muted); }

.sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; }

/* One pane at a time on narrow screens, like Grupos */
@media (max-width: 900px) {
  .hardware { grid-template-columns: minmax(0, 1fr); }
  .hardware.has-selection .list-pane { display: none; }
  .hardware:not(.has-selection) .detail-pane { display: none; }
  .back-btn { display: inline-block; }
  .detail-pane { padding: var(--space-4); }
}
</style>
