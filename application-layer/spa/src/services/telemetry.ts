import api from './api'
import type { TelemetryPointDTO } from '@/types/models'

// data-access answer: one row per window and device
interface TelemetryPage {
  points: { deviceId: string; time: string; readings: Record<string, number> }[]
  next: string | null
}

export const telemetryApi = {
  // All devices in one query; the result is split back per device
  seriesMany: async (deviceIds: string[], minutes: number, resolution: string) => {
    const res = await api.get<TelemetryPage>('/telemetry', { params: { devices: deviceIds.join(','), minutes, resolution } })
    const byDevice = new Map<string, TelemetryPointDTO[]>(deviceIds.map(id => [id, []]))
    for (const p of res.data.points) byDevice.get(p.deviceId)?.push({ timestamp: p.time, readings: p.readings })
    return byDevice
  },
}
