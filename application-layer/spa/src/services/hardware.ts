import api from './api'
import type { HardwareProfileDTO, HardwareProfileRequest } from '@/types/models'

export type HardwareFileKind = 'bootloader' | 'partition-table'

export const hardwareApi = {
  list: () => api.get<HardwareProfileDTO[]>('/hardware-profiles'),
  create: (body: HardwareProfileRequest) => api.post<HardwareProfileDTO>('/hardware-profiles', body),
  update: (code: string, body: HardwareProfileRequest) => api.put<HardwareProfileDTO>(`/hardware-profiles/${code}`, body),
  remove: (code: string) => api.delete(`/hardware-profiles/${code}`),
  upload: (code: string, kind: HardwareFileKind, file: File) => {
    const form = new FormData()
    form.append('file', file)
    return api.post<HardwareProfileDTO>(`/hardware-profiles/${code}/files/${kind}`, form)
  },
}
