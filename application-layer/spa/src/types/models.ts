// Interfaces TypeScript espelhando os DTOs do govApi.

// ── Enums (string unions, compatível com Jackson serialization) ──────────────
export type FirmwareStatus = 'STAGED' | 'DEPLOYED' | 'DEPRECATED' | 'CORRUPTED'
export type DeviceStatus =
  | 'PENDING'
  | 'PROVISIONING'
  | 'ACTIVE'
  | 'COMMAND_PENDING'
  | 'REVOKED'
  | 'ERROR'
  | 'CRITICAL_BATTERY'
// Saude derivada da telemetria pelo backend (bateria baixa / temperatura alta)
export type DeviceHealth = 'OK' | 'WARNING'
export type CommandStatus =
  | 'PENDING'
  | 'COMPLETED_SUCCESS'
  | 'FAILED'
  | 'TIMEOUT'
  | 'SKIPPED'
  | 'PUBLISH_FAILED'
export type CommandAggregateStatus = 'IN_PROGRESS' | 'SUCCESS' | 'PARTIAL' | 'FAILED'
export type DeviceCommands = 'UPDATE' | 'REBOOT' | 'DEEP_SLEEP' | 'FIRMWARE_ROLLBACK' | 'WIFI_SET' | 'WIFI_SWITCH' | 'PLATFORM_SET'
// Chip alvo de firmware/device (capacidades em utils/chips.ts)
// Code of a hardware profile (ESP32_S3, LINUX_ARM64...); the catalog lives in the govApi
export type TargetChip = string

export type HardwareFamily = 'ESP_IDF' | 'ESP8266' | 'LINUX'

