import api from './api'
import type { DataClientCreatedDTO, DataClientDTO, DataClientSecretDTO } from '@/types/models'

export const dataClientsApi = {
  list: () => api.get<DataClientDTO[]>('/data-clients'),
  create: (name: string, groupIds: string[]) => api.post<DataClientCreatedDTO>('/data-clients', { name, groupIds }),
  updateGroups: (clientId: string, groupIds: string[]) =>
    api.put<DataClientDTO>(`/data-clients/${encodeURIComponent(clientId)}/groups`, { groupIds }),
  rotateSecret: (clientId: string) => api.post<DataClientSecretDTO>(`/data-clients/${encodeURIComponent(clientId)}/rotate-secret`),
  revoke: (clientId: string) => api.delete(`/data-clients/${encodeURIComponent(clientId)}`),
}
