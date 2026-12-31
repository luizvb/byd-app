export type ConnectionMode = 'DIRECT_HTTP' | 'CLOUD_RELAY' | 'DEMO';

export type ConnectionHealth = 'LIVE' | 'STALE' | 'OFFLINE' | 'DEMO';

export type TabKey = 'home' | 'battery' | 'cameras' | 'controls' | 'options';

export type AutonomyMetric =
  | 'SOC'
  | 'TOTAL_RANGE'
  | 'EV_RANGE'
  | 'CONSUMPTION_KML'
  | 'BATTERY_12V';

export type TimeRangeFilter = 'H24' | 'D7' | 'D30' | 'ALL';

export type RouteColorMetric =
  | 'CONSUMPTION'
  | 'SLOPE'
  | 'POWER_KW'
  | 'SPEED'
  | 'SOC';

export interface VehicleStatus {
  gear: string;
  isCharging: boolean;
  speedKmh: number;
  socPercent: number;
  socExactPercent: number;
  evRangeKm: number;
  fuelRangeKm: number;
  fuelPercent: number;
  totalRangeKm: number;
  battery12vVolts: number;
  powerKw: number;
  consumptionKwhPer100: number;
  instantFuelLPer100Km: number;
  instantKmPerL: number;
  avg50KmPerL: number;
  tripDistanceKm: number;
  tripFuelLiters: number;
  tripElectricKwh: number;
  tripActive: boolean;
  chargingPowerKw: number;
  chargeEtaMin: number;
  outsideTempC: number;
  cabinTempC: number;
  tpmsPsi: number[];
  doorsLocked: boolean;
  windowsState: string;
  windowLevels: Record<string, number>;
  sunroofState: string;
  sunshadeOpen: boolean;
  trunkOpen: boolean;
  acOn: boolean;
  acAutoMode: boolean;
  acMaxCool: boolean;
  acDualZone: boolean;
  acTargetTempC: number;
  acPassengerTempC: number;
  acFanLevel: number;
  acCycleMode: string;
  acFrontDefrost: boolean;
  acRearDefrost: boolean;
  acAirPurifier: boolean;
  seatVentLevel: number;
  seatHeatLevel: number;
  seatPassVentLevel: number;
  seatPassHeatLevel: number;
  driveMode: string;
  highRegen: boolean;
  evHevMode: string;
  steeringFeel: string;
  brakeFeel: string;
  laneAssistMode: string;
  laneAssistFeel: string;
  socTargetPercent: number;
  sentryArmed: boolean;
  dashcamRecording: boolean;
  telemetryLive: boolean;
  clipsCount: number;
  lastActionStatus: string;
}

export interface AutonomySample {
  timestampMs: number;
  socPercent: number;
  socExactPercent: number;
  evRangeKm: number;
  fuelRangeKm: number;
  fuelPercent: number;
  totalRangeKm: number;
  battery12vVolts: number;
  powerKw: number;
  instantKmPerL: number;
  avg50KmPerL: number;
  consumptionKwhPer100: number;
  outsideTempC: number;
  gear: string;
  isCharging: boolean;
  chargingPowerKw: number;
  evHevMode: string;
  driveMode: string;
}

export interface TripItem {
  id: string;
  startedAtMs: number;
  endedAtMs: number;
  distanceKm: number;
  durationMin: number;
  electricKwh: number;
  fuelLiters: number;
  electricCostBrl: number;
  fuelCostBrl: number;
  savingsVsGasBrl: number;
  source: string;
  startSocPercent?: number;
  endSocPercent?: number;
  kmPerL?: number | null;
  driveMode?: string;
  evHevMode?: string;
}

export interface ChargeItem {
  id: string;
  timestampMs: number;
  type: string;
  startSocPercent: number;
  endSocPercent: number;
  kwhAdded: number;
  costBrl: number;
  sohEstimatePercent?: number | null;
}

export interface HistoryTotals {
  tripCount: number;
  chargeCount: number;
  totalDistanceKm: number;
  totalElectricKwh: number;
  totalFuelLiters: number;
  totalSavingsBrl: number;
  totalChargeCostBrl: number;
  totalChargeKwh: number;
  overallKmPerL: number;
  lastSohPercent?: number | null;
}

export interface ConsumptionHistoryBundle {
  totals: HistoryTotals;
  trips: TripItem[];
  charges: ChargeItem[];
}

export interface RouteSessionItem {
  id: string;
  name: string;
  startedAtMs: number;
  endedAtMs?: number | null;
  pointCount: number;
  distanceKm: number;
  durationSec: number;
  elevationGainM: number;
  maxSlopePercent: number;
  avgSpeedKmh: number;
  avgKmPerL?: number | null;
  avgElecKwhPer100Km?: number | null;
}

export interface RoutePointItem {
  timestampMs: number;
  latitude: number;
  longitude: number;
  altitudeM: number;
  speedKmh: number;
  slopePercent: number;
  powerKw: number;
  socExactPercent: number;
  kmPerL?: number | null;
  elecKwhPer100Km?: number | null;
}