export interface HardwareProfileRequest {
  code?: string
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

export interface HardwareProfileDTO extends Omit<HardwareProfileRequest, 'code'> {
  code: string
  hasBootloader: boolean
  hasPartitionTable: boolean
  usage: number
  createdAt: string
}
export type ErrorStatus = 'PENDING' | 'FIXED' | 'RETRY_FAILED' | 'NOT_FIXABLE'
export type GroupRole = 'VIEWER' | 'MEMBER' | 'OWNER'
export type DeviceError =
  | 'OTA_FAIL'
  | 'SENSOR_FAILURE'
  | 'PROVISIONING_FAILED'
  | 'WIFI_FAILURE'
  | (string & {}) // fallback pra enums que evoluem no backend

// ── Envelope ApiResponse ────────────────────────────────────────────────────
export interface ApiResponse<T> {
  data: T
  path: string
  timestamp?: string
}

// ── Firmware ────────────────────────────────────────────────────────────────
export interface FirmwareVersionSummaryDTO {
  versionId: string
  version: string
  status: FirmwareStatus
  uploadedAt: string
  createdByUsername: string | null
  deployCount: number
  sizeBytes: number
  deepSleepEnabled: boolean
  deepSleepIntervalS: number | null
  releaseNotes: string | null
}

export interface FirmwareResponseDTO {
  firmwareId: string
  firmwareName: string
  description: string | null
  ownerGroupId: string | null
  provisioningFirmware: boolean
  targetChip: TargetChip
  createdAt: string
  createdByActorId: string | null
  createdByUsername: string | null
  versionsCount: number
  latestVersion: FirmwareVersionSummaryDTO | null
}

export interface FirmwareSensorConfigResponseDTO {
  sensorCode: string
  sensorName: string
  // pin name on the sensor module -> GPIO
  pins: Record<string, number>
  metrics: string[]
}

export interface FirmwareVersionResponseDTO {
  versionId: string
  firmwareId: string
  firmwareName: string
  ownerGroupId: string | null
  provisioningFirmware: boolean
  targetChip: TargetChip
  version: string
  filename: string
  originalFilename: string
  sha256: string
  sizeBytes: number
  releaseNotes: string | null
  status: FirmwareStatus
  sensorConfigs: FirmwareSensorConfigResponseDTO[]
  uploadedAt: string
  deployCount: number
  createdByActorId: string | null
  createdByUsername: string | null
  deepSleepEnabled: boolean
  deepSleepIntervalS: number | null
}

export interface FirmwareSummaryDTO {
  firmwareId: string
  firmwareName: string
  isProvisioning: boolean
}

export interface DeployableVersionProjection {
  versionId: string
  version: string
  firmwareId: string
  firmwareName: string
  ownerGroupId: string | null
  status: FirmwareStatus
  uploadedAt: string
  targetChip: TargetChip
}

// ── Firmware — requests ─────────────────────────────────────────────────────
export interface SensorConfigDTO {
  sensorId: string
}

export interface CreateFirmwareRequest {
  firmwareName: string
  description?: string | null
  initialVersion: string
  isProvisioning: boolean
  ownerGroupId?: string | null
  deepSleepEnabled: boolean
  deepSleepIntervalS?: number | null
  sensors: SensorConfigDTO[]
  targetChip?: TargetChip
}

export interface UploadVersionRequest {
  version: string
  releaseNotes?: string | null
  deepSleepEnabled: boolean
  deepSleepIntervalS?: number | null
  sensors: SensorConfigDTO[]
}

// ── Device ──────────────────────────────────────────────────────────────────
export interface PendingCommandDTO {
  command: DeviceCommands
  timeoutS: number
  remainingS: number
}

export interface DeviceSummaryDTO {
  deviceId: string
  name: string
  status: DeviceStatus
  health: DeviceHealth
  healthReason: string | null
  chip: TargetChip
  hardwareModel: string | null
  macAddress: string | null
  firmwareId: string | null
  firmwareName: string | null
  firmwareVersionId: string | null
  firmwareVersion: string | null
  createdAt: string
  lastSeen: string
  issuedByActorId: string | null
  issuedByUsername: string | null
  batteryMv: number | null
  batteryTs: string | null
  rssi: number | null
  rssiTs: string | null
  tempC: number | null
  tempTs: string | null
  pendingCommand: PendingCommandDTO | null
}

export interface DeviceDetailDTO {
  deviceId: string
  name: string
  status: DeviceStatus
  health: DeviceHealth
  healthReason: string | null
  chip: TargetChip
  hardwareModel: string | null
  macAddress: string | null
  createdAt: string
  lastSeen: string | null
  firmware: FirmwareSummaryDTO | null
  firmwareVersion: FirmwareVersionSummaryDTO | null
  sensorStatus: Record<string, boolean>
  issuedByActorId: string | null
  issuedByUsername: string | null
  batteryMv: number | null
  batteryTs: string | null
  // Wi-Fi network names kept by the device (never the passwords)
  wifiSsid: string | null
  backupSsid: string | null
}

export interface DeviceMapPositionDTO {
  deviceId: string
  name: string | null
  latitude: number
  longitude: number
  lastSeen: string | null
  status: string | null
  batteryMv: number | null
  batteryTs: string | null
}

export interface DeviceCertificateResponseDTO {
  deviceId: string
  serialNumber: string
  issuedAt: string
  expiresAt: string
  revokedAt: string | null
}

// ── Group ───────────────────────────────────────────────────────────────────
export interface DeviceGroupResponseDTO {
  groupId: string
  name: string
  description: string | null
  createdByActorId: string | null
  createdByUsername: string | null
  createdAt: string
  myRole: GroupRole | null
}

export interface GroupMemberResponseDTO {
  keycloakUserId: string
  role: GroupRole
  assignedByActorId: string | null
  assignedByUsername: string | null
  assignedAt: string
}

export interface GroupDeviceMemberDTO {
  deviceId: string
  name: string
  status: DeviceStatus
  addedByActorId: string | null
  addedByUsername: string | null
  assignedAt: string
  // admins only; null for everyone else
  otherGroupCount: number | null
}

// ── Command / Event / Error ─────────────────────────────────────────────────
export interface CommandRecordResponseDTO {
  commandId: string
  commandType: DeviceCommands
  status: CommandStatus
  sentAt: string
  payload: string | null
  completedAt: string | null
  errorMessage: string | null
  deviceId: string | null
  deviceName: string | null
  createdByActorId: string | null
  createdByUsername: string | null
}

export interface CommandBatchDTO {
  batchId: string
  commandType: DeviceCommands
  targetVersionLabel: string | null
  sentAt: string
  createdByUsername: string | null
  aggregateStatus: CommandAggregateStatus
  total: number
  success: number
  pending: number
  failed: number
  skipped: number
  notFound: number
}

export interface CommandResultResponseDTO {
  command: string
  publishedTo: string[]
  failed: string[]
  skipped: string[]
}

export interface CommandRequest {
  command: DeviceCommands
  targetDevices: string[]
  params?: Record<string, unknown>
}

export interface EventRegistryResponseDTO {
  eventId: string
  eventType: string
  deviceId: string | null
  deviceName: string | null
  previousStatus: string | null
  newStatus: string | null
  completed: boolean
  resultMessage: string | null
  occurredAt: string
}

export interface ErrorRecordResponseDTO {
  errorId: string
  deviceId: string | null
  deviceName: string | null
  error: DeviceError
  status: ErrorStatus
  reportedAt: string
  message: string | null
  details: string | null
  fixedAt: string | null
}

// ── Sensors ─────────────────────────────────────────────────────────────────
export interface SensorResponseDTO {
  sensorId: string
  code: string
  name: string
  createdByActorId: string | null
  createdByUsername: string | null
}

// ── Audit ───────────────────────────────────────────────────────────────────
export interface AuditLogResponseDTO {
  auditId: string
  actorId: string | null
  actorUsername: string | null
  action: string
  targetType: string | null
  targetId: string | null
  details: string | null
  success: boolean
  errorMessage: string | null
  performedAt: string
}

// ── Auth / User ─────────────────────────────────────────────────────────────
export interface MeResponse {
  authenticated: boolean
  nome: string | null
  username: string | null
  keycloakUserId: string | null
}

export interface CheckRoleResponse {
  hasRole: boolean
}

export interface KeycloakUserDTO {
  keycloakUserId: string
  username: string
  email: string | null
  firstName: string | null
  lastName: string | null
  enabled: boolean
  emailVerified: boolean
}

export interface CreateUserRequest {
  username: string
  email?: string | null
  firstName?: string | null
  lastName?: string | null
  enabled?: boolean
  emailVerified?: boolean
  temporaryPassword?: string | null
}

export interface UpdateUserRequest {
  email?: string | null
  firstName?: string | null
  lastName?: string | null
  enabled?: boolean
  emailVerified?: boolean
}

export interface ResetPasswordRequest {
  newPassword: string
  temporary?: boolean
}

// ── Spring Data Page envelope ───────────────────────────────────────────────
export interface Page<T> {
  content: T[]
  page: {
    size: number
    number: number
    totalElements: number
    totalPages: number
  }
}

// ── Provisioning ────────────────────────────────────────────────────────────
export interface PendingDeviceDTO {
  deviceId: string
  name: string
  chip: TargetChip
  status: DeviceStatus
  createdAt: string
  createdByUsername: string | null
  groupNames: string[]
  tokenExpiresAt: string | null
}

// ── Telemetria (datalogger / Influx) ────────────────────────────────────────
export interface TelemetryPointDTO {
  timestamp: string
  readings: Record<string, number>
}

// ── Data clients (integrations) ─────────────────────────────────────────────
export interface GroupRef {
  groupId: string
  name: string
}

export interface DataClientDTO {
  clientId: string
  name: string
  enabled: boolean
  groups: GroupRef[]
  createdAt: string
  createdByUsername: string | null
  revokedAt: string | null
  revokedByUsername: string | null
}

// The secret comes only here and on rotation: never keep it
export interface DataClientCreatedDTO {
  client: DataClientDTO
  clientSecret: string
}

export interface DataClientSecretDTO {
  clientSecret: string
}
