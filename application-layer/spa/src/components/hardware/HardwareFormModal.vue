<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import AppModal from '@/components/AppModal.vue'
import AppButton from '@/components/AppButton.vue'
import { hardwareApi } from '@/services/hardware'
import { ELF_MACHINES, ESP_CHIPS } from '@/utils/chips'
import { errorMessage } from '@/utils/errors'
import type { DeviceCommands, HardwareFamily, HardwareProfileDTO, HardwareProfileRequest } from '@/types/models'

const props = defineProps<{ show: boolean; profile: HardwareProfileDTO | null }>()
const emit = defineEmits<{ (e: 'close'): void; (e: 'saved', p: HardwareProfileDTO): void }>()

const editing = computed(() => props.profile !== null)
const inUse = computed(() => (props.profile?.usage ?? 0) > 0)

const FAMILIES: { value: HardwareFamily; label: string; hint: string }[] = [
  { value: 'ESP_IDF', label: 'ESP-IDF', hint: 'ESP32, S2, S3, C3, C6...: pacote com bootloader, partições e NVS' },
  { value: 'ESP8266', label: 'ESP8266', hint: 'Arduino: firmware e LittleFS com o token' },
  { value: 'LINUX', label: 'Linux', hint: 'Raspberry Pi, PC: agente instalado como serviço' },
]

const COMMANDS: { value: DeviceCommands; label: string; hint: string }[] = [
  { value: 'UPDATE', label: 'Atualizar firmware', hint: 'OTA' },
  { value: 'REBOOT', label: 'Reiniciar', hint: 'No Linux reinicia só o agente' },
  { value: 'DEEP_SLEEP', label: 'Hibernar', hint: 'Deep sleep por um tempo' },
  { value: 'FIRMWARE_ROLLBACK', label: 'Voltar versão', hint: 'Rollback para a versão anterior' },
  { value: 'WIFI_SET', label: 'Definir Wi-Fi reserva', hint: 'Só firmwares com o core portátil' },
  { value: 'WIFI_SWITCH', label: 'Trocar para o Wi-Fi reserva', hint: 'Volta sozinho se a rede não funcionar' },
  { value: 'PLATFORM_SET', label: 'Mudar de plataforma', hint: 'Volta sozinho se o endereço novo não responder' },
]

const ALL_COMMANDS = COMMANDS.map(c => c.value)
const ESP_LAYOUT = { partitionTableOffset: 0x8000, nvsOffset: 0x9000, nvsSize: 0x5000, otadataOffset: 0xe000, appOffset: 0x10000 }

// Known boards: they fill what nobody knows by heart (chip id, bootloader address, ELF machine)
const TEMPLATES: { name: string; values: Partial<Form> }[] = [
  { name: 'ESP32', values: { family: 'ESP_IDF', imageChipId: 0, bootloaderOffset: 0x1000, commands: ALL_COMMANDS } },
  { name: 'ESP32-S2', values: { family: 'ESP_IDF', imageChipId: 2, bootloaderOffset: 0x1000, commands: ALL_COMMANDS } },
  { name: 'ESP32-S3', values: { family: 'ESP_IDF', imageChipId: 9, bootloaderOffset: 0x0, commands: ALL_COMMANDS } },
  { name: 'ESP32-C3', values: { family: 'ESP_IDF', imageChipId: 5, bootloaderOffset: 0x0, commands: ALL_COMMANDS } },
  { name: 'ESP32-C6', values: { family: 'ESP_IDF', imageChipId: 13, bootloaderOffset: 0x0, commands: ALL_COMMANDS } },
  { name: 'ESP8266', values: { family: 'ESP8266', fsOffset: 0x200000, commands: ['UPDATE'] } },
  { name: 'Linux ARM64', values: { family: 'LINUX', elfMachine: 183, commands: ['UPDATE', 'REBOOT', 'FIRMWARE_ROLLBACK'], tempHighC: 80 } },
  { name: 'Linux x86_64', values: { family: 'LINUX', elfMachine: 62, commands: ['UPDATE', 'REBOOT', 'FIRMWARE_ROLLBACK'], tempHighC: 85 } },
]

interface Form {
  code: string
  label: string
  family: HardwareFamily
  commands: DeviceCommands[]
  imageChipId: number | null
  elfMachine: number | null
  bootloaderOffset: number | null
  partitionTableOffset: number | null
  nvsOffset: number | null
  nvsSize: number | null
  otadataOffset: number | null
  appOffset: number | null
  fsOffset: number | null
  wifiInPackage: boolean
  tempHighC: number
  active: boolean
}