export interface CameraDescriptorItem {
  id: string;
  facingLabel: string;
  bestVideoWidth: number;
  bestVideoHeight: number;
}

export interface CameraOverview {
  cameras: CameraDescriptorItem[];
  dashcamRecording: boolean;
  sentryArmed: boolean;
  cameraStatus: string;
  clipsCount: number;
  storageUsedBytes: number;
  hasLiveSnapshot: boolean;
  snapshotTimestampMs: number;
  snapshotCameraId: string;
}

export interface ClipItem {
  name: string;
  sizeBytes: number;
  lastModifiedMs: number;
  isSentry: boolean;
  downloadUrl?: string;
}

export interface CarSyncBundle {
  vehicleName: string;
  syncedAtMs: number;
  status: VehicleStatus;
  autonomySamples: AutonomySample[];
  history: ConsumptionHistoryBundle;
  routes: RouteSessionItem[];
  cameras: CameraOverview;
  clips: ClipItem[];
  latestSnapshotDataUrl?: string | null;
}

export interface GeminiKeyStatus {
  configured: boolean;
  masked: string;
  savedInDevice: boolean;
}

export interface WebPrefs {
  connectionMode: ConnectionMode;
  directUrl: string;
  cloudUrl: string;
  apiToken: string;
  vehicleName: string;
  refreshIntervalSec: number; // 0 = manual
  showBarUnits: boolean;
}

export interface PairingConfig {
  mode: ConnectionMode;
  directUrl: string;
  cloudUrl: string;
  token: string;
  vehicleName: string;
}

export function formatPtNum(val: number, decimals = 1): string {
  return val.toLocaleString('pt-BR', {
    minimumFractionDigits: decimals,
    maximumFractionDigits: decimals,
  });
}

export function formatBrl(val: number): string {
  return `R$\u00A0${formatPtNum(val, 2)}`;
}

export function formatPsiOrBar(psi: number, showBar: boolean): string {
  if (showBar) return `${formatPtNum(psi * 0.0689476, 2)}\u00A0bar`;
  return `${Math.round(psi)}\u00A0PSI`;
}

export function formatBytes(bytes: number): string {
  if (!bytes || bytes <= 0) return '0 B';
  if (bytes >= 1024 * 1024 * 1024) return `${formatPtNum(bytes / (1024 ** 3), 2)} GB`;
  if (bytes >= 1024 * 1024) return `${formatPtNum(bytes / (1024 ** 2), 1)} MB`;
  if (bytes >= 1024) return `${formatPtNum(bytes / 1024, 0)} KB`;
  return `${bytes} B`;
}

export function formatRelativeAge(tsMs: number, nowMs = Date.now()): string {
  if (!tsMs || tsMs <= 0) return 'sem sincronização';
  const diffSec = Math.max(0, Math.floor((nowMs - tsMs) / 1000));
  if (diffSec < 10) return 'agora';
  if (diffSec < 60) return `há ${diffSec} s`;
  if (diffSec < 3600) return `há ${Math.floor(diffSec / 60)} min`;
  if (diffSec < 86400) return `há ${Math.floor(diffSec / 3600)} h`;
  return `há ${Math.floor(diffSec / 86400)} d`;
}

export function formatDateTimePt(tsMs: number): string {
  if (!tsMs) return '--';
  return new Date(tsMs).toLocaleString('pt-BR', {
    day: '2-digit',
    month: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  });
}

export function climateSummary(s: VehicleStatus): string {
  if (!s.acOn) return `A/C Desligado · Cabine ${s.cabinTempC}°C`;
  if (s.acMaxCool) return 'MAX COOL 17°C · Vent. 7 + Bancos';
  if (s.acDualZone) return `ON · Mot ${s.acTargetTempC}°C | Pass ${s.acPassengerTempC}°C · V${s.acFanLevel}`;
  return `ON · ${s.acTargetTempC}°C · Vent. ${s.acFanLevel}`;
}

export function windowsLabelPt(state: string): string {
  switch (state.toUpperCase()) {
    case 'VENTED': return 'Fresta 15%';
    case 'OPEN': return 'Abertos';
    default: return 'Fechados';
  }
}

export function sunroofLabelPt(state: string): string {
  switch (state.toUpperCase()) {
    case 'TILTED': return 'Basculado';
    case 'OPEN': return 'Aberto';
    default: return 'Fechado';
  }
}

export function battery12vHealth(volts: number): { label: string; tone: 'good' | 'warn' | 'muted' } {
  if (volts >= 12.6) return { label: 'Saudável', tone: 'good' };
  if (volts >= 12.1) return { label: 'Normal', tone: 'warn' };
  if (volts > 0) return { label: 'Atenção', tone: 'warn' };
  return { label: 'N/D', tone: 'muted' };
}
