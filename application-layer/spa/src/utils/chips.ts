import { reactive } from 'vue'
import { hardwareApi } from '@/services/hardware'
import type { DeviceCommands, HardwareFamily, HardwareProfileDTO, TargetChip } from '@/types/models'

// What a screen needs to know about a hardware type; it comes from the hardware profiles of the govApi
export interface ChipInfo {
  code: string
  label: string
  family: HardwareFamily
  commands: DeviceCommands[]
  active: boolean
  // firmware file picker: extension filter ('' = any) and field label
  fileAccept: string
  fileLabel: string
  // the package carries the WiFi credentials (a Linux board uses the system network)
  wifiInPackage: boolean
  profile: HardwareProfileDTO | null
}

export const ELF_MACHINES: Record<number, string> = {
  183: 'ARM64', 62: 'x86_64', 40: 'ARM 32 bits', 3: 'x86 32 bits', 243: 'RISC-V',
}

export const ESP_CHIPS: Record<number, string> = {
  0: 'ESP32', 2: 'ESP32-S2', 5: 'ESP32-C3', 9: 'ESP32-S3', 12: 'ESP32-C2', 13: 'ESP32-C6', 16: 'ESP32-H2', 18: 'ESP32-P4',
}

const ESP_FILE = { fileAccept: '.bin', fileLabel: 'Arquivo .bin' }

const linuxFileLabel = (elfMachine: number | null) =>
  `Arquivo (executável ${elfMachine != null ? (ELF_MACHINES[elfMachine] ?? 'Linux') : 'Linux'}, script com #! ou .pyz)`

const fromProfile = (p: HardwareProfileDTO): ChipInfo => ({
  code: p.code,
  label: p.label,
  family: p.family,
  commands: p.commands,
  active: p.active,
  ...(p.family === 'LINUX' ? { fileAccept: '', fileLabel: linuxFileLabel(p.elfMachine) } : ESP_FILE),
  wifiInPackage: p.wifiInPackage,
  profile: p,
})

// Used until the catalog arrives (and if it cannot be read): the three types the platform always had
const FALLBACK: ChipInfo[] = [
  { code: 'ESP32_S3', label: 'ESP32-S3', family: 'ESP_IDF', commands: ['UPDATE', 'REBOOT', 'DEEP_SLEEP', 'FIRMWARE_ROLLBACK', 'WIFI_SET', 'WIFI_SWITCH', 'PLATFORM_SET'],
    active: true, ...ESP_FILE, wifiInPackage: true, profile: null },
  { code: 'ESP8266', label: 'ESP8266', family: 'ESP8266', commands: ['UPDATE'],
    active: true, ...ESP_FILE, wifiInPackage: true, profile: null },
  { code: 'LINUX_ARM64', label: 'Linux ARM64', family: 'LINUX', commands: ['UPDATE', 'REBOOT', 'FIRMWARE_ROLLBACK'],
    active: true, fileAccept: '', fileLabel: linuxFileLabel(183), wifiInPackage: false, profile: null },
]

const state = reactive<{ list: ChipInfo[]; loaded: boolean }>({ list: FALLBACK, loaded: false })
let pending: Promise<void> | null = null

// Loads the catalog once per session; force after an admin changes it
export function loadHardware(force = false): Promise<void> {
  if (state.loaded && !force) return Promise.resolve()
  if (pending && !force) return pending
  pending = hardwareApi.list()
    .then(r => {
      if (Array.isArray(r.data) && r.data.length) state.list = r.data.map(fromProfile)
      state.loaded = true
    })
    .catch(() => { /* keeps the fallback */ })
    .finally(() => { pending = null })
  return pending
}

// Every known type (labels of existing records), and the ones offered for new records
export const allChips = (): TargetChip[] => state.list.map(c => c.code)
export const activeChips = (): TargetChip[] => state.list.filter(c => c.active).map(c => c.code)

// Records from before the field existed are ESP32-S3
export const chipOf = (chip: TargetChip | null | undefined): TargetChip => chip ?? 'ESP32_S3'

const UNKNOWN = (code: string): ChipInfo => ({
  code, label: code, family: 'ESP_IDF', commands: [], active: false, ...ESP_FILE, wifiInPackage: true, profile: null,
})

export const chipInfo = (chip: TargetChip | null | undefined): ChipInfo => {
  const code = chipOf(chip)
  return state.list.find(c => c.code === code) ?? UNKNOWN(code)
}

export const chipLabel = (chip: TargetChip | null | undefined): string => chipInfo(chip).label

// "Raspberry Pi 4 Model B · Linux ARM64" when the device reported its board
export const hardwareLabel = (chip: TargetChip | null | undefined, model: string | null | undefined): string =>
  model ? `${model} · ${chipLabel(chip)}` : chipLabel(chip)

export const supportsCommand = (chip: TargetChip, cmd: DeviceCommands): boolean =>
  chipInfo(chip).commands.includes(cmd)

export const hex = (n: number | null | undefined): string => (n == null ? '—' : `0x${n.toString(16)}`)