const blank = (): Form => ({
  code: '', label: '', family: 'ESP_IDF', commands: [...ALL_COMMANDS],
  imageChipId: null, elfMachine: null, bootloaderOffset: null, ...ESP_LAYOUT, fsOffset: null,
  wifiInPackage: true, tempHighC: 70, active: true,
})

const form = reactive<Form>(blank())
// Addresses are typed as text so they can be hex
const hexText = reactive<Record<string, string>>({})
const HEX_FIELDS = ['bootloaderOffset', 'partitionTableOffset', 'nvsOffset', 'nvsSize', 'otadataOffset', 'appOffset', 'fsOffset'] as const
type HexField = typeof HEX_FIELDS[number]

const toHexText = (n: number | null) => (n == null ? '' : `0x${n.toString(16)}`)
const syncHexText = () => { for (const f of HEX_FIELDS) hexText[f] = toHexText(form[f]) }

const parseAddress = (text: string): number | null | undefined => {
  const t = text.trim()
  if (!t) return null
  const n = /^0x[0-9a-f]+$/i.test(t) ? parseInt(t, 16) : /^\d+$/.test(t) ? parseInt(t, 10) : NaN
  return Number.isFinite(n) ? n : undefined
}

const template = ref('')
// What the last template wrote, so a new choice replaces it but keeps what the user typed
let templateLabel = ''
let templateCode = ''
const error = ref('')
const saving = ref(false)

watch(() => props.show, (open) => {
  if (!open) return
  error.value = ''
  template.value = ''
  templateLabel = ''
  templateCode = ''
  Object.assign(form, blank())
  if (props.profile) {
    const p = props.profile
    Object.assign(form, {
      code: p.code, label: p.label, family: p.family, commands: [...p.commands],
      imageChipId: p.imageChipId, elfMachine: p.elfMachine, bootloaderOffset: p.bootloaderOffset,
      partitionTableOffset: p.partitionTableOffset, nvsOffset: p.nvsOffset, nvsSize: p.nvsSize,
      otadataOffset: p.otadataOffset, appOffset: p.appOffset, fsOffset: p.fsOffset,
      wifiInPackage: p.wifiInPackage, tempHighC: p.tempHighC, active: p.active,
    })
  }
  syncHexText()
}, { immediate: true })

const applyTemplate = () => {
  const t = TEMPLATES.find(x => x.name === template.value)
  const keepLabel = form.label && form.label !== templateLabel ? form.label : ''
  const keepCode = form.code && form.code !== templateCode ? form.code : ''
  Object.assign(form, blank(), t?.values ?? {})
  form.wifiInPackage = form.family !== 'LINUX'
  templateLabel = t ? t.name : ''
  templateCode = t ? t.name.toUpperCase().replace(/[^A-Z0-9]+/g, '_') : ''
  form.label = keepLabel || templateLabel
  form.code = keepCode || templateCode
  syncHexText()
}

const setFamily = (f: HardwareFamily) => {
  if (editing.value && inUse.value) return
  form.family = f
  form.wifiInPackage = f !== 'LINUX'
}

const toggleCommand = (c: DeviceCommands) => {
  form.commands = form.commands.includes(c) ? form.commands.filter(x => x !== c) : [...form.commands, c]
}

const codeValid = computed(() => editing.value || /^[A-Z][A-Z0-9_]{1,31}$/.test(form.code))

