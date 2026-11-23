import type { DeviceCommands, TargetChip } from '@/types/models'

// Chips suportados e o que cada firmware implementa. Pra liberar um comando
// num chip (ou adicionar um chip novo), edite so aqui.
interface ChipInfo {
  label: string
  commands: DeviceCommands[]
  // firmware file picker: extension filter ('' = any) and field label
  fileAccept: string
  fileLabel: string
  // the package carries the WiFi credentials (a Linux board uses the system network)
  wifiInPackage: boolean
}

const ESP_FILE = { fileAccept: '.bin', fileLabel: 'Arquivo .bin' }

export const CHIPS: Record<TargetChip, ChipInfo> = {
  ESP32_S3: { label: 'ESP32-S3', commands: ['UPDATE', 'REBOOT', 'DEEP_SLEEP', 'FIRMWARE_ROLLBACK'], ...ESP_FILE, wifiInPackage: true },
  ESP8266:  { label: 'ESP8266',  commands: ['UPDATE'], ...ESP_FILE, wifiInPackage: true },
  LINUX_ARM64: {
    label: 'Linux ARM64',
    commands: ['UPDATE', 'REBOOT', 'FIRMWARE_ROLLBACK'],
    fileAccept: '',
    fileLabel: 'Arquivo (executável ARM64, script com #! ou .pyz)',
    wifiInPackage: false,
  },
}

export const CHIP_LIST = Object.keys(CHIPS) as TargetChip[]

// Registros antigos (antes do campo existir) sao ESP32-S3
export const chipOf = (chip: TargetChip | null | undefined): TargetChip => chip ?? 'ESP32_S3'

export const chipLabel = (chip: TargetChip | null | undefined): string => CHIPS[chipOf(chip)].label

// "Raspberry Pi 4 Model B · Linux ARM64" when the device reported its board
export const hardwareLabel = (chip: TargetChip | null | undefined, model: string | null | undefined): string =>
  model ? `${model} · ${chipLabel(chip)}` : chipLabel(chip)

export const chipInfo = (chip: TargetChip | null | undefined): ChipInfo => CHIPS[chipOf(chip)]

export const supportsCommand = (chip: TargetChip, cmd: DeviceCommands): boolean =>
  CHIPS[chip].commands.includes(cmd)
