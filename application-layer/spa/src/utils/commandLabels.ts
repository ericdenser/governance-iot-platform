import type { DeviceCommands } from '@/types/models'

export const COMMAND_LABEL: Record<DeviceCommands, string> = {
  UPDATE: 'Atualizar firmware',
  REBOOT: 'Reiniciar',
  DEEP_SLEEP: 'Hibernar',
  FIRMWARE_ROLLBACK: 'Voltar versão',
  WIFI_SET: 'Definir Wi-Fi reserva',
  WIFI_SWITCH: 'Trocar para o Wi-Fi reserva',
  PLATFORM_SET: 'Mudar de plataforma',
}