const save = async () => {
  error.value = ''
  for (const f of HEX_FIELDS) {
    const v = parseAddress(hexText[f] ?? '')
    if (v === undefined) { error.value = `Endereço inválido: "${hexText[f]}". Use hexadecimal (0x1000) ou decimal.`; return }
    form[f as HexField] = v
  }
  if (!form.label.trim()) { error.value = 'Dê um nome ao hardware.'; return }
  if (!codeValid.value) { error.value = 'Código: comece com letra; use maiúsculas, números e _.'; return }

  const body: HardwareProfileRequest = {
    code: editing.value ? undefined : form.code,
    label: form.label.trim(), family: form.family, commands: form.commands,
    imageChipId: form.family === 'ESP_IDF' ? form.imageChipId : null,
    elfMachine: form.family === 'LINUX' ? form.elfMachine : null,
    bootloaderOffset: form.family === 'ESP_IDF' ? form.bootloaderOffset : null,
    partitionTableOffset: form.family === 'ESP_IDF' ? form.partitionTableOffset : null,
    nvsOffset: form.family === 'ESP_IDF' ? form.nvsOffset : null,
    nvsSize: form.family === 'ESP_IDF' ? form.nvsSize : null,
    otadataOffset: form.family === 'ESP_IDF' ? form.otadataOffset : null,
    appOffset: form.family === 'ESP_IDF' ? form.appOffset : null,
    fsOffset: form.family === 'ESP8266' ? form.fsOffset : null,
    wifiInPackage: form.wifiInPackage, tempHighC: Number(form.tempHighC), active: form.active,
  }
  saving.value = true
  try {
    const r = editing.value ? await hardwareApi.update(props.profile!.code, body) : await hardwareApi.create(body)
    emit('saved', r.data)
  } catch (e: unknown) {
    error.value = errorMessage(e, 'Não foi possível salvar o hardware.')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <AppModal :show="show" size="lg" :title="editing ? `Editar ${profile?.label}` : 'Novo hardware'" @close="emit('close')">
    <form class="hw-form" @submit.prevent="save">
      <div v-if="!editing" class="form-group">
        <label for="hw-template">Começar de um modelo</label>
        <select id="hw-template" v-model="template" class="field" @change="applyTemplate">
          <option value="">Em branco</option>
          <option v-for="t in TEMPLATES" :key="t.name" :value="t.name">{{ t.name }}</option>
        </select>
        <small class="hint">Preenche chip, endereços e comandos. Confira antes de salvar.</small>
      </div>

      <div class="row-2">
        <div class="form-group">
          <label for="hw-label">Nome</label>
          <input id="hw-label" v-model="form.label" class="field" maxlength="64" placeholder="ex: ESP32 DevKit 4 MB" />
        </div>
        <div class="form-group">
          <label for="hw-code">Código</label>
          <input id="hw-code" v-model="form.code" class="field mono" maxlength="32" :disabled="editing"
                 placeholder="ex: ESP32" @input="form.code = form.code.toUpperCase()" />
          <small class="hint">{{ editing ? 'Devices e firmwares guardam este código: ele não muda.' : 'Maiúsculas, números e _. Não muda depois.' }}</small>
        </div>
      </div>

      <fieldset class="form-group">
        <legend>Família</legend>
        <div class="families" role="radiogroup" aria-label="Família">
          <button v-for="f in FAMILIES" :key="f.value" type="button" role="radio" class="family"
                  :class="{ active: form.family === f.value }" :aria-checked="form.family === f.value"
                  :disabled="editing && inUse && form.family !== f.value" @click="setFamily(f.value)">
            <span class="family-name">{{ f.label }}</span>
            <span class="family-hint">{{ f.hint }}</span>
          </button>
        </div>
        <small v-if="editing && inUse" class="hint">Em uso: a família não pode mudar.</small>
      </fieldset>

      <template v-if="form.family === 'ESP_IDF'">
        <div class="form-group">
          <label for="hw-chip">Chip</label>
          <select id="hw-chip" v-model.number="form.imageChipId" class="field">
            <option :value="null" disabled>Escolha o chip</option>
            <option v-for="(name, id) in ESP_CHIPS" :key="id" :value="Number(id)">{{ name }}</option>
          </select>
          <small class="hint">Firmwares e bootloaders compilados para outro chip são recusados no envio.</small>
        </div>
        <fieldset class="form-group">
          <legend>Endereços na flash</legend>
          <div class="addresses">
            <label class="addr"><span>Bootloader</span><input v-model="hexText.bootloaderOffset" class="field mono" placeholder="ex: 0x1000" /></label>
            <label class="addr"><span>Partições</span><input v-model="hexText.partitionTableOffset" class="field mono" placeholder="ex: 0x8000" /></label>
            <label class="addr"><span>NVS</span><input v-model="hexText.nvsOffset" class="field mono" placeholder="ex: 0x9000" /></label>
            <label class="addr"><span>Tamanho da NVS</span><input v-model="hexText.nvsSize" class="field mono" placeholder="ex: 0x5000" /></label>
            <label class="addr"><span>OTA data</span><input v-model="hexText.otadataOffset" class="field mono" placeholder="ex: 0xe000" /></label>
            <label class="addr"><span>Aplicação</span><input v-model="hexText.appOffset" class="field mono" placeholder="ex: 0x10000" /></label>
          </div>
          <small class="hint">Precisam bater com o partitions.csv do firmware. O ESP32 e o S2 usam o bootloader em 0x1000.</small>
        </fieldset>
      </template>

      <div v-else-if="form.family === 'ESP8266'" class="form-group">
        <label for="hw-fs">Endereço do LittleFS</label>
        <input id="hw-fs" v-model="hexText.fsOffset" class="field mono" placeholder="ex: 0x200000" />
        <small class="hint">Onde o pacote grava o /prov.txt. Depende do Flash Size do build Arduino.</small>
      </div>

      <div v-else class="form-group">
        <label for="hw-arch">Arquitetura do agente</label>
        <select id="hw-arch" v-model.number="form.elfMachine" class="field">
          <option :value="null">Qualquer uma</option>
          <option v-for="(name, id) in ELF_MACHINES" :key="id" :value="Number(id)">{{ name }}</option>
        </select>
        <small class="hint">Executáveis de outra arquitetura são recusados no envio. Scripts com #! valem para qualquer uma.</small>
      </div>

      <fieldset class="form-group">
        <legend>Comandos aceitos</legend>
        <div class="commands">
          <label v-for="c in COMMANDS" :key="c.value" class="command">
            <input type="checkbox" :checked="form.commands.includes(c.value)" @change="toggleCommand(c.value)" />
            <span class="command-text"><span>{{ c.label }}</span><small>{{ c.hint }}</small></span>
          </label>
        </div>
        <small class="hint">Comandos fora desta lista não são enviados a devices deste hardware.</small>
      </fieldset>

      <div class="row-2">
        <div class="form-group">
          <label for="hw-temp">Alerta de temperatura (°C)</label>
          <input id="hw-temp" v-model.number="form.tempHighC" type="number" min="20" max="150" step="1" class="field" />
          <small class="hint">Acima disso o device fica com saúde em alerta.</small>
        </div>
        <div class="form-group toggles">
          <label class="toggle">
            <input v-model="form.wifiInPackage" type="checkbox" :disabled="form.family === 'LINUX'" />
            <span>Wi-Fi no pacote de instalação</span>
          </label>
          <label class="toggle">
            <input v-model="form.active" type="checkbox" />
            <span>Disponível para novos devices e firmwares</span>
          </label>
        </div>
      </div>

      <p v-if="error" class="error" role="alert">{{ error }}</p>
    </form>

    <template #footer>
      <AppButton variant="ghost" @click="emit('close')">Cancelar</AppButton>
      <AppButton variant="primary" :loading="saving" @click="save">{{ editing ? 'Salvar alterações' : 'Cadastrar hardware' }}</AppButton>
    </template>
  </AppModal>
</template>

<style scoped>
.hw-form { display: flex; flex-direction: column; gap: var(--space-5); }
.form-group { display: flex; flex-direction: column; gap: var(--space-2); min-width: 0; border: none; padding: 0; }
.form-group > label, legend { font-size: var(--text-sm); color: var(--text-secondary); padding: 0; }
.hint { font-size: var(--text-xs); color: var(--text-muted); }
.mono { font-family: var(--font-mono); }
.error { margin: 0; color: var(--danger); font-size: var(--text-sm); }

.row-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-4); }

.families { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-2); }
.family {
  display: flex; flex-direction: column; gap: 2px; padding: var(--space-3);
  background: var(--panel); border: 1px solid var(--border); border-radius: var(--radius-md);
  color: var(--text); font-family: var(--font-sans); text-align: left; cursor: pointer;
  transition: border-color var(--transition), background-color var(--transition);
}
.family:hover:not(:disabled) { border-color: var(--border-strong); }
.family.active { border-color: var(--accent); background: var(--accent-dim); }
.family:disabled { opacity: .45; cursor: not-allowed; }
.family:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.family-name { font-size: var(--text-sm); font-weight: 600; }
.family-hint { font-size: var(--text-xs); color: var(--text-muted); }

.addresses { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-3); }
.addr { display: flex; flex-direction: column; gap: var(--space-1); font-size: var(--text-xs); color: var(--text-muted); }

.commands { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-2) var(--space-4); }
.command { display: flex; align-items: flex-start; gap: var(--space-2); cursor: pointer; }
.command input { margin-top: 2px; }
.command-text { display: flex; flex-direction: column; font-size: var(--text-sm); }
.command-text small { font-size: var(--text-xs); color: var(--text-muted); }

.toggles { justify-content: center; gap: var(--space-3); }
.toggle { display: flex; align-items: center; gap: var(--space-2); font-size: var(--text-sm); cursor: pointer; }

@media (max-width: 640px) {
  .row-2, .families, .commands { grid-template-columns: minmax(0, 1fr); }
  .addresses { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
